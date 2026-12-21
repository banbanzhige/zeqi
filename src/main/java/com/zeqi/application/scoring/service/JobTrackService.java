package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.JobTrackModels.*;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeDraftDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobAnalysisTaskEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobEvaluationHistoryEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.UserResumeEntity;
import com.zeqi.application.scoring.mapper.JobAnalysisTaskMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationHistoryMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.zhilian.ZhilianConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 「求职岗位（Job Track）」中枢服务：
 * 1. 管理多方向求职岗位 CRUD、默认主岗切换、复制派生与共享个人基线同步；
 * 2. 统一维护 track_ids_json 合并与归属判定；
 * 3. 提供同平台单账号串行 Weighted Round-Robin 轨道调度顺序与公平风控额度切分；
 * 4. 在采集运行时按求职岗位动态覆写各平台搜索参数副本（绝不污染账号级平台设置）。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
@RequiredArgsConstructor
public class JobTrackService {

    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}&&[^\\r\\n\\t]]");
    private static final String DEFAULT_TRACK_NAME = "默认求职岗位";
    public static final String CFG_SOE_BINDINGS_CUSTOMIZED = "SOE_TRACK_BINDINGS_CUSTOMIZED";
    static final int AI_TRACK_MATCH_TIMEOUT_SECONDS = 90;

    private final JobTrackMapper jobTrackMapper;
    private final PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private UserResumeMapper userResumeMapper;

    @Autowired(required = false)
    private UserResumeService userResumeService;

    @Autowired(required = false)
    private JobEvaluationMapper evaluationMapper;

    @Autowired(required = false)
    private JobAnalysisTaskMapper analysisTaskMapper;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private BossService bossService;

    @Autowired(required = false)
    private LiepinService liepinService;

    @Autowired(required = false)
    private ZhilianService zhilianService;

    @Autowired(required = false)
    private Job51Service job51Service;

    @Autowired(required = false)
    private com.zeqi.application.wpin.service.WpinService wpinService;

    @Autowired(required = false)
    private com.zeqi.application.gxrc.service.GxrcService gxrcService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private JobEvaluationHistoryMapper evaluationHistoryMapper;

    @Autowired(required = false)
    private com.zeqi.application.scoring.mapper.PlatformExpectationBindingMapper expectationBindingMapper;

    @Autowired(required = false)
    private AiService aiService;

    @Autowired(required = false)
    private com.zeqi.application.service.ConfigService configService;

    /**
     * 央国企招聘（soe）默认继承已有已启用的求职岗位，保持与商业四平台一致的操作惯性；
     * 一旦用户在央国企「参与采集」中显式保存过选择，即严格按用户自定义配置生效。
     */
    public boolean isSoeUsingDefaultInheritedTracks() {
        if (configService == null) return true;
        return !"1".equals(configService.getConfigValue(CFG_SOE_BINDINGS_CUSTOMIZED));
    }

    private ResumeParserService.LlmCaller llmCallerOverrideForTesting;

    public void setLlmCallerForTesting(ResumeParserService.LlmCaller caller) {
        this.llmCallerOverrideForTesting = caller;
    }

    public void setPlatformServicesForTesting(
            BossService bossService,
            LiepinService liepinService,
            ZhilianService zhilianService,
            Job51Service job51Service
    ) {
        this.bossService = bossService;
        this.liepinService = liepinService;
        this.zhilianService = zhilianService;
        this.job51Service = job51Service;
    }

    private void primeTrackWriteLock() {
        jobTrackMapper.update(null, new UpdateWrapper<JobTrackEntity>().setSql("id = id").apply("1 = 0"));
    }

    /**
     * 确保至少存在 1 条默认求职岗位记录（兼容全新空库首次启动或单测环境）。
     */
    public JobTrackEntity ensureDefaultTrackExists() {
        List<JobTrackEntity> existing = listTrackEntitiesRaw();
        if (!existing.isEmpty()) {
            return pickDefaultEntity(existing);
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    List<JobTrackEntity> again = listTrackEntitiesRaw();
                    if (!again.isEmpty()) {
                        return pickDefaultEntity(again);
                    }
                    PreferenceProfileDto activeProfile = preferenceProfileService.getOrCreateActiveProfile();
                    List<String> keywords = cleanKeywords(activeProfile.getTargetRoles());
                    String name = keywords.isEmpty() ? DEFAULT_TRACK_NAME : trimLen(keywords.getFirst(), 24);
                    LocalDateTime now = LocalDateTime.now();
                    JobTrackEntity track = new JobTrackEntity();
                    track.setName(name);
                    track.setColorTag("celadon");
                    track.setEnabled(1);
                    track.setIsDefault(1);
                    track.setPriority(100);
                    track.setQuotaWeight(1);
                    track.setResumeId(activeProfile.getActiveResumeId());
                    track.setProfileId(activeProfile.getId());
                    track.setPlatformsJson(toJsonArray(keywords.isEmpty() ? List.of() : JobTrackModels.DEFAULT_COMMERCIAL_PLATFORMS));
                    track.setSearchKeywordsJson(toJsonArray(keywords));
                    track.setSayHiOverride(null);
                    track.setAutoGreet(0);
                    track.setCreatedAt(now);
                    track.setUpdatedAt(now);
                    jobTrackMapper.insert(track);
                    log.info("已自动引导默认求职岗位 Track #{}「{}」(profileId={})", track.getId(), track.getName(), track.getProfileId());
                    return track;
                }
        );
    }

    public List<JobTrackEntity> listTrackEntities() {
        ensureDefaultTrackExists();
        return listTrackEntitiesRaw();
    }

    /**
     * 默认档案仍供全局偏好与历史评分使用。只有未经编辑、绑定或采集的旧示例才转换为空白默认档。
     */
    public boolean retireUnusedDefaultDemo(List<String> demoKeywords) {
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeTrackWriteLock, () -> {
            List<JobTrackEntity> tracks = listTrackEntitiesRaw();
            if (tracks.isEmpty()) return true;
            JobTrackEntity track = pickDefaultEntity(tracks);
            if (!Integer.valueOf(1).equals(track.getIsDefault()) || !demoKeywords.getFirst().equals(track.getName())
                    || !demoKeywords.equals(parseStringList(track.getSearchKeywordsJson()))
                    || !JobTrackModels.DEFAULT_COMMERCIAL_PLATFORMS.equals(resolveStoredPlatforms(track.getPlatformsJson()))
                    || track.getCreatedAt() == null || !track.getCreatedAt().equals(track.getUpdatedAt())
                    || track.getResumeId() != null || track.getLastRunAt() != null) {
                return false;
            }
            PreferenceProfileDto profile = preferenceProfileService.getProfileById(track.getProfileId());
            if (profile == null || !Long.valueOf(1L).equals(profile.getScoringRevision())
                    || !demoKeywords.equals(profile.getTargetRoles()) || profile.getActiveResumeId() != null
                    || !PreferenceProfileService.isBootstrapResumePlaceholder(profile.getResumeText())
                    || (profile.getGreetingIntroduce() != null && !profile.getGreetingIntroduce().isBlank())
                    || (evaluationMapper != null
                        && evaluationMapper.selectCount(new QueryWrapper<JobEvaluationEntity>().eq("track_id", track.getId())) > 0)
                    || (expectationBindingMapper != null && expectationBindingMapper.selectCount(
                        new QueryWrapper<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity>()
                                .eq("track_id", track.getId())) > 0)) {
                return false;
            }
            profile.setTargetRoles(List.of());
            profile.setCoreSkills(List.of());
            profile.setResumeText("");
            preferenceProfileService.saveProfileById(track.getProfileId(), profile, false);
            track.setName(DEFAULT_TRACK_NAME);
            track.setSearchKeywordsJson("[]");
            track.setPlatformsJson("[]");
            track.setUpdatedAt(LocalDateTime.now());
            jobTrackMapper.updateById(track);
            return true;
        });
    }

    private List<JobTrackEntity> listTrackEntitiesRaw() {
        List<JobTrackEntity> rows = jobTrackMapper.selectList(
                new QueryWrapper<JobTrackEntity>().orderByDesc("is_default").orderByAsc("priority", "id")
        );
        return rows != null ? rows : Collections.emptyList();
    }

    private static JobTrackEntity pickDefaultEntity(List<JobTrackEntity> tracks) {
        for (JobTrackEntity t : tracks) {
            if (Integer.valueOf(1).equals(t.getIsDefault())) return t;
        }
        return tracks.get(0);
    }

    public JobTrackEntity getDefaultTrackEntity() {
        return ensureDefaultTrackExists();
    }

    public long resolveTrackIdOrDefault(Long requestedTrackId) {
        if (requestedTrackId != null && requestedTrackId > 0) {
            JobTrackEntity found = jobTrackMapper.selectById(requestedTrackId);
            if (found != null) return found.getId();
        }
        JobTrackEntity def = ensureDefaultTrackExists();
        return def != null && def.getId() != null ? def.getId() : JobTrackModels.DEFAULT_TRACK_ID;
    }

    public JobTrackEntity getTrackEntityById(Long trackId) {
        if (trackId == null || trackId <= 0) return null;
        return jobTrackMapper.selectById(trackId);
    }

    public JobTrackEntity requireTrackEntity(Long trackId) {
        JobTrackEntity entity = getTrackEntityById(trackId);
        if (entity == null) {
            throw new NoSuchElementException("未找到对应的求职岗位 (id=" + trackId + ")");
        }
        return entity;
    }

    /**
     * 按 trackId 读取该求职岗位专属的偏好与权重档案；若 trackId 为空则自动返回默认主岗档案。
     */
    public PreferenceProfileDto getProfileForTrack(Long trackId) {
        JobTrackEntity track = (trackId != null && trackId > 0)
                ? getTrackEntityById(trackId)
                : ensureDefaultTrackExists();
        if (track != null && track.getProfileId() != null) {
            PreferenceProfileDto dto = preferenceProfileService.getProfileById(track.getProfileId());
            if (dto != null) return dto;
        }
        return preferenceProfileService.getOrCreateActiveProfile();
    }

    /**
     * 列出全部求职岗位（附简历标题/配图态、岗位数与 S/A 计数，可选按平台过滤计数）。
     */
    public List<JobTrackDto> listTracks(String platformFilter) {
        return listTracks(platformFilter, null);
    }

    /**
     * 列出全部求职岗位，支持复用调用方已加载的平台岗位列表，避免首页总览等聚合接口重复全表扫描。
     */
    public List<JobTrackDto> listTracks(String platformFilter, Map<String, List<BossJobDataEntity>> preloadedJobsByPlatform) {
        List<JobTrackEntity> entities = listTrackEntities();
        String normPlat = (platformFilter != null && !platformFilter.isBlank() && !"all".equalsIgnoreCase(platformFilter.trim()))
                ? ScoringModels.normalizePlatform(platformFilter) : null;

        Map<Long, UserResumeEntity> resumeMap = new HashMap<>();
        if (userResumeMapper != null) {
            List<UserResumeEntity> allResumes = userResumeMapper.selectList(null);
            if (allResumes != null) {
                for (UserResumeEntity r : allResumes) {
                    if (r.getId() != null) resumeMap.put(r.getId(), r);
                }
            }
        }

        // 统计每个轨道命中的有效在招岗位数与 S/A 计数
        Map<Long, Long> matchedCounts = new HashMap<>();
        Map<Long, Long> sCounts = new HashMap<>();
        Map<Long, Long> aCounts = new HashMap<>();
        long defaultTrackId = pickDefaultEntity(entities).getId();

        List<String> platformsToScan = normPlat != null ? List.of(normPlat) : JobTrackModels.ALL_PLATFORMS;
        Map<Long, Set<String>> trackMatchedKeys = new HashMap<>();
        Map<Long, List<String>> keywordsByTrack = new HashMap<>();
        for (JobTrackEntity t : entities) {
            trackMatchedKeys.put(t.getId(), new HashSet<>());
            keywordsByTrack.put(t.getId(), resolveTrackKeywords(t, preferenceProfileService.getProfileById(t.getProfileId())));
        }

        for (String plat : platformsToScan) {
            List<BossJobDataEntity> jobs = (preloadedJobsByPlatform != null && preloadedJobsByPlatform.containsKey(plat))
                    ? preloadedJobsByPlatform.getOrDefault(plat, Collections.emptyList())
                    : loadPlatformJobsQuietly(plat);
            for (BossJobDataEntity job : jobs) {
                if (Integer.valueOf(1).equals(job.getUserIgnored())
                        || Integer.valueOf(1).equals(job.getUserArchived())
                        || BossService.isPlatformClosed(job)) {
                    continue;
                }
                String key = BossService.buildBossJobKey(job);
                if (key.isBlank()) continue;
                for (var entry : trackMatchedKeys.entrySet()) {
                    if (jobBelongsToTrack(job, entry.getKey(), defaultTrackId, keywordsByTrack.get(entry.getKey()))) {
                        entry.getValue().add(plat + ":" + key);
                    }
                }
            }
        }
        for (Map.Entry<Long, Set<String>> entry : trackMatchedKeys.entrySet()) {
            matchedCounts.put(entry.getKey(), (long) entry.getValue().size());
        }

        if (evaluationMapper != null) {
            QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<JobEvaluationEntity>()
                    .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN)
                    .in("grade", List.of("S", "A"));
            if (normPlat != null) {
                qw.eq("platform", normPlat);
            }
            List<JobEvaluationEntity> evals = evaluationMapper.selectList(qw);
            if (evals != null) {
                for (JobEvaluationEntity e : evals) {
                    long tid = e.getTrackId() != null && e.getTrackId() > 0 ? e.getTrackId() : defaultTrackId;
                    Set<String> owned = trackMatchedKeys.get(tid);
                    String composite = ScoringModels.normalizePlatform(e.getPlatform()) + ":" + e.getJobKey();
                    if (owned == null || !owned.contains(composite)) {
                        continue;
                    }
                    if ("S".equals(e.getGrade())) {
                        sCounts.merge(tid, 1L, Long::sum);
                    } else if ("A".equals(e.getGrade())) {
                        aCounts.merge(tid, 1L, Long::sum);
                    }
                }
            }
        }

        Map<Long, List<TrackSyncedExpectationDto>> syncedExpectationsByTrack = loadSyncedExpectationsByTrackId();

        List<JobTrackDto> out = new ArrayList<>(entities.size());
        for (JobTrackEntity e : entities) {
            out.add(toDto(e, resumeMap.get(e.getResumeId()),
                    matchedCounts.getOrDefault(e.getId(), 0L),
                    sCounts.getOrDefault(e.getId(), 0L),
                    aCounts.getOrDefault(e.getId(), 0L),
                    syncedExpectationsByTrack.getOrDefault(e.getId(), List.of())));
        }
        return out;
    }

    public JobTrackDto getTrackDto(Long trackId) {
        JobTrackEntity entity = requireTrackEntity(trackId);
        List<JobTrackDto> all = listTracks(null);
        for (JobTrackDto dto : all) {
            if (Objects.equals(dto.getId(), entity.getId())) {
                return dto;
            }
        }
        UserResumeEntity resume = (entity.getResumeId() != null && userResumeMapper != null)
                ? userResumeMapper.selectById(entity.getResumeId()) : null;
        return toDto(entity, resume, 0L, 0L, 0L, loadSyncedExpectationsForTrack(entity.getId()));
    }

    /**
     * 新建「求职岗位（Job Track）」：支持 30 秒建轨（自动继承个人基线、可选套用母版识别结果或行业/应届预设、或克隆已有岗位）。
     */
    public JobTrackDto createTrack(CreateJobTrackRequest req) {
        return createTrackInternal(req, null);
    }

    private JobTrackDto createTrackInternal(CreateJobTrackRequest req, Consumer<PreferenceProfileDto> profileCustomizer) {
        if (req == null) throw new IllegalArgumentException("创建求职岗位参数不能为空");
        String cleanName = sanitizeName(req.getName());
        if (cleanName.isBlank()) {
            throw new IllegalArgumentException("请填写求职岗位名称（例如：电商运营主管、AI 产品经理）");
        }

        JobTrackEntity defaultTrack = ensureDefaultTrackExists();
        PreferenceProfileDto baseline = getProfileForTrack(defaultTrack.getId());

        // 1. 组装初始偏好档案
        PreferenceProfileDto seed;
        boolean cloningTrack = req.getCloneFromTrackId() != null && req.getCloneFromTrackId() > 0;
        boolean inheritFloor = req.isInheritBaseline() && baseline != null && baseline.getHardFloorSalaryK() != null;
        if (cloningTrack) {
            seed = copyProfile(getProfileForTrack(req.getCloneFromTrackId()));
        } else {
            seed = PreferenceProfileDto.builder()
                    .presetMode("BALANCED")
                    .targetRoles(new ArrayList<>())
                    .targetLevel("")
                    .targetLevels(new ArrayList<>())
                    .coreSkills(new ArrayList<>())
                    .bonusSkills(new ArrayList<>())
                    .resumeText("")
                    .expectedSalaryMinK(null)
                    .expectedSalaryMaxK(null)
                    .hardFloorSalaryK(null)
                    .homeCity("")
                    .preferredDistricts(new ArrayList<>())
                    .remotePreference("ANY")
                    .dimensionStars(new LinkedHashMap<>(ScoringModels.defaultPresets().get(0).getStars()))
                    .weights(new LinkedHashMap<>(ScoringModels.defaultPresets().get(0).getWeights()))
                    .hardVetoRules(new HardVetoRules())
                    .unseenWarnDays(7)
                    .unseenDemoteDays(14)
                    .syncWithBossConfig(false)
                    .jobType("全职")
                    .filterDeadHr(true)
                    .userDegree("")
                    .excludeKeywords(new ArrayList<>())
                    .build();

            if (req.isInheritBaseline() && baseline != null) {
                seed.setUserDegree(baseline.getUserDegree());
                seed.setHomeCity(baseline.getHomeCity());
                seed.setRemotePreference(baseline.getRemotePreference());
                seed.setPreferredDistricts(baseline.getPreferredDistricts() != null
                        ? new ArrayList<>(baseline.getPreferredDistricts()) : new ArrayList<>());
                if (baseline.getHardVetoRules() != null) {
                    seed.setHardVetoRules(HardVetoRules.builder()
                            .vetoBlacklist(baseline.getHardVetoRules().isVetoBlacklist())
                            .vetoOutsource(baseline.getHardVetoRules().isVetoOutsource())
                            .vetoHeadhunter(baseline.getHardVetoRules().isVetoHeadhunter())
                            .vetoBelowFloorSalary(baseline.getHardVetoRules().isVetoBelowFloorSalary())
                            .vetoSingleRest(baseline.getHardVetoRules().isVetoSingleRest())
                            .vetoDegreeMismatch(baseline.getHardVetoRules().isVetoDegreeMismatch())
                            .build());
                }
                seed.setExcludeKeywords(baseline.getExcludeKeywords() != null
                        ? new ArrayList<>(baseline.getExcludeKeywords()) : new ArrayList<>());
                seed.setUnseenWarnDays(baseline.getUnseenWarnDays());
                seed.setUnseenDemoteDays(baseline.getUnseenDemoteDays());
                // 自动继承默认主岗已选定的求职倾向与 10 维打星权重，避免新导入/新建方向偷偷重置回默认均衡
                if (baseline.getPresetMode() != null && !baseline.getPresetMode().isBlank()) {
                    seed.setPresetMode(baseline.getPresetMode());
                }
                if (baseline.getSubjectiveRatio() > 0 && baseline.getSubjectiveRatio() < 1) {
                    seed.setSubjectiveRatio(baseline.getSubjectiveRatio());
                }
                if (baseline.getDimensionStars() != null && !baseline.getDimensionStars().isEmpty()) {
                    seed.setDimensionStars(new LinkedHashMap<>(baseline.getDimensionStars()));
                }
                if (baseline.getWeights() != null && !baseline.getWeights().isEmpty()) {
                    seed.setWeights(new LinkedHashMap<>(baseline.getWeights()));
                }
            }

            // 应用行业/人群冷启动预设（如 FRESH_GRAD / PRODUCT_OPS / FINANCE_HR 等）
            if (req.getIndustryPreset() != null && !req.getIndustryPreset().isBlank()) {
                applyIndustryPreset(seed, req.getIndustryPreset().trim());
            }
            if (inheritFloor) seed.setHardFloorSalaryK(baseline.getHardFloorSalaryK());
        }

        // 2. 若绑定了母版简历且勾选套用母版识别结果
        Long boundResumeId = validateMasterResumeId(req.getResumeId());
        if (boundResumeId != null) {
            seed.setActiveResumeId(boundResumeId);
            if (req.isApplyResumeDraft() && userResumeService != null) {
                try {
                    UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(boundResumeId);
                    ParsedResumeDraftDto draft = detail.draft();
                    if (draft != null) {
                        if (draft.getCoreSkills() != null && !draft.getCoreSkills().isEmpty()) {
                            seed.setCoreSkills(new ArrayList<>(draft.getCoreSkills()));
                        }
                        if (draft.getBonusSkills() != null && !draft.getBonusSkills().isEmpty()) {
                            seed.setBonusSkills(new ArrayList<>(draft.getBonusSkills()));
                        }
                        if (draft.getSuggestedTargetLevels() != null && !draft.getSuggestedTargetLevels().isEmpty()) {
                            seed.setTargetLevels(new ArrayList<>(draft.getSuggestedTargetLevels()));
                            seed.setTargetLevel(draft.getSuggestedTargetLevels().get(0));
                        }
                        if (draft.getExpectedSalaryMinK() != null && draft.getExpectedSalaryMinK() > 0) {
                            seed.setExpectedSalaryMinK(draft.getExpectedSalaryMinK());
                        }
                        if (draft.getExpectedSalaryMaxK() != null && draft.getExpectedSalaryMaxK() > 0) {
                            seed.setExpectedSalaryMaxK(draft.getExpectedSalaryMaxK());
                        }
                        if (!cloningTrack && !inheritFloor && seed.getExpectedSalaryMinK() != null
                                && (seed.getHardFloorSalaryK() == null || seed.getHardFloorSalaryK() > seed.getExpectedSalaryMinK())) {
                            seed.setHardFloorSalaryK(Math.max(1, (int) Math.floor(seed.getExpectedSalaryMinK() * 0.85)));
                        }
                        if ((seed.getUserDegree() == null || seed.getUserDegree().isBlank())
                                && draft.getUserDegree() != null && !draft.getUserDegree().isBlank()) {
                            seed.setUserDegree(draft.getUserDegree());
                        }
                        if ((seed.getHomeCity() == null || seed.getHomeCity().isBlank())
                                && draft.getHomeCity() != null && !draft.getHomeCity().isBlank()) {
                            seed.setHomeCity(draft.getHomeCity());
                        }
                        String md = draft.getStructuredMarkdown() != null && !draft.getStructuredMarkdown().isBlank()
                                ? draft.getStructuredMarkdown() : detail.sanitizedText();
                        if (md != null && !md.isBlank()) {
                            seed.setResumeText(md);
                        }
                    }
                    if (detail.summaryText() != null && !detail.summaryText().isBlank()) {
                        seed.setGreetingIntroduce(detail.summaryText());
                    }
                } catch (Exception e) {
                    log.debug("新建求职岗位套用母版草稿失败 (resumeId={}): {}", boundResumeId, e.getMessage());
                }
            }
        }

        // 3. 确定搜索词（显式传入 > 预设 > 岗位名称本身）
        List<String> keywords = cleanKeywords(req.getSearchKeywords());
        if (keywords.isEmpty()) {
            keywords = List.of(cleanName);
        }
        final List<String> finalKeywords = new ArrayList<>(keywords);
        seed.setTargetRoles(new ArrayList<>(finalKeywords));
        if (profileCustomizer != null) {
            profileCustomizer.accept(seed);
        }

        List<String> platforms = normalizePlatforms(req.getPlatforms(), req.getPlatforms() != null);
        String colorTag = normalizeColor(req.getColorTag(), listTrackEntitiesRaw().size());
        int priority = req.getPriority() != null ? Math.max(1, Math.min(999, req.getPriority())) : 100 + listTrackEntitiesRaw().size() * 10;
        int quotaWeight = req.getQuotaWeight() != null ? Math.max(1, Math.min(5, req.getQuotaWeight())) : 1;

        PreferenceProfileDto createdProfile = preferenceProfileService.createProfile(seed, false);

        JobTrackEntity created = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    LocalDateTime now = LocalDateTime.now();
                    JobTrackEntity entity = new JobTrackEntity();
                    entity.setName(cleanName);
                    entity.setColorTag(colorTag);
                    entity.setEnabled(Boolean.FALSE.equals(req.getEnabled()) ? 0 : 1);
                    entity.setIsDefault(0);
                    entity.setPriority(priority);
                    entity.setQuotaWeight(quotaWeight);
                    entity.setResumeId(boundResumeId);
                    entity.setProfileId(createdProfile.getId());
                    entity.setPlatformsJson(toJsonArray(platforms));
                    entity.setSearchKeywordsJson(toJsonArray(finalKeywords));
                    entity.setSayHiOverride(sanitizeGreeting(req.getSayHiOverride()));
                    entity.setAutoGreet(Boolean.TRUE.equals(req.getAutoGreet()) ? 1 : 0);
                    entity.setCreatedAt(now);
                    entity.setUpdatedAt(now);
                    jobTrackMapper.insert(entity);
                    retireBlankBaselineLocked(entity.getId());
                    return entity;
                }
        );

        log.info("已新建求职岗位 Track #{}「{}」(profileId={}, resumeId={}, platforms={})",
                created.getId(), created.getName(), created.getProfileId(), created.getResumeId(), platforms);
        return getTrackDto(created.getId());
    }

    public JobTrackDto duplicateTrack(Long sourceTrackId, String newName) {
        return duplicateTrack(sourceTrackId, DuplicateJobTrackRequest.builder().name(newName).build());
    }

    public JobTrackDto duplicateTrack(Long sourceTrackId, DuplicateJobTrackRequest req) {
        JobTrackEntity src = requireTrackEntity(sourceTrackId);
        PreferenceProfileDto srcProfile = getProfileForTrack(src.getId());
        String srcHomeCity = srcProfile != null && srcProfile.getHomeCity() != null
                ? srcProfile.getHomeCity().trim()
                : "";

        String requestedCity = null;
        if (req != null && req.getHomeCity() != null && !req.getHomeCity().trim().isEmpty()) {
            String trimmed = req.getHomeCity().trim();
            requestedCity = PreferenceProfileService.isNationwideCity(trimmed) ? "全国" : trimmed;
        }
        boolean cityChanged = requestedCity != null && !isSameCityName(srcHomeCity, requestedCity);
        boolean clearDistricts = cityChanged
                || (requestedCity != null && PreferenceProfileService.isNationwideCity(requestedCity));

        String name = sanitizeName(req != null ? req.getName() : null);
        if (name.isBlank()) {
            name = cityChanged
                    ? buildCityDuplicatedTrackName(src.getName(), srcHomeCity, requestedCity)
                    : trimLen(src.getName() + "（副本）", 32);
        }

        List<String> srcKeywords = parseStringList(src.getSearchKeywordsJson());
        List<String> keywords = srcKeywords;
        boolean keywordsChanged = false;
        if (req != null && req.getSearchKeywords() != null) {
            List<String> cleanedKeywords = cleanKeywords(req.getSearchKeywords());
            if (!cleanedKeywords.isEmpty()) {
                keywords = cleanedKeywords;
                keywordsChanged = !cleanedKeywords.equals(srcKeywords);
            }
        }

        boolean overrideSalary = req != null && (Boolean.TRUE.equals(req.getOverrideSalary())
                || req.getExpectedSalaryMinK() != null
                || req.getExpectedSalaryMaxK() != null
                || req.getHardFloorSalaryK() != null);
        Integer nextMinK = srcProfile != null ? srcProfile.getExpectedSalaryMinK() : null;
        Integer nextMaxK = srcProfile != null ? srcProfile.getExpectedSalaryMaxK() : null;
        Integer nextFloorK = srcProfile != null ? srcProfile.getHardFloorSalaryK() : null;
        if (overrideSalary) {
            if (Boolean.TRUE.equals(req.getOverrideSalary())) {
                nextMinK = normalizePositiveSalaryK(req.getExpectedSalaryMinK());
                nextMaxK = normalizePositiveSalaryK(req.getExpectedSalaryMaxK());
                nextFloorK = normalizePositiveSalaryK(req.getHardFloorSalaryK());
            } else {
                if (req.getExpectedSalaryMinK() != null) nextMinK = normalizePositiveSalaryK(req.getExpectedSalaryMinK());
                if (req.getExpectedSalaryMaxK() != null) nextMaxK = normalizePositiveSalaryK(req.getExpectedSalaryMaxK());
                if (req.getHardFloorSalaryK() != null) nextFloorK = normalizePositiveSalaryK(req.getHardFloorSalaryK());
            }
            if (nextMinK != null && nextMaxK != null && nextMinK > nextMaxK) {
                throw new IllegalArgumentException("期望薪资下限不能高于上限");
            }
        }

        Long srcEffectiveResumeId = src.getResumeId() != null
                ? src.getResumeId()
                : (srcProfile != null ? srcProfile.getActiveResumeId() : null);
        boolean clearResume = req != null && Boolean.TRUE.equals(req.getClearResume());
        Long targetResumeId = clearResume
                ? null
                : (req != null && req.getResumeId() != null ? req.getResumeId() : src.getResumeId());
        boolean switchingToGlobalDefault = clearResume;
        boolean switchingToAnotherMaster = !clearResume
                && targetResumeId != null
                && !Objects.equals(targetResumeId, srcEffectiveResumeId);
        boolean resumeSourceChanged = switchingToGlobalDefault || switchingToAnotherMaster;

        String nextSayHiOverride = (resumeSourceChanged || keywordsChanged) ? null : src.getSayHiOverride();

        boolean inheritPlatforms = req == null || !Boolean.FALSE.equals(req.getInheritPlatforms());
        List<String> platforms = inheritPlatforms
                ? resolveStoredPlatforms(src.getPlatformsJson())
                : List.of();

        final String finalTargetCity = requestedCity;
        final boolean finalClearDistricts = clearDistricts;
        final boolean finalOverrideSalary = overrideSalary;
        final Integer finalMinK = nextMinK;
        final Integer finalMaxK = nextMaxK;
        final Integer finalFloorK = nextFloorK;
        final boolean finalSwitchingToGlobalDefault = switchingToGlobalDefault;
        final boolean finalSwitchingToAnotherMaster = switchingToAnotherMaster;
        final Long finalTargetResumeId = targetResumeId;

        return createTrackInternal(CreateJobTrackRequest.builder()
                .name(name)
                .colorTag(nextColorAfter(src.getColorTag()))
                .enabled(true)
                .quotaWeight(src.getQuotaWeight())
                .resumeId(targetResumeId)
                .platforms(platforms)
                .searchKeywords(keywords)
                .sayHiOverride(nextSayHiOverride)
                .autoGreet(false)
                .inheritBaseline(false)
                .cloneFromTrackId(src.getId())
                .applyResumeDraft(false)
                .build(), seed -> {
            if (finalTargetCity != null) {
                seed.setHomeCity(finalTargetCity);
            }
            if (finalClearDistricts) {
                seed.setPreferredDistricts(new ArrayList<>());
            }
            if (finalOverrideSalary) {
                seed.setExpectedSalaryMinK(finalMinK);
                seed.setExpectedSalaryMaxK(finalMaxK);
                seed.setHardFloorSalaryK(finalFloorK);
            }
            if (finalSwitchingToGlobalDefault) {
                seed.setActiveResumeId(null);
                seed.setResumeText("");
                seed.setGreetingIntroduce("");
            } else if (finalSwitchingToAnotherMaster) {
                ResumeDerivedText derived = extractResumeDerivedText(finalTargetResumeId);
                seed.setResumeText(derived.resumeText());
                seed.setGreetingIntroduce(derived.greetingIntroduce());
            }
        });
    }

    private record ResumeDerivedText(String resumeText, String greetingIntroduce) {}

    private ResumeDerivedText extractResumeDerivedText(Long resumeId) {
        if (userResumeService == null || resumeId == null || resumeId <= 0) {
            return new ResumeDerivedText("", "");
        }
        try {
            UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(resumeId);
            if (detail == null) return new ResumeDerivedText("", "");
            String md = detail.draft() != null
                    && detail.draft().getStructuredMarkdown() != null
                    && !detail.draft().getStructuredMarkdown().isBlank()
                    ? detail.draft().getStructuredMarkdown()
                    : detail.sanitizedText();
            String resumeText = md != null && !md.isBlank() ? md : "";
            String greetingIntroduce = detail.summaryText() != null && !detail.summaryText().isBlank()
                    ? detail.summaryText()
                    : "";
            return new ResumeDerivedText(resumeText, greetingIntroduce);
        } catch (Exception e) {
            log.debug("读取母版简历派生正文与简介失败 (resumeId={}): {}", resumeId, e.getMessage());
            return new ResumeDerivedText("", "");
        }
    }

    /**
     * 检查给定平台列表中哪些平台当前关闭了「关键词搜索」（新复制的方向无自选期望绑定，关闭关键词搜索将无法采到新岗）。
     */
    public List<String> findPlatformsWithKeywordSearchDisabled(List<String> platforms) {
        if (platforms == null || platforms.isEmpty()) return List.of();
        List<String> disabled = new ArrayList<>();
        for (String raw : platforms) {
            String p = ScoringModels.normalizePlatform(raw);
            if (ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null) {
                var cfg = bossService.getFirstConfig();
                if (cfg != null && Integer.valueOf(0).equals(cfg.getEnableKeywordSearch())) {
                    disabled.add(p);
                }
            } else if (ScoringModels.PLATFORM_ZHILIAN.equals(p) && zhilianService != null) {
                var cfg = zhilianService.getFirstConfig();
                if (cfg != null && Integer.valueOf(0).equals(cfg.getEnableKeywordSearch())) {
                    disabled.add(p);
                }
            } else if (ScoringModels.PLATFORM_LIEPIN.equals(p) && liepinService != null) {
                var cfg = liepinService.getFirstConfig();
                if (cfg != null && Integer.valueOf(0).equals(cfg.getEnableKeywordSearch())) {
                    disabled.add(p);
                }
            } else if (ScoringModels.PLATFORM_JOB51.equals(p) && job51Service != null) {
                var cfg = job51Service.getFirstConfig();
                if (cfg != null && Integer.valueOf(0).equals(cfg.getEnableKeywordSearch())) {
                    disabled.add(p);
                }
            } else if (ScoringModels.PLATFORM_WPIN.equals(p) && wpinService != null) {
                var cfg = wpinService.getConfig();
                if (cfg != null && !cfg.isEnableKeywordSearch()) {
                    disabled.add(p);
                }
            } else if (ScoringModels.PLATFORM_GXRC.equals(p) && gxrcService != null) {
                var cfg = gxrcService.getConfig();
                if (cfg != null && !cfg.isEnableKeywordSearch()) {
                    disabled.add(p);
                }
            }
        }
        return disabled;
    }

    private static Integer normalizePositiveSalaryK(Integer v) {
        return (v != null && v > 0) ? v : null;
    }

    private static String stripCitySuffix(String city) {
        if (city == null) return "";
        String t = city.trim();
        if (PreferenceProfileService.isNationwideCity(t)) return "全国";
        if (t.endsWith("市") && t.length() > 1) {
            return t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static boolean isSameCityName(String a, String b) {
        String na = stripCitySuffix(a);
        String nb = stripCitySuffix(b);
        return na.equalsIgnoreCase(nb);
    }

    static String buildCityDuplicatedTrackName(String sourceName, String sourceCity, String targetCity) {
        String base = sourceName != null ? sourceName.trim() : "求职方向";
        String oldCityShort = stripCitySuffix(sourceCity);
        if (!oldCityShort.isEmpty()) {
            String escaped = Pattern.quote(oldCityShort);
            String stripped = base.replaceFirst("(?:[\\s·•・\\-_/]+|[（(])" + escaped + "市?[）)]?$", "").trim();
            if (!stripped.isEmpty()) {
                base = stripped;
            }
        }
        String nextCityShort = stripCitySuffix(targetCity);
        if (nextCityShort.isEmpty()) {
            return trimLen(base + "（副本）", 32);
        }
        int maxBaseLen = Math.max(4, 32 - 1 - nextCityShort.length());
        return trimLen(base, maxBaseLen) + "·" + nextCityShort;
    }

    public JobTrackDto updateTrack(Long trackId, UpdateJobTrackRequest req) {
        if (req == null) return getTrackDto(trackId);
        JobTrackEntity updated = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    JobTrackEntity cur = requireTrackEntity(trackId);
                    if (req.getName() != null) {
                        String n = sanitizeName(req.getName());
                        if (n.isBlank()) throw new IllegalArgumentException("求职岗位名称不能为空");
                        cur.setName(n);
                    }
                    if (req.getColorTag() != null && JobTrackModels.VALID_COLORS.contains(req.getColorTag().trim())) {
                        cur.setColorTag(req.getColorTag().trim());
                    }
                    if (req.getEnabled() != null) {
                        cur.setEnabled(req.getEnabled() ? 1 : 0);
                    }
                    if (req.getPriority() != null) {
                        cur.setPriority(Math.max(1, Math.min(999, req.getPriority())));
                    }
                    if (req.getQuotaWeight() != null) {
                        cur.setQuotaWeight(Math.max(1, Math.min(5, req.getQuotaWeight())));
                    }
                    Long prevResumeId = cur.getResumeId();
                    boolean clearResume = Boolean.TRUE.equals(req.getClearResume());
                    if (clearResume) {
                        cur.setResumeId(null);
                    } else if (req.getResumeId() != null) {
                        cur.setResumeId(validateMasterResumeId(req.getResumeId()));
                    }
                    boolean resumeSourceSwitched = clearResume
                            || (req.getResumeId() != null && !Objects.equals(cur.getResumeId(), prevResumeId));
                    List<String> prevPlatforms = resolveStoredPlatforms(cur.getPlatformsJson());
                    List<String> nextPlatforms = null;
                    if (req.getPlatforms() != null) {
                        nextPlatforms = normalizePlatforms(req.getPlatforms(), true);
                        cur.setPlatformsJson(toJsonArray(nextPlatforms));
                    }
                    if (req.getSearchKeywords() != null) {
                        List<String> kws = cleanKeywords(req.getSearchKeywords());
                        cur.setSearchKeywordsJson(toJsonArray(kws));
                    }
                    if (req.getSayHiOverride() != null) {
                        cur.setSayHiOverride(sanitizeGreeting(req.getSayHiOverride()));
                    }
                    if (req.getAutoGreet() != null) {
                        cur.setAutoGreet(req.getAutoGreet() ? 1 : 0);
                    }
                    LocalDateTime now = LocalDateTime.now();
                    cur.setUpdatedAt(now);
                    UpdateWrapper<JobTrackEntity> write = new UpdateWrapper<JobTrackEntity>().eq("id", trackId);
                    boolean resumeChanged = Boolean.TRUE.equals(req.getClearResume()) || req.getResumeId() != null;
                    if (resumeChanged && cur.getResumeId() == null) {
                        write.set("resume_id", null);
                    }
                    if (req.getSayHiOverride() != null && cur.getSayHiOverride() == null) {
                        write.set("say_hi_override", null);
                    }
                    jobTrackMapper.update(cur, write);
                    if (nextPlatforms != null && expectationBindingMapper != null) {
                        Set<String> prevSet = new LinkedHashSet<>(prevPlatforms);
                        Set<String> nextSet = new LinkedHashSet<>(nextPlatforms);
                        for (String plat : JobTrackModels.ALL_PLATFORMS) {
                            boolean wasBound = prevSet.contains(plat);
                            boolean nowBound = nextSet.contains(plat);
                            if (wasBound == nowBound) continue;
                            expectationBindingMapper.update(null, new UpdateWrapper<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity>()
                                    .eq("platform", plat)
                                    .eq("track_id", trackId)
                                    .eq("removed_on_platform", 0)
                                    .eq("dismissed", 0)
                                    .set("enabled", nowBound ? 1 : 0)
                                    .set("updated_at", now));
                        }
                    }
                    if (resumeChanged) {
                        boolean isDefault = Integer.valueOf(1).equals(cur.getIsDefault());
                        if (resumeSourceSwitched) {
                            ResumeDerivedText derived = cur.getResumeId() != null
                                    ? extractResumeDerivedText(cur.getResumeId())
                                    : new ResumeDerivedText("", "");
                            preferenceProfileService.syncProfileResumeBinding(
                                    cur.getProfileId(), cur.getResumeId(), isDefault,
                                    derived.resumeText(), derived.greetingIntroduce());
                        } else {
                            preferenceProfileService.updateProfileActiveResumeId(cur.getProfileId(), cur.getResumeId(), isDefault);
                        }
                    }
                    if (req.getSearchKeywords() != null) {
                        preferenceProfileService.updateProfileTargetRoles(cur.getProfileId(), parseStringList(cur.getSearchKeywordsJson()));
                    }
                    return cur;
                }
        );
        return getTrackDto(updated.getId());
    }

    /**
     * 切换默认主岗（并同步切换 user_preference_profile.is_active）。
     */
    public JobTrackDto setDefaultTrack(Long trackId) {
        JobTrackEntity target = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    JobTrackEntity cur = requireTrackEntity(trackId);
                    jobTrackMapper.update(null, new UpdateWrapper<JobTrackEntity>()
                            .ne("id", trackId)
                            .eq("is_default", 1)
                            .set("is_default", 0));
                    cur.setIsDefault(1);
                    cur.setEnabled(1);
                    cur.setUpdatedAt(LocalDateTime.now());
                    jobTrackMapper.updateById(cur);
                    preferenceProfileService.setActiveProfileId(cur.getProfileId());
                    if (cur.getResumeId() != null && cur.getResumeId() > 0) {
                        preferenceProfileService.updateProfileActiveResumeId(cur.getProfileId(), cur.getResumeId(), true);
                    }
                    return cur;
                }
        );
        return getTrackDto(target.getId());
    }

    /**
     * 删除求职岗位（至少保留 1 个；若删除默认岗自动顺延给下一个轨道，并清理该轨道独立评分）。
     */
    public void deleteTrack(Long trackId) {
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    List<JobTrackEntity> all = listTrackEntitiesRaw();
                    if (all.size() <= 1) {
                        throw new IllegalArgumentException("至少需要保留 1 个求职岗位，无法删除最后一个岗位");
                    }
                    JobTrackEntity target = requireTrackEntity(trackId);
                    boolean wasDefault = Integer.valueOf(1).equals(target.getIsDefault());
                    jobTrackMapper.deleteById(trackId);
                    if (analysisTaskMapper != null) {
                        analysisTaskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>()
                                .eq("track_id", trackId)
                                .in("status", JobAnalysisQueueService.ACTIVE_STATUSES)
                                .set("status", JobAnalysisQueueService.STATUS_CANCELLED)
                                .set("error_message", "求职岗位已删除")
                                .set("finished_at", LocalDateTime.now()));
                    }
                    if (evaluationMapper != null) {
                        evaluationMapper.delete(new QueryWrapper<JobEvaluationEntity>().eq("track_id", trackId));
                    }
                    if (evaluationHistoryMapper != null) {
                        evaluationHistoryMapper.delete(new QueryWrapper<JobEvaluationHistoryEntity>()
                                .eq("track_id", trackId));
                    }
                    if (expectationBindingMapper != null) {
                        expectationBindingMapper.update(null, new UpdateWrapper<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity>()
                                .eq("track_id", trackId)
                                .set("track_id", null)
                                .set("enabled", 0)
                                .set("dismissed", 1)
                                .set("updated_at", LocalDateTime.now()));
                    }
                    JobTrackEntity nextDefault = null;
                    if (wasDefault) {
                        List<JobTrackEntity> remaining = listTrackEntitiesRaw();
                        if (!remaining.isEmpty()) {
                            nextDefault = remaining.stream()
                                    .filter(t -> Integer.valueOf(1).equals(t.getEnabled()))
                                    .findFirst()
                                    .orElse(remaining.get(0));
                            nextDefault.setIsDefault(1);
                            nextDefault.setEnabled(1);
                            jobTrackMapper.updateById(nextDefault);
                        }
                    }
                    preferenceProfileService.deleteProfileById(target.getProfileId());
                    if (nextDefault != null) preferenceProfileService.setActiveProfileId(nextDefault.getProfileId());
                    return nextDefault;
                }
        );
    }

    /**
     * 当默认轨道在旧 `/api/scoring/profile` 接口中保存了 targetRoles 或 activeResumeId 时，保持 job_track 同步一致。
     */
    public void syncTrackMetadataFromProfile(Long trackId, PreferenceProfileDto profile) {
        if (trackId == null || profile == null) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    JobTrackEntity cur = jobTrackMapper.selectById(trackId);
                    if (cur == null) return null;
                    if (profile.getTargetRoles() != null && !profile.getTargetRoles().isEmpty()) {
                        cur.setSearchKeywordsJson(toJsonArray(profile.getTargetRoles()));
                    }
                    if (profile.getActiveResumeId() != null) {
                        cur.setResumeId(profile.getActiveResumeId());
                    }
                    cur.setUpdatedAt(LocalDateTime.now());
                    jobTrackMapper.updateById(cur);
                    return cur;
                }
        );
    }

    /**
     * 查找绑定到指定平台的启用求职岗位，按公平轮转顺序（最久未执行优先，其次 priority ASC, id ASC）排列。
     */
    public List<JobTrackEntity> listEnabledTracksForPlatform(String platform) {
        String norm = ScoringModels.normalizePlatform(platform);
        List<JobTrackEntity> all = listTrackEntities();
        List<JobTrackEntity> matched = new ArrayList<>();
        for (JobTrackEntity t : all) {
            if (isEnabledOnPlatform(t, norm)) {
                matched.add(t);
            }
        }
        matched.sort(Comparator
                .comparing(JobTrackEntity::getLastRunAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingInt(t -> t.getPriority() != null ? t.getPriority() : 100)
                .thenComparingLong(t -> t.getId() != null ? t.getId() : Long.MAX_VALUE));
        return matched;
    }

    private static boolean isEnabledOnPlatform(JobTrackEntity track, String platform) {
        return track != null && Integer.valueOf(1).equals(track.getEnabled())
                && resolveStoredPlatforms(track.getPlatformsJson()).contains(platform);
    }

    /**
     * 批量更新指定平台下挂载的求职岗位集合（支持全选、多选、单选及全取消 0 选）。
     */
    public List<JobTrackDto> updatePlatformBindings(String platform, List<Long> trackIds) {
        String norm = ScoringModels.normalizePlatform(platform);
        if (!JobTrackModels.ALL_PLATFORMS.contains(norm)) {
            throw new IllegalArgumentException("不支持的招聘平台: " + platform);
        }
        Set<Long> targetIds = new LinkedHashSet<>();
        if (trackIds != null) {
            for (Long id : trackIds) {
                if (id != null && id > 0) targetIds.add(id);
            }
        }
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    ensureDefaultTrackExists();
                    List<JobTrackEntity> all = listTrackEntitiesRaw();
                    LocalDateTime now = LocalDateTime.now();
                    for (JobTrackEntity t : all) {
                        List<String> curPlats = resolveStoredPlatforms(t.getPlatformsJson());
                        boolean shouldBind = targetIds.contains(t.getId());
                        boolean currentlyBound = curPlats.contains(norm);
                        if (shouldBind && !currentlyBound && isBaselineOnly(t, curPlats,
                                resolveTrackKeywords(t, preferenceProfileService.getProfileById(t.getProfileId())))) {
                            continue;
                        }
                        if (shouldBind == currentlyBound) continue;
                        LinkedHashSet<String> next = new LinkedHashSet<>(curPlats);
                        if (shouldBind) {
                            next.add(norm);
                        } else {
                            next.remove(norm);
                        }
                        t.setPlatformsJson(toJsonArray(new ArrayList<>(next)));
                        t.setUpdatedAt(now);
                        jobTrackMapper.updateById(t);
                        // 同步联动该方向名下绑定的平台自选期望启停（不覆盖平台已删或已手动移除条目），确保单开关一致不分裂
                        if (expectationBindingMapper != null) {
                            expectationBindingMapper.update(null, new UpdateWrapper<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity>()
                                    .eq("platform", norm)
                                    .eq("track_id", t.getId())
                                    .eq("removed_on_platform", 0)
                                    .eq("dismissed", 0)
                                    .set("enabled", shouldBind ? 1 : 0)
                                    .set("updated_at", now));
                        }
                    }
                    return null;
                }
        );
        if (ScoringModels.PLATFORM_SOE.equals(norm) && configService != null) {
            try {
                configService.updateConfig(CFG_SOE_BINDINGS_CUSTOMIZED, "1");
            } catch (Exception e) {
                log.debug("记录央国企岗位绑定自定义标记失败: {}", e.getMessage());
            }
        }
        return listTracks(norm);
    }

    /**
     * 确保指定求职方向已挂载某招聘平台（跨平台同名自动合并或启用平台自选期望时调用，绝不移除已有其他平台）。
     */
    public void ensureTrackBoundToPlatform(Long trackId, String platform) {
        if (trackId == null || trackId <= 0) return;
        String norm = ScoringModels.normalizePlatform(platform);
        if (!JobTrackModels.ALL_PLATFORMS.contains(norm)) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    JobTrackEntity entity = jobTrackMapper.selectById(trackId);
                    if (entity == null) return null;
                    List<String> cur = resolveStoredPlatforms(entity.getPlatformsJson());
                    if (cur.contains(norm)) return null;
                    LinkedHashSet<String> next = new LinkedHashSet<>(cur);
                    next.add(norm);
                    entity.setPlatformsJson(toJsonArray(new ArrayList<>(next)));
                    entity.setUpdatedAt(LocalDateTime.now());
                    jobTrackMapper.updateById(entity);
                    return null;
                }
        );
    }

    /**
     * 解析本次平台采集要串行执行的轨道列表：
     * - 指定 explicitTrackId：仅在该方向已绑定当前平台且启用时执行；
     * - 未指定：返回绑定本平台的全部启用轨道（按 Weighted Round-Robin 排序）；若用户全部取消勾选则返回空列表。
     */
    public List<JobTrackEntity> resolveExecutionTracks(String platform, Long explicitTrackId) {
        if (explicitTrackId != null && explicitTrackId > 0) {
            JobTrackEntity track = getTrackEntityById(explicitTrackId);
            return isEnabledOnPlatform(track, ScoringModels.normalizePlatform(platform)) ? List.of(track) : List.of();
        }
        return listEnabledTracksForPlatform(platform);
    }

    public List<JobTrackEntity> resolveExecutionTracksForIds(String platform, List<Long> explicitTrackIds) {
        if (explicitTrackIds == null || explicitTrackIds.isEmpty()) {
            return listEnabledTracksForPlatform(platform);
        }
        String norm = ScoringModels.normalizePlatform(platform);
        List<JobTrackEntity> out = new ArrayList<>();
        for (Long id : new LinkedHashSet<>(explicitTrackIds)) {
            if (id == null || id <= 0) continue;
            JobTrackEntity track = getTrackEntityById(id);
            if (isEnabledOnPlatform(track, norm)) {
                out.add(track);
            }
        }
        return out;
    }

    public boolean hasExecutableTrack(String platform, Long explicitTrackId) {
        return !resolveExecutionTracks(platform, explicitTrackId).isEmpty();
    }

    public boolean hasExecutableTracks(String platform, List<Long> explicitTrackIds) {
        return !resolveExecutionTracksForIds(platform, explicitTrackIds).isEmpty();
    }

    public record TrackIdScope(State state, List<Long> ids) {
        public enum State { OMITTED, VALID, INVALID }

        public boolean isInvalid() {
            return state == State.INVALID;
        }
    }

    /** 仅允许未提供方向参数的请求使用平台默认快扫范围。 */
    public static TrackIdScope parseRequestedTrackIds(Map<String, Object> body, String queryTrackId) {
        TrackIdScope invalid = new TrackIdScope(TrackIdScope.State.INVALID, List.of());
        Long queryId = parsePositiveTrackId(queryTrackId);
        if (queryTrackId != null && queryId == null) return invalid;

        Long bodyId = body != null ? parsePositiveTrackId(body.get("trackId")) : null;
        if (body != null && body.containsKey("trackId") && bodyId == null) return invalid;

        if (body != null && body.containsKey("trackIds")) {
            if (!(body.get("trackIds") instanceof List<?> items) || items.isEmpty()) return invalid;
            LinkedHashSet<Long> ids = new LinkedHashSet<>();
            for (Object item : items) {
                Long id = parsePositiveTrackId(item);
                if (id == null) return invalid;
                ids.add(id);
            }
            return new TrackIdScope(TrackIdScope.State.VALID, List.copyOf(ids));
        }

        Long singleId = queryId != null ? queryId : bodyId;
        return singleId != null
                ? new TrackIdScope(TrackIdScope.State.VALID, List.of(singleId))
                : new TrackIdScope(TrackIdScope.State.OMITTED, List.of());
    }

    private static Long parsePositiveTrackId(Object raw) {
        if (!(raw instanceof String || raw instanceof Integer || raw instanceof Long || raw instanceof BigInteger)) {
            return null;
        }
        try {
            long id = Long.parseLong(raw.toString().trim());
            return id > 0 ? id : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 按 quota_weight 公平切分单轮详情/扫描预算（预算有限时按执行顺序分配，包含零份额）。
     */
    public static Map<Long, Integer> allocateFairBudgets(List<JobTrackEntity> tracks, int totalLimit) {
        Map<Long, Integer> allocation = new LinkedHashMap<>();
        if (tracks == null || tracks.isEmpty()) return allocation;
        int budget = Math.max(0, totalLimit);
        int guaranteed = Math.min(budget, tracks.size());
        int remaining = budget - guaranteed;
        int weightSum = tracks.stream().mapToInt(JobTrackService::quotaWeight).sum();
        int assigned = 0;
        for (int i = 0; i < tracks.size(); i++) {
            JobTrackEntity track = tracks.get(i);
            int share = (i < guaranteed ? 1 : 0) + (int) ((long) remaining * quotaWeight(track) / weightSum);
            allocation.put(track.getId(), share);
            assigned += share;
        }
        for (JobTrackEntity track : tracks) {
            if (assigned == budget) break;
            allocation.computeIfPresent(track.getId(), (id, share) -> share + 1);
            assigned++;
        }
        return allocation;
    }

    private static int quotaWeight(JobTrackEntity track) {
        return Math.max(1, track.getQuotaWeight() != null ? track.getQuotaWeight() : 1);
    }

    public void markTrackRunCompleted(Long trackId) {
        if (trackId == null || trackId <= 0) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    jobTrackMapper.update(null, new UpdateWrapper<JobTrackEntity>()
                            .eq("id", trackId)
                            .set("last_run_at", LocalDateTime.now()));
                    return 1;
                }
        );
    }

    /**
     * 为 Boss 单轨道执行构建运行时 BossConfig 副本（不修改持久化 boss_config，保留账号级风控与登录配置；
     * 城市/薪资/行业/经验/学历/规模/融资/职位类型统一按 Boss 字典表转换为标准编码）。
     */
    public BossConfig buildRuntimeBossConfig(BossConfig base, JobTrackEntity track, PreferenceProfileDto profile) {
        if (base == null || track == null) return base;
        BossConfig copy = new BossConfig();
        copy.setDebugger(base.getDebugger());
        copy.setSayHi(base.getSayHi());
        List<String> trackKeywords = resolveTrackKeywords(track, profile);
        copy.setKeywords(!trackKeywords.isEmpty() ? trackKeywords : base.getKeywords());

        // 1. 城市编码（按 boss_option 字典转为真实编码；显式填写的城市未命中字典时退回全国纯采集并强制关闭自动打招呼，绝不静默沿用旧城市）
        String rawBossCity = profile != null ? profile.getHomeCity() : null;
        String bossCityCode = resolveBossCityCode(rawBossCity);
        boolean unresolvedCity = bossCityCode == null && rawBossCity != null && !rawBossCity.isBlank();
        if (bossCityCode != null && !bossCityCode.isBlank()) {
            copy.setCityCode(List.of(bossCityCode));
        } else if (unresolvedCity) {
            log.warn("Boss 城市字典未命中「{}」，本轮按全国纯采集并关闭自动打招呼", rawBossCity.trim());
            copy.setCityCode(List.of(BossService.NATIONWIDE_CITY_CODE));
        } else {
            copy.setCityCode(base.getCityCode());
        }
        copy.setCustomCityCode(base.getCustomCityCode());

        // 2. 薪资档位（无方向期望时继承平台设置）
        boolean hasTrackSalary = hasSalaryPreference(profile);
        copy.setSalary(hasTrackSalary ? resolveBossSalaryCodes(profile) : base.getSalary());

        // 3. 行业 / 经验 / 学历 / 规模 / 融资 / 职位类型（统一转为 Boss 编码）
        List<String> indCodes = resolveBossOptionCodes("industry", profile != null ? profile.getPreferredIndustries() : null);
        copy.setIndustry(!indCodes.isEmpty() ? indCodes : base.getIndustry());

        List<String> expCodes = resolveBossOptionCodes("experience", profile != null ? profile.getPreferredExperiences() : null);
        copy.setExperience(!expCodes.isEmpty() ? expCodes : base.getExperience());

        List<String> degCodes = resolveBossOptionCodes("degree", profile != null ? profile.getPreferredDegrees() : null);
        copy.setDegree(!degCodes.isEmpty() ? degCodes : base.getDegree());

        List<String> scaleCodes = resolveBossOptionCodes("scale", profile != null ? profile.getPreferredScales() : null);
        copy.setScale(!scaleCodes.isEmpty() ? scaleCodes : base.getScale());

        List<String> stageCodes = resolveBossOptionCodes("stage", profile != null ? profile.getPreferredStages() : null);
        copy.setStage(!stageCodes.isEmpty() ? stageCodes : base.getStage());

        String jobTypeCode = resolveBossJobTypeCode(profile != null ? profile.getJobType() : null);
        copy.setJobType(jobTypeCode != null && !jobTypeCode.isBlank() ? jobTypeCode : base.getJobType());

        copy.setEnableAI(base.getEnableAI());
        copy.setFilterDeadHR(profile != null ? Boolean.valueOf(profile.isFilterDeadHr()) : base.getFilterDeadHR());
        copy.setSendImgResume(base.getSendImgResume());
        copy.setExpectedSalary(hasTrackSalary
                ? List.of(Objects.requireNonNullElse(profile.getExpectedSalaryMinK(), 0),
                          Objects.requireNonNullElse(profile.getExpectedSalaryMaxK(), 0))
                : base.getExpectedSalary());
        copy.setWaitTime(base.getWaitTime());
        copy.setDeadStatus(base.getDeadStatus());
        copy.setAllowRepeatChat(base.getAllowRepeatChat());
        copy.setRepeatChatMessages(base.getRepeatChatMessages());
        copy.setDailyGreetLimit(base.getDailyGreetLimit());
        copy.setAutoGreet(unresolvedCity ? Boolean.FALSE : base.getAutoGreet());
        copy.setMonitorEnabled(base.getMonitorEnabled());
        copy.setMonitorIntervalMinutes(base.getMonitorIntervalMinutes());
        copy.setMonitorActiveHours(base.getMonitorActiveHours());
        copy.setMonitorMaxScan(base.getMonitorMaxScan());
        copy.setFullMaxScan(base.getFullMaxScan());
        copy.setMonitorPreferLatestSort(base.getMonitorPreferLatestSort());
        copy.setMonitorDetailClickLimit(base.getMonitorDetailClickLimit());
        copy.setFullDetailClickLimit(base.getFullDetailClickLimit());
        copy.setFullRefreshExisting(base.getFullRefreshExisting());
        copy.setMonitorDailyDetailLimit(base.getMonitorDailyDetailLimit());
        copy.setMonitorDetailCooldownHours(base.getMonitorDetailCooldownHours());
        copy.setMonitorRescanGrades(base.getMonitorRescanGrades());
        copy.setEnableExpectFeed(base.getEnableExpectFeed());
        copy.setEnableKeywordSearch(base.getEnableKeywordSearch());
        copy.setDefaultResumeId(track.getResumeId() != null ? track.getResumeId() : base.getDefaultResumeId());
        return copy;
    }

    public LiepinConfig buildRuntimeLiepinConfig(LiepinConfig base, JobTrackEntity track, PreferenceProfileDto profile) {
        if (base == null || track == null) return base;
        LiepinConfig copy = new LiepinConfig();
        List<String> kws = resolveTrackKeywords(track, profile);
        copy.setKeywords(!kws.isEmpty() ? kws : base.getKeywords());

        // 城市编码（按 liepin_option 映射为真实城市码；“全国/不限”映射为 ""；若显式配置了城市但字典未命中则退回全国并告警，绝不静默误采默认“上海”）
        String rawLpCity = profile != null ? profile.getHomeCity() : null;
        String lpCity = resolveLiepinCityCode(rawLpCity);
        boolean unresolvedCity = lpCity == null && rawLpCity != null && !rawLpCity.isBlank();
        if (lpCity != null) {
            copy.setCityCode(lpCity);
        } else if (unresolvedCity) {
            log.warn("猎聘城市字典未命中「{}」，本轮按全国纯采集", rawLpCity.trim());
            copy.setCityCode("");
        } else {
            copy.setCityCode(base.getCityCode());
        }

        // 猎聘仅发送双边区间，单边期望交给本地规则处理。
        copy.setSalary(hasSalaryPreference(profile)
                ? PlatformSalaryFilters.liepinCode(profile.getExpectedSalaryMinK(), profile.getExpectedSalaryMaxK())
                : base.getSalary());

        copy.setAutoDeliver(unresolvedCity ? Boolean.FALSE : base.getAutoDeliver());
        copy.setMonitorEnabled(base.getMonitorEnabled());
        copy.setMonitorIntervalMinutes(base.getMonitorIntervalMinutes());
        copy.setMonitorActiveHours(base.getMonitorActiveHours());
        copy.setMonitorMaxScan(base.getMonitorMaxScan());
        copy.setFullMaxScan(base.getFullMaxScan());
        copy.setMonitorDetailClickLimit(base.getMonitorDetailClickLimit());
        copy.setFullDetailClickLimit(base.getFullDetailClickLimit());
        copy.setFullRefreshExisting(base.getFullRefreshExisting());
        copy.setMonitorDailyDetailLimit(base.getMonitorDailyDetailLimit());
        copy.setMonitorDetailCooldownHours(base.getMonitorDetailCooldownHours());
        copy.setMonitorRescanGrades(base.getMonitorRescanGrades());
        copy.setDailyDeliverLimit(base.getDailyDeliverLimit());
        copy.setEnableExpectFeed(base.getEnableExpectFeed());
        copy.setEnableKeywordSearch(base.getEnableKeywordSearch());
        return copy;
    }

    public ZhilianConfig buildRuntimeZhilianConfig(ZhilianConfig base, JobTrackEntity track, PreferenceProfileDto profile) {
        if (base == null || track == null) return base;
        ZhilianConfig copy = new ZhilianConfig();
        List<String> kws = resolveTrackKeywords(track, profile);
        copy.setKeywords(!kws.isEmpty() ? kws : base.getKeywords());

        // 城市编码（按 zhilian_option 映射为真实城市码；“全国/不限”映射为 "0"；若显式配置了城市但字典未命中则退回全国并告警）
        String rawZlCity = profile != null ? profile.getHomeCity() : null;
        String zlCity = resolveZhilianCityCode(rawZlCity);
        boolean unresolvedCity = zlCity == null && rawZlCity != null && !rawZlCity.isBlank();
        if (zlCity != null) {
            copy.setCityCode(zlCity);
        } else if (unresolvedCity) {
            log.warn("智联城市字典未命中「{}」，本轮按全国纯采集", rawZlCity.trim());
            copy.setCityCode("0");
        } else {
            copy.setCityCode(base.getCityCode());
        }

        // 智联仅发送双边区间，单边期望交给本地规则处理。
        copy.setSalary(hasSalaryPreference(profile)
                ? PlatformSalaryFilters.zhilianRange(profile.getExpectedSalaryMinK(), profile.getExpectedSalaryMaxK())
                : base.getSalary());

        copy.setAutoDeliver(unresolvedCity ? Boolean.FALSE : base.getAutoDeliver());
        copy.setMonitorEnabled(base.getMonitorEnabled());
        copy.setMonitorIntervalMinutes(base.getMonitorIntervalMinutes());
        copy.setMonitorActiveHours(base.getMonitorActiveHours());
        copy.setMonitorMaxScan(base.getMonitorMaxScan());
        copy.setFullMaxScan(base.getFullMaxScan());
        copy.setMonitorDetailClickLimit(base.getMonitorDetailClickLimit());
        copy.setFullDetailClickLimit(base.getFullDetailClickLimit());
        copy.setFullRefreshExisting(base.getFullRefreshExisting());
        copy.setMonitorDailyDetailLimit(base.getMonitorDailyDetailLimit());
        copy.setMonitorDetailCooldownHours(base.getMonitorDetailCooldownHours());
        copy.setMonitorRescanGrades(base.getMonitorRescanGrades());
        copy.setDailyDeliverLimit(base.getDailyDeliverLimit());
        copy.setEnableExpectFeed(base.getEnableExpectFeed());
        copy.setEnableKeywordSearch(base.getEnableKeywordSearch());
        return copy;
    }

    public Job51Config buildRuntimeJob51Config(Job51Config base, JobTrackEntity track, PreferenceProfileDto profile) {
        if (base == null || track == null) return base;
        Job51Config copy = new Job51Config();
        List<String> kws = resolveTrackKeywords(track, profile);
        copy.setKeywords(!kws.isEmpty() ? kws : base.getKeywords());

        // 地区编码列表（按 job51_option 映射为真实地区码；“全国/不限”映射为空列表；若显式配置了城市但字典未命中则退回全国并告警）
        String rawJ51City = profile != null ? profile.getHomeCity() : null;
        List<String> j51Areas = resolveJob51AreaCodes(rawJ51City);
        boolean unresolvedCity = j51Areas == null && rawJ51City != null && !rawJ51City.isBlank();
        if (j51Areas != null) {
            copy.setJobArea(j51Areas);
        } else if (unresolvedCity) {
            log.warn("51job 地区字典未命中「{}」，本轮按全国纯采集", rawJ51City.trim());
            copy.setJobArea(Collections.emptyList());
        } else {
            copy.setJobArea(base.getJobArea());
        }

        // 薪资档位编码列表（按期望区间重叠筛选）
        copy.setSalary(hasSalaryPreference(profile) ? resolveJob51SalaryCodes(profile) : base.getSalary());

        copy.setAutoDeliver(unresolvedCity ? Boolean.FALSE : base.getAutoDeliver());
        copy.setMonitorEnabled(base.getMonitorEnabled());
        copy.setMonitorIntervalMinutes(base.getMonitorIntervalMinutes());
        copy.setMonitorActiveHours(base.getMonitorActiveHours());
        copy.setMonitorMaxScan(base.getMonitorMaxScan());
        copy.setFullMaxScan(base.getFullMaxScan());
        copy.setMonitorDetailClickLimit(base.getMonitorDetailClickLimit());
        copy.setFullDetailClickLimit(base.getFullDetailClickLimit());
        copy.setFullRefreshExisting(base.getFullRefreshExisting());
        copy.setMonitorDailyDetailLimit(base.getMonitorDailyDetailLimit());
        copy.setMonitorDetailCooldownHours(base.getMonitorDetailCooldownHours());
        copy.setMonitorRescanGrades(base.getMonitorRescanGrades());
        copy.setDailyDeliverLimit(base.getDailyDeliverLimit());
        copy.setEnableExpectFeed(base.getEnableExpectFeed());
        copy.setEnableKeywordSearch(base.getEnableKeywordSearch());
        return copy;
    }

    private String resolveBossCityCode(String rawCity) {
        if (rawCity == null || rawCity.isBlank()) return null;
        String trimmed = rawCity.trim();
        if ("全国".equals(trimmed) || "不限".equals(trimmed)) return BossService.NATIONWIDE_CITY_CODE;
        if (bossService == null) return null;
        String normalized = bossService.normalizeCityToName(trimmed);
        BossOptionEntity opt = bossService.findOptionByTypeAndName("city", normalized);
        if (opt == null && normalized.endsWith("市") && normalized.length() > 1) {
            opt = bossService.findOptionByTypeAndName("city", normalized.substring(0, normalized.length() - 1));
        }
        if (opt == null) {
            opt = bossService.getOptionByTypeAndCode("city", trimmed);
        }
        if (opt != null && opt.getCode() != null && !opt.getCode().isBlank() && !"0".equals(opt.getCode().trim())) {
            return opt.getCode().trim();
        }
        return null;
    }

    private static boolean hasSalaryPreference(PreferenceProfileDto profile) {
        return profile != null && PlatformSalaryFilters.hasBounds(profile.getExpectedSalaryMinK(), profile.getExpectedSalaryMaxK());
    }

    private List<String> resolveBossSalaryCodes(PreferenceProfileDto profile) {
        if (bossService == null) return Collections.emptyList();
        List<BossOptionEntity> opts = bossService.getOptionsByType("salary");
        if (opts == null || opts.isEmpty()) return Collections.emptyList();
        List<String> optionNames = opts.stream()
                .filter(Objects::nonNull)
                .map(BossOptionEntity::getName)
                .filter(n -> n != null && !n.isBlank())
                .toList();
        List<String> labels = PreferenceProfileService.mapSalaryRangeToBossLabels(
                profile.getExpectedSalaryMinK(), profile.getExpectedSalaryMaxK(), optionNames);
        return resolveBossOptionCodes("salary", labels);
    }

    private List<String> resolveBossOptionCodes(String type, List<String> names) {
        if (bossService == null || names == null || names.isEmpty()) return Collections.emptyList();
        List<String> filtered = names.stream()
                .filter(s -> s != null && !s.isBlank() && !"不限".equals(s.trim()))
                .map(String::trim)
                .toList();
        if (filtered.isEmpty()) return Collections.emptyList();
        List<String> codes = bossService.toCodes(type, filtered);
        if (codes == null || codes.isEmpty()) return Collections.emptyList();
        LinkedHashSet<String> valid = new LinkedHashSet<>();
        for (String c : codes) {
            if (c != null && !c.isBlank() && !"0".equals(c.trim())) {
                valid.add(c.trim());
            }
        }
        return new ArrayList<>(valid);
    }

    private String resolveBossJobTypeCode(String rawJobType) {
        if (bossService == null || rawJobType == null || rawJobType.isBlank()) return null;
        String trimmed = rawJobType.trim();
        if ("不限".equals(trimmed)) return com.zeqi.worker.utils.Constant.UNLIMITED_CODE;
        BossOptionEntity byCode = bossService.getOptionByTypeAndCode("jobType", trimmed);
        if (byCode != null && byCode.getCode() != null && !byCode.getCode().isBlank()) {
            return byCode.getCode().trim();
        }
        BossOptionEntity byName = bossService.findOptionByTypeAndName("jobType", trimmed);
        if (byName != null && byName.getCode() != null && !byName.getCode().isBlank()) {
            return byName.getCode().trim();
        }
        return null;
    }

    private String resolveLiepinCityCode(String rawCity) {
        if (rawCity == null || rawCity.isBlank()) return null;
        String trimmed = rawCity.trim();
        if ("不限".equals(trimmed) || "全国".equals(trimmed)) return "";
        if (trimmed.chars().allMatch(Character::isDigit)) return trimmed;
        if (liepinService == null) return null;
        String code = liepinService.getCodeByTypeAndName("city", trimmed);
        if (code == null || code.isBlank()) {
            String alias = trimmed.endsWith("市") && trimmed.length() > 1
                    ? trimmed.substring(0, trimmed.length() - 1) : trimmed + "市";
            code = liepinService.getCodeByTypeAndName("city", alias);
        }
        return (code != null && !code.isBlank()) ? code.trim() : null;
    }

    private String resolveZhilianCityCode(String rawCity) {
        if (rawCity == null || rawCity.isBlank()) return null;
        String trimmed = rawCity.trim();
        if ("不限".equals(trimmed) || "全国".equals(trimmed)) return "0";
        if (trimmed.chars().allMatch(Character::isDigit)) return trimmed;
        if (zhilianService == null) return null;
        String code = zhilianService.getCodeByTypeAndName("city", trimmed);
        if ((code == null || code.isBlank()) && trimmed.endsWith("市") && trimmed.length() > 1) {
            code = zhilianService.getCodeByTypeAndName("city", trimmed.substring(0, trimmed.length() - 1));
        }
        return (code != null && !code.isBlank()) ? code.trim() : null;
    }

    private List<String> resolveJob51AreaCodes(String rawCity) {
        if (rawCity == null || rawCity.isBlank()) return null;
        String trimmed = rawCity.trim();
        if ("不限".equals(trimmed) || "全国".equals(trimmed)) return Collections.emptyList();
        if (trimmed.chars().allMatch(Character::isDigit)) return List.of(trimmed);
        if (job51Service == null) return null;
        String stripped = trimmed.endsWith("市") && trimmed.length() > 1
                ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        List<Job51OptionEntity> opts = job51Service.getOptionsByType("jobArea");
        if (opts != null) {
            for (Job51OptionEntity opt : opts) {
                if (opt == null || opt.getCode() == null || opt.getCode().isBlank()) continue;
                String name = opt.getName() != null ? opt.getName().trim() : "";
                if (trimmed.equals(name) || stripped.equals(name.replaceFirst("市$", "")) || trimmed.equals(opt.getCode().trim())) {
                    String code = opt.getCode().trim();
                    if (!"0".equals(code)) return List.of(code);
                }
            }
        }
        String norm = job51Service.normalizeOptionCode("jobArea", trimmed);
        if (norm != null && !norm.isBlank() && !"0".equals(norm) && !norm.equals(trimmed) && !norm.equals(stripped)) {
            return List.of(norm.trim());
        }
        return null;
    }

    private List<String> resolveJob51SalaryCodes(PreferenceProfileDto profile) {
        if (job51Service == null) return Collections.emptyList();
        return PlatformSalaryFilters.matchingBuckets(profile.getExpectedSalaryMinK(), profile.getExpectedSalaryMaxK(),
                        job51Service.getOptionsByType("salary"), Job51OptionEntity::getName)
                .stream().map(Job51OptionEntity::getCode).filter(Objects::nonNull)
                .map(String::trim).filter(code -> !code.isEmpty()).distinct().toList();
    }

    public static List<String> resolveTrackKeywords(JobTrackEntity track, PreferenceProfileDto profile) {
        List<String> kws = cleanKeywords(parseStringList(track != null ? track.getSearchKeywordsJson() : null));
        if (!kws.isEmpty()) return kws;
        if (profile != null && profile.getTargetRoles() != null && !profile.getTargetRoles().isEmpty()) {
            return cleanKeywords(profile.getTargetRoles());
        }
        return Collections.emptyList();
    }

    // ==================== track_ids_json 公共合并与解析工具 ====================

    public static List<Long> parseTrackIds(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        LinkedHashSet<Long> set = new LinkedHashSet<>();
        String trimmed = json.trim();
        try {
            if (trimmed.startsWith("[")) {
                JSONArray arr = new JSONArray(trimmed);
                for (int i = 0; i < arr.length(); i++) {
                    long v = arr.optLong(i, -1L);
                    if (v > 0) set.add(v);
                }
                return new ArrayList<>(set);
            }
        } catch (Exception ignore) {}
        for (String token : trimmed.replace("[", "").replace("]", "").split("[,，\\s]+")) {
            if (token.isBlank()) continue;
            try {
                long v = Long.parseLong(token.trim());
                if (v > 0) set.add(v);
            } catch (NumberFormatException ignore) {}
        }
        return new ArrayList<>(set);
    }

    public static String mergeTrackIdsJson(String existingJson, Long incomingTrackId) {
        if (incomingTrackId == null || incomingTrackId <= 0) {
            return existingJson;
        }
        LinkedHashSet<Long> merged = new LinkedHashSet<>(parseTrackIds(existingJson));
        merged.add(incomingTrackId);
        JSONArray arr = new JSONArray();
        for (Long id : merged) arr.put(id);
        return arr.toString();
    }

    public static String mergeTrackIdsJsonList(String existingJson, String incomingJson) {
        LinkedHashSet<Long> merged = new LinkedHashSet<>(parseTrackIds(existingJson));
        merged.addAll(parseTrackIds(incomingJson));
        if (merged.isEmpty()) return null;
        JSONArray arr = new JSONArray();
        for (Long id : merged) arr.put(id);
        return arr.toString();
    }

    /**
     * 判断一条岗位是否归属于指定求职轨道：
     * 1. 若岗位记录了 track_ids_json，则精确判定是否包含 trackId；
     * 2. 若历史岗位尚未写入 track_ids_json，则归属默认主岗，或按搜索词交集平滑匹配。
     */
    public static boolean jobBelongsToTrack(
            BossJobDataEntity job,
            Long trackId,
            Long defaultTrackId,
            List<String> trackKeywords
    ) {
        if (trackId == null || trackId <= 0) return true;
        if (job == null) return false;
        List<Long> ids = parseTrackIds(job.getTrackIdsJson());
        if (!ids.isEmpty()) {
            return ids.contains(trackId);
        }
        if (Objects.equals(trackId, defaultTrackId)) {
            return true;
        }
        if (trackKeywords != null && !trackKeywords.isEmpty()) {
            List<String> jobKws = BossService.parseSearchKeywords(job.getSearchKeywords());
            for (String jk : jobKws) {
                for (String tk : trackKeywords) {
                    if (jk.equalsIgnoreCase(tk)) return true;
                }
            }
        }
        return false;
    }

    static List<Long> matchingTrackIds(BossJobDataEntity job, long defaultTrackId, Map<Long, List<String>> keywordsByTrack) {
        if (keywordsByTrack.isEmpty()) return List.of(defaultTrackId);
        List<Long> collected = parseTrackIds(job.getTrackIdsJson());
        if (!collected.isEmpty()) return collected.stream().filter(keywordsByTrack::containsKey).toList();
        return keywordsByTrack.keySet().stream()
                .filter(trackId -> jobBelongsToTrack(job, trackId, defaultTrackId, keywordsByTrack.get(trackId)))
                .toList();
    }

    Map<Long, List<String>> trackKeywordsById() {
        Map<Long, List<String>> keywords = new LinkedHashMap<>();
        for (JobTrackEntity track : listTrackEntities()) {
            keywords.put(track.getId(), resolveTrackKeywords(track, preferenceProfileService.getProfileById(track.getProfileId())));
        }
        return keywords;
    }

    // ==================== 内部工具方法 ====================

    private Map<Long, List<TrackSyncedExpectationDto>> loadSyncedExpectationsByTrackId() {
        Map<Long, List<TrackSyncedExpectationDto>> map = new HashMap<>();
        if (expectationBindingMapper == null) return map;
        try {
            List<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity> rows = expectationBindingMapper.selectList(
                    new QueryWrapper<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity>()
                            .isNotNull("track_id")
                            .orderByAsc("removed_on_platform")
                            .orderByAsc("id")
            );
            if (rows == null) return map;
            for (var row : rows) {
                if (row == null || row.getTrackId() == null || Integer.valueOf(1).equals(row.getDismissed())) continue;
                map.computeIfAbsent(row.getTrackId(), k -> new ArrayList<>()).add(toSyncedExpectationDto(row));
            }
        } catch (Exception e) {
            log.debug("读取求职方向关联的平台自选期望失败（忽略）: {}", e.getMessage());
        }
        return map;
    }

    private List<TrackSyncedExpectationDto> loadSyncedExpectationsForTrack(Long trackId) {
        if (trackId == null || expectationBindingMapper == null) return List.of();
        try {
            List<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity> rows = expectationBindingMapper.selectList(
                    new QueryWrapper<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity>()
                            .eq("track_id", trackId)
                            .orderByAsc("removed_on_platform")
                            .orderByAsc("id")
            );
            if (rows == null || rows.isEmpty()) return List.of();
            List<TrackSyncedExpectationDto> out = new ArrayList<>();
            for (var row : rows) {
                if (row == null || Integer.valueOf(1).equals(row.getDismissed())) continue;
                out.add(toSyncedExpectationDto(row));
            }
            return out;
        } catch (Exception e) {
            log.debug("读取单个求职方向关联的平台自选期望失败（忽略）: {}", e.getMessage());
            return List.of();
        }
    }

    private static TrackSyncedExpectationDto toSyncedExpectationDto(
            com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity row
    ) {
        boolean removed = Integer.valueOf(1).equals(row.getRemovedOnPlatform());
        return TrackSyncedExpectationDto.builder()
                .platform(ScoringModels.normalizePlatform(row.getPlatform()))
                .expectId(row.getExpectId())
                .expectLabel(row.getExpectLabel())
                .positionName(row.getPositionName())
                .cityName(row.getCityName())
                .salaryDesc(row.getSalaryDesc())
                .enabled(Integer.valueOf(1).equals(row.getEnabled()) && !removed)
                .removedOnPlatform(removed)
                .build();
    }

    private JobTrackDto toDto(
            JobTrackEntity e,
            UserResumeEntity resume,
            long matchedCount,
            long sCount,
            long aCount,
            List<TrackSyncedExpectationDto> syncedExpectations
    ) {
        PreferenceProfileDto prof = e.getProfileId() != null ? preferenceProfileService.getProfileById(e.getProfileId()) : null;
        boolean hasImg = false;
        if (resume != null && userResumeService != null) {
            hasImg = userResumeService.resolveResumeImagePath(resume).isPresent();
        } else if (resume != null && resume.getImageRelativePath() != null && !resume.getImageRelativePath().isBlank()) {
            hasImg = true;
        }
        List<String> kws = parseStringList(e.getSearchKeywordsJson());
        if (kws.isEmpty() && prof != null && prof.getTargetRoles() != null) {
            kws = new ArrayList<>(prof.getTargetRoles());
        }
        List<String> platforms = resolveStoredPlatforms(e.getPlatformsJson());
        return JobTrackDto.builder()
                .id(e.getId())
                .name(e.getName())
                .colorTag(e.getColorTag() != null ? e.getColorTag() : "celadon")
                .enabled(Integer.valueOf(1).equals(e.getEnabled()))
                .isDefault(Integer.valueOf(1).equals(e.getIsDefault()))
                .baselineOnly(isBaselineOnly(e, platforms, kws))
                .priority(e.getPriority() != null ? e.getPriority() : 100)
                .quotaWeight(e.getQuotaWeight() != null ? e.getQuotaWeight() : 1)
                .resumeId(e.getResumeId())
                .resumeTitle(resume != null ? resume.getTitle() : null)
                .resumeHasImage(hasImg)
                .profileId(e.getProfileId())
                .platforms(platforms)
                .searchKeywords(kws)
                .sayHiOverride(e.getSayHiOverride())
                .autoGreet(Integer.valueOf(1).equals(e.getAutoGreet()))
                .lastRunAt(e.getLastRunAt())
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .matchedJobCount(matchedCount)
                .sGradeCount(sCount)
                .aGradeCount(aCount)
                .expectedSalaryMinK(prof != null ? prof.getExpectedSalaryMinK() : null)
                .expectedSalaryMaxK(prof != null ? prof.getExpectedSalaryMaxK() : null)
                .homeCity(prof != null ? prof.getHomeCity() : null)
                .presetMode(prof != null ? prof.getPresetMode() : "BALANCED")
                .syncedExpectations(syncedExpectations != null ? new ArrayList<>(syncedExpectations) : new ArrayList<>())
                .build();
    }

    private static boolean isBaselineOnly(JobTrackEntity track, List<String> platforms, List<String> keywords) {
        return DEFAULT_TRACK_NAME.equals(track.getName()) && platforms.isEmpty() && keywords.isEmpty();
    }

    public static boolean isBaselineOnly(JobTrackEntity track) {
        return isBaselineOnly(track, resolveStoredPlatforms(track.getPlatformsJson()), parseStringList(track.getSearchKeywordsJson()));
    }

    private boolean isRetirableBlankBaseline(JobTrackEntity track) {
        if (track == null || track.getId() == null || track.getProfileId() == null) return false;
        return isRetirableBlankBaseline(track, preferenceProfileService.getProfileById(track.getProfileId()));
    }

    private boolean isRetirableBlankBaseline(JobTrackEntity track, PreferenceProfileDto profile) {
        if (track.getLastRunAt() != null || track.getResumeId() != null
                || (track.getSayHiOverride() != null && !track.getSayHiOverride().isBlank())
                || Integer.valueOf(1).equals(track.getAutoGreet())
                || !isFactoryBaselineProfile(profile)) {
            return false;
        }
        List<String> platforms = resolveStoredPlatforms(track.getPlatformsJson());
        List<String> keywords = resolveTrackKeywords(track, profile);
        if (!isBaselineOnly(track, platforms, keywords)) return false;
        if (evaluationMapper != null
                && evaluationMapper.selectCount(new QueryWrapper<JobEvaluationEntity>().eq("track_id", track.getId())) > 0) {
            return false;
        }
        if (expectationBindingMapper != null
                && expectationBindingMapper.selectCount(
                        new QueryWrapper<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity>()
                                .eq("track_id", track.getId())) > 0) {
            return false;
        }
        if (analysisTaskMapper != null
                && analysisTaskMapper.selectCount(new QueryWrapper<JobAnalysisTaskEntity>().eq("track_id", track.getId())) > 0) {
            return false;
        }
        return true;
    }

    private static boolean isFactoryBaselineProfile(PreferenceProfileDto profile) {
        if (profile == null || (profile.getScoringRevision() != null && profile.getScoringRevision() > 1L)
                || profile.getActiveResumeId() != null || !profile.getHomeCity().isBlank()
                || !profile.getUserDegree().isBlank() || !profile.getGreetingIntroduce().isBlank()
                || !PreferenceProfileService.isBootstrapResumePlaceholder(profile.getResumeText())) {
            return false;
        }
        var defaults = ScoringModels.defaultPresets().getFirst();
        boolean defaultScoring = defaults.getCode().equals(profile.getPresetMode())
                && defaults.getStars().equals(profile.getDimensionStars())
                && defaults.getWeights().equals(profile.getWeights())
                && (new HardVetoRules().equals(profile.getHardVetoRules())
                || HardVetoRules.builder().vetoOutsource(true).build().equals(profile.getHardVetoRules()));
        boolean defaultSettings = "ANY".equals(profile.getRemotePreference())
                && ("全职".equals(profile.getJobType()) || "不限".equals(profile.getJobType()))
                && Integer.valueOf(7).equals(profile.getUnseenWarnDays())
                && Integer.valueOf(14).equals(profile.getUnseenDemoteDays())
                && profile.isFilterDeadHr() && profile.isSyncWithBossConfig();
        boolean noPersonalFilters = profile.getPreferredDistricts().isEmpty() && profile.getCoreSkills().isEmpty()
                && profile.getBonusSkills().isEmpty() && profile.getExcludeKeywords().isEmpty()
                && profile.getPreferredDegrees().isEmpty() && profile.getPreferredStages().isEmpty();
        // 兼容旧版从出厂 Boss 配置引导生成的偏好档案。
        boolean factoryOptions = (profile.getTargetLevels().isEmpty()
                || profile.getTargetLevels().equals(List.of("SENIOR"))
                || profile.getTargetLevels().equals(List.of("MID", "SENIOR")))
                && isFactoryList(profile.getPreferredIndustries(), List.of("互联网", "互联网/AI", "电子商务", "计算机软件"))
                && isFactoryList(profile.getPreferredExperiences(), List.of("3-5年", "5-10年"))
                && isFactoryList(profile.getPreferredScales(), List.of("20-99人", "100-499人", "500-999人", "1000-9999人", "10000人以上"));
        boolean noSalary = profile.getExpectedSalaryMinK() == null && profile.getExpectedSalaryMaxK() == null
                && profile.getHardFloorSalaryK() == null;
        return defaultScoring && defaultSettings && noPersonalFilters && factoryOptions
                && (noSalary || hasLegacyFactorySalary(profile));
    }

    private static boolean isFactoryList(List<String> values, List<String> legacy) {
        return values.isEmpty() || values.equals(legacy);
    }

    private static boolean hasLegacyFactorySalary(PreferenceProfileDto profile) {
        Integer min = profile.getExpectedSalaryMinK();
        Integer max = profile.getExpectedSalaryMaxK();
        Integer floor = profile.getHardFloorSalaryK();
        return (Integer.valueOf(20).equals(min) && Integer.valueOf(50).equals(max)
                && (floor == null || floor == 17))
                || (Integer.valueOf(15).equals(min) && Integer.valueOf(30).equals(max)
                && (floor == null || floor == 12));
    }

    /**
     * 只要库中已存在至少 1 条真实求职方向，自动将空白「默认求职岗位（baselineOnly）」占位轨退位并物理删除，
     * 把主方向（is_default=1 / is_active=1）切给真实方向，根治隐藏幽灵基线引发的薪资与筛选错位。
     */
    public boolean retireBlankBaselineIfRealTrackExists() {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> retireBlankBaselineLocked(null)
        );
    }

    /**
     * 清理历史旧版冷启动在空白默认基线档案上残留的出厂写死高薪（如 20-50K / 15-30K），不影响已手工编辑过的档案。
     */
    public boolean clearLegacyFactorySalaryOnBlankBaseline() {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    boolean cleared = false;
                    for (JobTrackEntity track : listTrackEntitiesRaw()) {
                        PreferenceProfileDto prof = preferenceProfileService.getProfileById(track.getProfileId());
                        if (isRetirableBlankBaseline(track, prof) && hasLegacyFactorySalary(prof)
                                && preferenceProfileService.clearLegacySalaryWithoutChangingRevision(prof)) {
                            cleared = true;
                            log.info("已清理空白默认基线档案(profileId={})残留的出厂薪资", track.getProfileId());
                        }
                    }
                    return cleared;
                }
        );
    }

    /**
     * 幂等清洗存量偏好档案与求职方向搜索词（两张表各自就地清洗，不互相覆盖独立配置）。
     * 只要偏好档案（user_preference_profile）或方向搜索词（job_track.search_keywords_json）任一发生有效变化，
     * 均将该受影响方向的 trackId -> 最新 PreferenceProfileDto 返回，供调用方触发 AI 过期标与规则重算。
     */
    public Map<Long, PreferenceProfileDto> sanitizeLegacyDirtyTagData() {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackWriteLock,
                () -> {
                    Map<Long, PreferenceProfileDto> changedProfiles = preferenceProfileService.sanitizeLegacyDirtyTagProfiles();
                    Map<Long, PreferenceProfileDto> changedTrackProfiles = new LinkedHashMap<>();
                    LocalDateTime now = LocalDateTime.now();
                    for (JobTrackEntity track : listTrackEntitiesRaw()) {
                        if (track == null || track.getId() == null) continue;
                        List<String> rawKws = parseStringList(track.getSearchKeywordsJson());
                        List<String> cleanKws = cleanKeywords(rawKws);
                        boolean trackKeywordsChanged = !cleanKws.equals(rawKws);
                        if (trackKeywordsChanged) {
                            jobTrackMapper.update(null, new UpdateWrapper<JobTrackEntity>()
                                    .eq("id", track.getId())
                                    .set("search_keywords_json", toJsonArray(cleanKws))
                                    .set("updated_at", now));
                            log.info("已幂等清洗求职方向(trackId={})的历史粘连/重复搜索关键词（{} -> {} 项）",
                                    track.getId(), rawKws.size(), cleanKws.size());
                        }
                        PreferenceProfileDto changedProf = changedProfiles.get(track.getProfileId());
                        if (changedProf != null) {
                            changedTrackProfiles.put(track.getId(), changedProf);
                        } else if (trackKeywordsChanged && track.getProfileId() != null) {
                            PreferenceProfileDto currentProf = preferenceProfileService.getProfileById(track.getProfileId());
                            if (currentProf != null) {
                                changedTrackProfiles.put(track.getId(), currentProf);
                            }
                        }
                    }
                    return changedTrackProfiles;
                }
        );
    }

    private boolean retireBlankBaselineLocked(Long preferredPromotedTrackId) {
        List<JobTrackEntity> all = listTrackEntitiesRaw();
        if (all.size() <= 1) return false;

        List<JobTrackEntity> blankBaselines = new ArrayList<>();
        List<JobTrackEntity> realTracks = new ArrayList<>();
        for (JobTrackEntity track : all) {
            if (isRetirableBlankBaseline(track)) {
                blankBaselines.add(track);
            } else {
                realTracks.add(track);
            }
        }
        if (blankBaselines.isEmpty() || realTracks.isEmpty()) {
            return false;
        }

        boolean defaultRemoved = blankBaselines.stream().anyMatch(t -> Integer.valueOf(1).equals(t.getIsDefault()));
        boolean hasRealDefault = realTracks.stream().anyMatch(t -> Integer.valueOf(1).equals(t.getIsDefault()));

        JobTrackEntity promoted = null;
        if (defaultRemoved || !hasRealDefault) {
            if (preferredPromotedTrackId != null) {
                promoted = realTracks.stream()
                        .filter(t -> preferredPromotedTrackId.equals(t.getId()))
                        .findFirst()
                        .orElse(null);
            }
            if (promoted == null) {
                promoted = realTracks.stream()
                        .filter(t -> Integer.valueOf(1).equals(t.getEnabled()))
                        .findFirst()
                        .orElse(realTracks.get(0));
            }
            jobTrackMapper.update(null, new UpdateWrapper<JobTrackEntity>()
                    .ne("id", promoted.getId())
                    .eq("is_default", 1)
                    .set("is_default", 0));
            promoted.setIsDefault(1);
            promoted.setUpdatedAt(LocalDateTime.now());
            jobTrackMapper.updateById(promoted);
            preferenceProfileService.setActiveProfileId(promoted.getProfileId());
            if (promoted.getResumeId() != null && promoted.getResumeId() > 0) {
                preferenceProfileService.updateProfileActiveResumeId(promoted.getProfileId(), promoted.getResumeId(), true);
            }
        }

        for (JobTrackEntity blank : blankBaselines) {
            jobTrackMapper.deleteById(blank.getId());
            if (blank.getProfileId() != null && (promoted == null || !blank.getProfileId().equals(promoted.getProfileId()))) {
                preferenceProfileService.deleteProfileById(blank.getProfileId());
            }
            log.info("已自动退位并清理空白默认基线轨道 Track #{}「{}」(profileId={})，主方向切换为 Track #{}",
                    blank.getId(), blank.getName(), blank.getProfileId(),
                    promoted != null ? promoted.getId() : pickDefaultEntity(realTracks).getId());
        }
        return true;
    }

    /**
     * 为「全部方向」（trackId == null）聚合已启用真实方向的偏好画像（期望薪资包络、一致城市、目标角色与技能）。
     */
    public PreferenceProfileDto resolveProfileForAllTracks() {
        List<JobTrackEntity> all = listTrackEntities();
        List<JobTrackEntity> realTracks = new ArrayList<>();
        for (JobTrackEntity t : all) {
            if (t == null || t.getProfileId() == null) continue;
            PreferenceProfileDto prof = preferenceProfileService.getProfileById(t.getProfileId());
            List<String> plats = resolveStoredPlatforms(t.getPlatformsJson());
            List<String> kws = resolveTrackKeywords(t, prof);
            if (!isBaselineOnly(t, plats, kws)) {
                realTracks.add(t);
            }
        }
        if (realTracks.isEmpty()) {
            return preferenceProfileService.getOrCreateActiveProfile();
        }
        List<JobTrackEntity> scope = realTracks.stream()
                .filter(t -> Integer.valueOf(1).equals(t.getEnabled()))
                .toList();
        if (scope.isEmpty()) {
            scope = realTracks;
        }
        JobTrackEntity primary = scope.stream()
                .filter(t -> Integer.valueOf(1).equals(t.getIsDefault()))
                .findFirst()
                .orElse(scope.get(0));
        PreferenceProfileDto primaryProf = preferenceProfileService.getProfileById(primary.getProfileId());
        PreferenceProfileDto agg = copyProfile(primaryProf != null ? primaryProf : preferenceProfileService.getOrCreateActiveProfile());
        if (scope.size() == 1) {
            return agg;
        }

        Integer aggMinK = null;
        Integer aggMaxK = null;
        Integer aggFloorK = null;
        LinkedHashSet<String> cities = new LinkedHashSet<>();
        LinkedHashSet<String> districts = new LinkedHashSet<>();
        LinkedHashSet<String> roles = new LinkedHashSet<>();
        LinkedHashSet<String> coreSkills = new LinkedHashSet<>();
        LinkedHashSet<String> bonusSkills = new LinkedHashSet<>();

        for (JobTrackEntity t : scope) {
            PreferenceProfileDto p = preferenceProfileService.getProfileById(t.getProfileId());
            if (p == null) continue;
            if (p.getExpectedSalaryMinK() != null && p.getExpectedSalaryMinK() > 0) {
                aggMinK = aggMinK == null ? p.getExpectedSalaryMinK() : Math.min(aggMinK, p.getExpectedSalaryMinK());
            }
            if (p.getExpectedSalaryMaxK() != null && p.getExpectedSalaryMaxK() > 0) {
                aggMaxK = aggMaxK == null ? p.getExpectedSalaryMaxK() : Math.max(aggMaxK, p.getExpectedSalaryMaxK());
            }
            if (p.getHardFloorSalaryK() != null && p.getHardFloorSalaryK() > 0) {
                aggFloorK = aggFloorK == null ? p.getHardFloorSalaryK() : Math.min(aggFloorK, p.getHardFloorSalaryK());
            }
            if (p.getHomeCity() != null && !p.getHomeCity().isBlank()) {
                cities.add(p.getHomeCity().trim());
            }
            if (p.getPreferredDistricts() != null) {
                districts.addAll(p.getPreferredDistricts());
            }
            List<String> kws = resolveTrackKeywords(t, p);
            if (!kws.isEmpty()) {
                roles.addAll(kws);
            } else if (t.getName() != null && !t.getName().isBlank()) {
                roles.add(t.getName().trim());
            }
            if (p.getCoreSkills() != null) {
                coreSkills.addAll(p.getCoreSkills());
            }
            if (p.getBonusSkills() != null) {
                bonusSkills.addAll(p.getBonusSkills());
            }
        }
        if (aggMinK != null && aggMaxK != null && aggMaxK < aggMinK) {
            aggMaxK = aggMinK;
        }
        agg.setExpectedSalaryMinK(aggMinK);
        agg.setExpectedSalaryMaxK(aggMaxK);
        agg.setHardFloorSalaryK(aggFloorK);
        if (cities.size() == 1) {
            agg.setHomeCity(cities.iterator().next());
        } else if ((agg.getHomeCity() == null || agg.getHomeCity().isBlank()) && !cities.isEmpty()) {
            agg.setHomeCity(cities.iterator().next());
        }
        agg.setPreferredDistricts(new ArrayList<>(districts));
        if (!roles.isEmpty()) {
            agg.setTargetRoles(new ArrayList<>(roles));
        }
        agg.setCoreSkills(new ArrayList<>(coreSkills));
        bonusSkills.removeAll(coreSkills);
        agg.setBonusSkills(new ArrayList<>(bonusSkills));
        return agg;
    }

    private List<BossJobDataEntity> loadPlatformJobsQuietly(String platform) {
        try {
            if (adapterRegistry != null && adapterRegistry.find(platform).isPresent()) {
                return adapterRegistry.listScoringViews(platform);
            }
            if (ScoringModels.PLATFORM_BOSS.equals(platform) && bossService != null) {
                return bossService.listAllBossJobs();
            }
        } catch (Exception ignore) {}
        return Collections.emptyList();
    }

    private Long validateMasterResumeId(Long resumeId) {
        if (resumeId == null || resumeId <= 0) return null;
        if (userResumeMapper == null) return resumeId;
        UserResumeEntity entity = userResumeMapper.selectById(resumeId);
        if (entity == null) {
            throw new IllegalArgumentException("所选简历母版不存在，请刷新后重选");
        }
        return entity.getId();
    }

    private static void applyIndustryPreset(PreferenceProfileDto seed, String presetCode) {
        IndustryTrackPresetDto preset = JobTrackModels.defaultIndustryPresets().stream()
                .filter(p -> p.getCode().equalsIgnoreCase(presetCode))
                .findFirst()
                .orElse(null);
        if (preset == null) return;
        seed.setPresetMode(preset.getScoringPresetMode());
        ScoringModels.defaultPresets().stream()
                .filter(p -> p.getCode().equalsIgnoreCase(preset.getScoringPresetMode()))
                .findFirst()
                .ifPresent(p -> {
                    seed.setDimensionStars(new LinkedHashMap<>(p.getStars()));
                    seed.setWeights(new LinkedHashMap<>(p.getWeights()));
                    seed.setSubjectiveRatio(p.getSubjectiveRatio());
                });
        if (!preset.getCoreSkills().isEmpty()) {
            seed.setCoreSkills(new ArrayList<>(preset.getCoreSkills()));
        }
        if (!preset.getBonusSkills().isEmpty()) {
            seed.setBonusSkills(new ArrayList<>(preset.getBonusSkills()));
        }
        if (!preset.getTargetLevels().isEmpty()) {
            seed.setTargetLevels(new ArrayList<>(preset.getTargetLevels()));
            seed.setTargetLevel(preset.getTargetLevels().get(0));
        }
        if (!preset.getExcludeKeywords().isEmpty()) {
            LinkedHashSet<String> mergedExcludes = new LinkedHashSet<>();
            if (seed.getExcludeKeywords() != null) mergedExcludes.addAll(seed.getExcludeKeywords());
            mergedExcludes.addAll(preset.getExcludeKeywords());
            seed.setExcludeKeywords(new ArrayList<>(mergedExcludes));
        }
        if ("FRESH_GRAD".equalsIgnoreCase(presetCode)) {
            seed.setExpectedSalaryMinK(6);
            seed.setExpectedSalaryMaxK(12);
            seed.setHardFloorSalaryK(5);
        }
    }

    private static PreferenceProfileDto copyProfile(PreferenceProfileDto src) {
        if (src == null) return PreferenceProfileDto.builder().build();
        return PreferenceProfileDto.builder()
                .presetMode(src.getPresetMode())
                .targetRoles(src.getTargetRoles() != null ? new ArrayList<>(src.getTargetRoles()) : new ArrayList<>())
                .targetLevel(src.getTargetLevel())
                .targetLevels(src.getTargetLevels() != null ? new ArrayList<>(src.getTargetLevels()) : new ArrayList<>())
                .coreSkills(src.getCoreSkills() != null ? new ArrayList<>(src.getCoreSkills()) : new ArrayList<>())
                .bonusSkills(src.getBonusSkills() != null ? new ArrayList<>(src.getBonusSkills()) : new ArrayList<>())
                .resumeText(src.getResumeText())
                .expectedSalaryMinK(src.getExpectedSalaryMinK())
                .expectedSalaryMaxK(src.getExpectedSalaryMaxK())
                .hardFloorSalaryK(src.getHardFloorSalaryK())
                .homeCity(src.getHomeCity())
                .preferredDistricts(src.getPreferredDistricts() != null ? new ArrayList<>(src.getPreferredDistricts()) : new ArrayList<>())
                .remotePreference(src.getRemotePreference())
                .subjectiveRatio(src.getSubjectiveRatio())
                .dimensionStars(src.getDimensionStars() != null ? new LinkedHashMap<>(src.getDimensionStars()) : new LinkedHashMap<>())
                .weights(src.getWeights() != null ? new LinkedHashMap<>(src.getWeights()) : new LinkedHashMap<>())
                .hardVetoRules(src.getHardVetoRules() != null ? HardVetoRules.builder()
                        .vetoBlacklist(src.getHardVetoRules().isVetoBlacklist())
                        .vetoOutsource(src.getHardVetoRules().isVetoOutsource())
                        .vetoHeadhunter(src.getHardVetoRules().isVetoHeadhunter())
                        .vetoBelowFloorSalary(src.getHardVetoRules().isVetoBelowFloorSalary())
                        .vetoSingleRest(src.getHardVetoRules().isVetoSingleRest())
                        .vetoDegreeMismatch(src.getHardVetoRules().isVetoDegreeMismatch())
                        .build() : new HardVetoRules())
                .unseenWarnDays(src.getUnseenWarnDays())
                .unseenDemoteDays(src.getUnseenDemoteDays())
                .syncWithBossConfig(false)
                .preferredIndustries(src.getPreferredIndustries() != null ? new ArrayList<>(src.getPreferredIndustries()) : new ArrayList<>())
                .preferredScales(src.getPreferredScales() != null ? new ArrayList<>(src.getPreferredScales()) : new ArrayList<>())
                .preferredStages(src.getPreferredStages() != null ? new ArrayList<>(src.getPreferredStages()) : new ArrayList<>())
                .preferredDegrees(src.getPreferredDegrees() != null ? new ArrayList<>(src.getPreferredDegrees()) : new ArrayList<>())
                .preferredExperiences(src.getPreferredExperiences() != null ? new ArrayList<>(src.getPreferredExperiences()) : new ArrayList<>())
                .jobType(src.getJobType())
                .filterDeadHr(src.isFilterDeadHr())
                .userDegree(src.getUserDegree())
                .excludeKeywords(src.getExcludeKeywords() != null ? new ArrayList<>(src.getExcludeKeywords()) : new ArrayList<>())
                .activeResumeId(src.getActiveResumeId())
                .greetingIntroduce(src.getGreetingIntroduce())
                .build();
    }

    public static List<String> normalizePlatforms(List<String> raw) {
        return normalizePlatforms(raw, false);
    }

    /**
     * 解析数据库持久化的 platforms_json：
     * - 显式存过 JSON（包括 "[]" 空数组）时严格保留空集合，禁止反填全部平台导致无法取消勾选；
     * - 仅历史存量 null/空串记录回退为全平台默认。
     */
    public static List<String> resolveStoredPlatforms(String platformsJson) {
        boolean explicit = platformsJson != null && !platformsJson.isBlank();
        return normalizePlatforms(parseStringList(platformsJson), explicit);
    }

    public static List<String> normalizePlatforms(List<String> raw, boolean allowEmpty) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (raw != null) {
            for (String p : raw) {
                if (p == null || p.isBlank()) continue;
                String norm = ScoringModels.normalizePlatform(p);
                if (JobTrackModels.ALL_PLATFORMS.contains(norm)) {
                    set.add(norm);
                }
            }
        }
        if (set.isEmpty() && !allowEmpty) {
            set.addAll(JobTrackModels.DEFAULT_COMMERCIAL_PLATFORMS);
        }
        return new ArrayList<>(set);
    }

    public static List<String> cleanKeywords(List<String> raw) {
        if (raw == null || raw.isEmpty()) return new ArrayList<>();
        Map<String, String> dedup = new LinkedHashMap<>();
        for (String s : raw) {
            if (s == null || s.isBlank()) continue;
            for (String part : PreferenceProfileService.TAG_SPLIT_PATTERN.split(s)) {
                String clean = CONTROL_CHARS.matcher(part).replaceAll("").trim();
                if (clean.isEmpty()) continue;
                String clipped = trimLen(clean, 40);
                dedup.putIfAbsent(clipped.toLowerCase(Locale.ROOT), clipped);
            }
        }
        return new ArrayList<>(dedup.values());
    }

    public static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(json.trim());
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) out.add(s);
            }
            return out;
        } catch (Exception ignore) {
            for (String s : PreferenceProfileService.TAG_SPLIT_PATTERN.split(json)) {
                String t = s.trim();
                if (!t.isEmpty()) out.add(t);
            }
            return out;
        }
    }

    private static String toJsonArray(List<String> items) {
        JSONArray arr = new JSONArray();
        if (items != null) {
            for (String s : items) {
                if (s != null && !s.isBlank()) arr.put(s.trim());
            }
        }
        return arr.toString();
    }

    private static String sanitizeName(String raw) {
        if (raw == null) return "";
        String clean = CONTROL_CHARS.matcher(raw).replaceAll("").trim();
        return trimLen(clean, 36);
    }

    private static String sanitizeGreeting(String raw) {
        if (raw == null) return null;
        String clean = CONTROL_CHARS.matcher(raw).replaceAll("").trim();
        if (clean.isEmpty()) return null;
        return trimLen(clean, 500);
    }

    private static String normalizeColor(String raw, int index) {
        if (raw != null && JobTrackModels.VALID_COLORS.contains(raw.trim())) {
            return raw.trim();
        }
        return JobTrackModels.VALID_COLORS.get(Math.abs(index) % JobTrackModels.VALID_COLORS.size());
    }

    private static String nextColorAfter(String current) {
        int idx = JobTrackModels.VALID_COLORS.indexOf(current);
        return JobTrackModels.VALID_COLORS.get((idx + 1) % JobTrackModels.VALID_COLORS.size());
    }

    private static String trimLen(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen).trim();
    }

    // ==================== 新手向导：一键简历定向智能填充 & 偏好问卷批量应用 ====================

    private static final Set<String> GENERIC_TRACK_BIGRAMS = Set.of(
            "工程", "经理", "主管", "运营", "专员", "总监", "助理", "实习", "管理", "技术",
            "开发", "岗位", "职位", "初级", "高级", "资深", "经验", "支持");

    private record TrackMatchDraft(
            String relevance,
            List<String> coreSkills,
            List<String> bonusSkills,
            List<String> targetLevels,
            String reason
    ) {}

    /**
     * 基于指定母版简历（经本地脱敏）为所选多个求职方向一键分析并定向回填：
     * - 已配置大模型且 useAi=true：单次批量结构化请求，严格零编造（仅摘取简历中真实出现的技能与经历）；
     * - 0-Key 或 AI 不可用：自动平滑降级为本地规则相关度匹配，确保 100% 离线可用；
     * - 跨方向保护：对与简历明显跨行的方向绝不硬塞无关技能或绑定错简历，诚实标记 SKIPPED_CROSS_DOMAIN。
     */
    public SmartFillTracksFromResumeResponse smartFillTracksFromResume(SmartFillTracksFromResumeRequest req) {
        if (userResumeService == null) {
            throw new IllegalStateException("简历服务未就绪");
        }
        Long targetResumeId = req != null && req.getResumeId() != null && req.getResumeId() > 0
                ? req.getResumeId()
                : userResumeService.resolveGlobalDefaultMasterResumeId(true);
        if (targetResumeId == null) {
            throw new IllegalArgumentException("请先上传本地简历或从平台同步在线简历");
        }
        UserResumeService.ResumeDetailResult resumeDetail = userResumeService.getResumeDetail(targetResumeId);
        if (resumeDetail == null || resumeDetail.resume() == null
                || "TAILORED".equalsIgnoreCase(resumeDetail.resume().getResumeKind())) {
            throw new IllegalArgumentException("未找到指定的母版简历");
        }
        String sanitizedText = resumeDetail.sanitizedText() != null ? resumeDetail.sanitizedText().trim() : "";
        ParsedResumeDraftDto draft = resumeDetail.draft() != null ? resumeDetail.draft() : ParsedResumeDraftDto.builder().build();
        boolean useOriginalEvidence = !resumeDetail.resume().isManuallyEditedText();
        String structuredMd = Objects.toString(draft.getStructuredMarkdown(), "").trim();
        if (structuredMd.isBlank() && useOriginalEvidence) {
            structuredMd = sanitizedText;
        }
        String finalResumeText = ResumeSanitizer.sanitizeForExternalAi(structuredMd);
        String rawSanitizedText = useOriginalEvidence ? ResumeSanitizer.sanitizeForExternalAi(sanitizedText) : "";
        if (finalResumeText.isBlank()
                && (!useOriginalEvidence || draft.getCoreSkills() == null || draft.getCoreSkills().isEmpty())) {
            throw new IllegalArgumentException("所选简历暂无可提取文字，请先更换为可读文本简历或补充简历正文");
        }

        List<JobTrackEntity> allTracks = listTrackEntities();
        List<JobTrackEntity> targetTracks = selectTargetTracks(allTracks, req != null ? req.getTrackIds() : null);
        if (targetTracks.isEmpty()) {
            throw new IllegalArgumentException("请至少选择 1 个求职方向");
        }

        boolean wantAi = req == null || req.isUseAi();
        boolean overwriteExisting = req != null && req.isOverwriteExisting();
        boolean protectOtherResumeBinding = req == null || !overwriteExisting || req.isMergeIntoPrevious();
        Set<Long> confirmedWeakTrackIds = req == null || req.getConfirmedWeakTrackIds() == null
                ? Set.of() : new HashSet<>(req.getConfirmedWeakTrackIds());
        boolean confirmingWeakOnly = !confirmedWeakTrackIds.isEmpty();

        // 调 AI 前先过滤掉无需写入的方向（已绑其他专属简历，或已有完整核心技能与经历），避免陪跑浪费时间与 Token
        List<JobTrackEntity> tracksForAi = new ArrayList<>();
        Set<Long> aiRequestedTrackIds = new LinkedHashSet<>();
        if (wantAi && !confirmingWeakOnly && hasAvailableLlm()) {
            for (JobTrackEntity candidate : targetTracks) {
                if (protectOtherResumeBinding && candidate.getResumeId() != null && !targetResumeId.equals(candidate.getResumeId())) {
                    continue;
                }
                if (!overwriteExisting) {
                    PreferenceProfileDto pref = getProfileForTrack(candidate.getId());
                    boolean hasCore = pref != null && pref.getCoreSkills() != null && !pref.getCoreSkills().isEmpty();
                    boolean hasResume = pref != null && pref.getResumeText() != null && !pref.getResumeText().isBlank();
                    if (hasCore && hasResume) {
                        continue;
                    }
                }
                tracksForAi.add(candidate);
                aiRequestedTrackIds.add(candidate.getId());
            }
        }

        Map<Long, TrackMatchDraft> aiMatches = null;
        String modelUsed = null;
        boolean aiAttempted = !tracksForAi.isEmpty();
        boolean aiBatchFailed = false;
        String aiBatchFailureReason = null;

        if (aiAttempted) {
            try {
                AiSmartFillResult aiRes = runAiTrackMatching(finalResumeText, rawSanitizedText, draft, tracksForAi, useOriginalEvidence);
                if (aiRes != null && !aiRes.matches().isEmpty()) {
                    aiMatches = aiRes.matches();
                    modelUsed = aiRes.modelUsed();
                } else {
                    aiBatchFailed = true;
                    aiBatchFailureReason = "AI 返回结果为空或格式异常，已改用本机规则兜底";
                }
            } catch (Exception e) {
                aiBatchFailed = true;
                aiBatchFailureReason = isTimeoutException(e)
                        ? "AI 响应超时（超过 " + AI_TRACK_MATCH_TIMEOUT_SECONDS + " 秒），已改用本机规则兜底"
                        : "AI 暂不可用或输出异常，已改用本机规则兜底";
                log.warn("AI 简历定向匹配所选方向失败，平滑降级到本地规则匹配: {}", e.getMessage());
            }
        }

        // 先温和补齐缺失的个人学历与常驻城市（绝不覆盖用户已填值）
        String draftDegree = draft.getUserDegree() != null ? draft.getUserDegree().trim() : "";
        String draftCity = draft.getHomeCity() != null ? draft.getHomeCity().trim() : "";
        String summaryText = resumeDetail.summaryText() != null ? resumeDetail.summaryText().trim() : "";

        final var resolvedMatches = aiMatches;
        final String fillModel = modelUsed;
        final boolean batchFailed = aiBatchFailed;
        final String batchFailureReason = aiBatchFailureReason;
        final boolean skippedAiAllExisting = wantAi && !confirmingWeakOnly && hasAvailableLlm() && !aiAttempted;
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeTrackWriteLock, () -> {
            List<SmartFillTrackItemDto> items = new ArrayList<>();
            List<Long> updatedTrackIds = new ArrayList<>();
            List<Long> bindingChangedTrackIds = new ArrayList<>();
            int filledCount = 0;
            int keptExistingCount = 0;
            int skippedCrossDomainCount = 0;
            int needsConfirmationCount = 0;
            int fallbackCount = 0;
            int aiExtractedCount = 0;

            for (JobTrackEntity selectedTrack : targetTracks) {
                JobTrackEntity track = jobTrackMapper.selectById(selectedTrack.getId());
                if (track == null) continue;
                if (protectOtherResumeBinding && track.getResumeId() != null && !targetResumeId.equals(track.getResumeId())) {
                    keptExistingCount++;
                    items.add(SmartFillTrackItemDto.builder()
                            .trackId(track.getId())
                            .trackName(track.getName())
                            .status("KEPT_EXISTING")
                            .matchSource(SmartFillTrackItemDto.SOURCE_KEPT_EXISTING)
                            .boundResume(false)
                            .reason("已保留本方向绑定的专属简历，请到求职意向手动改绑")
                            .build());
                    continue;
                }
                PreferenceProfileDto profile = getProfileForTrack(track.getId());
                if (profile == null) continue;

                boolean alreadyHasCoreSkills = profile.getCoreSkills() != null && !profile.getCoreSkills().isEmpty();
                boolean alreadyHasResume = profile.getResumeText() != null && !profile.getResumeText().isBlank();
                if (!overwriteExisting && alreadyHasCoreSkills && alreadyHasResume) {
                    // 已有完整画像：直接保留用户手调内容，不浪费 AI；若尚未绑专属简历且本机强匹配则顺手绑定母版
                    TrackMatchDraft quickCheck = matchTrackLocally(track, profile, finalResumeText, draft, useOriginalEvidence);
                    boolean boundNow = false;
                    if (track.getResumeId() == null && "HIGH".equals(quickCheck.relevance())) {
                        bindResumeToTrackInternal(track, targetResumeId);
                        boundNow = true;
                        updatedTrackIds.add(track.getId());
                        bindingChangedTrackIds.add(track.getId());
                    }
                    keptExistingCount++;
                    items.add(SmartFillTrackItemDto.builder()
                            .trackId(track.getId())
                            .trackName(track.getName())
                            .status("KEPT_EXISTING")
                            .relevance(quickCheck.relevance())
                            .matchSource(SmartFillTrackItemDto.SOURCE_KEPT_EXISTING)
                            .appliedCoreSkills(profile.getCoreSkills())
                            .boundResume(boundNow || Objects.equals(track.getResumeId(), targetResumeId))
                            .reason(boundNow ? "保留你已精调的技能与经历，并关联了本简历母版" : "已保留你此前完善好的技能与简历背景")
                            .build());
                    continue;
                }

                boolean sentToAi = aiRequestedTrackIds.contains(track.getId());
                boolean aiMatched = sentToAi && resolvedMatches != null && resolvedMatches.containsKey(track.getId());
                String itemFallbackReason = null;
                TrackMatchDraft match;
                if (aiMatched) {
                    match = resolvedMatches.get(track.getId());
                    if (!"LOW".equalsIgnoreCase(match.relevance())
                            && match.coreSkills().isEmpty() && match.bonusSkills().isEmpty()) {
                        match = matchTrackLocally(track, profile, finalResumeText, draft, useOriginalEvidence);
                        aiMatched = false;
                        itemFallbackReason = "AI 未提取到该方向技能，已改用本机规则复核";
                    }
                } else {
                    match = matchTrackLocally(track, profile, finalResumeText, draft, useOriginalEvidence);
                    if (sentToAi) {
                        itemFallbackReason = batchFailed
                                ? batchFailureReason
                                : "AI 返回结果未包含该方向，已改用本机规则兜底";
                    }
                }

                String matchSource = aiMatched
                        ? SmartFillTrackItemDto.SOURCE_AI_EXTRACTED
                        : (sentToAi ? SmartFillTrackItemDto.SOURCE_LOCAL_FALLBACK : SmartFillTrackItemDto.SOURCE_LOCAL_RULE);
                if (aiMatched) {
                    aiExtractedCount++;
                } else if (sentToAi) {
                    fallbackCount++;
                }

                if (!aiMatched && "MEDIUM".equals(match.relevance())
                        && !confirmedWeakTrackIds.contains(track.getId())) {
                    needsConfirmationCount++;
                    items.add(SmartFillTrackItemDto.builder()
                            .trackId(track.getId())
                            .trackName(track.getName())
                            .status("NEEDS_CONFIRMATION")
                            .relevance(match.relevance())
                            .matchSource(matchSource)
                            .fallbackReason(itemFallbackReason)
                            .reason("简历与该方向只有部分关键词相同，请确认后再关联简历和填充技能")
                            .build());
                    continue;
                }

                if ("LOW".equalsIgnoreCase(match.relevance())) {
                    // 诚实保护：跨方向不硬塞无关技能，但若学历仍为空仍补齐通用学历
                    if (!draftDegree.isBlank() && (profile.getUserDegree() == null || profile.getUserDegree().isBlank())) {
                        profile.setUserDegree(draftDegree);
                        preferenceProfileService.saveProfileById(track.getProfileId(), profile, false);
                        updatedTrackIds.add(track.getId());
                    }
                    skippedCrossDomainCount++;
                    items.add(SmartFillTrackItemDto.builder()
                            .trackId(track.getId())
                            .trackName(track.getName())
                            .status("SKIPPED_CROSS_DOMAIN")
                            .relevance("LOW")
                            .matchSource(matchSource)
                            .fallbackReason(itemFallbackReason)
                            .boundResume(false)
                            .reason(match.reason())
                            .build());
                    continue;
                }

                List<String> appliedCore = match.coreSkills();
                List<String> appliedBonus = match.bonusSkills();

                if (overwriteExisting || !alreadyHasCoreSkills) {
                    profile.setCoreSkills(new ArrayList<>(appliedCore));
                }
                if (overwriteExisting || profile.getBonusSkills() == null || profile.getBonusSkills().isEmpty()) {
                    profile.setBonusSkills(new ArrayList<>(appliedBonus));
                }
                if ((overwriteExisting || !alreadyHasResume) && !finalResumeText.isBlank()) {
                    profile.setResumeText(finalResumeText);
                }
                if (!match.targetLevels().isEmpty() && (overwriteExisting || profile.getTargetLevels() == null || profile.getTargetLevels().isEmpty())) {
                    profile.setTargetLevels(new ArrayList<>(match.targetLevels()));
                    profile.setTargetLevel(match.targetLevels().get(0));
                }
                if (!draftDegree.isBlank() && (profile.getUserDegree() == null || profile.getUserDegree().isBlank())) {
                    profile.setUserDegree(draftDegree);
                }
                if (!draftCity.isBlank() && (profile.getHomeCity() == null || profile.getHomeCity().isBlank())) {
                    profile.setHomeCity(draftCity);
                }
                boolean trackMissingSalary = (profile.getExpectedSalaryMinK() == null || profile.getExpectedSalaryMinK() <= 0)
                        && (profile.getExpectedSalaryMaxK() == null || profile.getExpectedSalaryMaxK() <= 0);
                if (trackMissingSalary) {
                    if (draft.getExpectedSalaryMinK() != null && draft.getExpectedSalaryMinK() > 0) {
                        profile.setExpectedSalaryMinK(draft.getExpectedSalaryMinK());
                    }
                    if (draft.getExpectedSalaryMaxK() != null && draft.getExpectedSalaryMaxK() > 0) {
                        profile.setExpectedSalaryMaxK(draft.getExpectedSalaryMaxK());
                    }
                }
                if (!summaryText.isBlank() && (profile.getGreetingIntroduce() == null || profile.getGreetingIntroduce().isBlank())) {
                    profile.setGreetingIntroduce(summaryText);
                }
                profile.setActiveResumeId(targetResumeId);
                preferenceProfileService.saveProfileById(track.getProfileId(), profile, false);
                if (!targetResumeId.equals(track.getResumeId())) {
                    bindResumeToTrackInternal(track, targetResumeId);
                    bindingChangedTrackIds.add(track.getId());
                }

                filledCount++;
                updatedTrackIds.add(track.getId());
                items.add(SmartFillTrackItemDto.builder()
                        .trackId(track.getId())
                        .trackName(track.getName())
                        .status("FILLED")
                        .relevance(match.relevance())
                        .matchSource(matchSource)
                        .fallbackReason(itemFallbackReason)
                        .appliedCoreSkills(profile.getCoreSkills() != null ? profile.getCoreSkills() : List.of())
                        .appliedBonusSkills(profile.getBonusSkills() != null ? profile.getBonusSkills() : List.of())
                        .boundResume(true)
                        .reason(match.reason())
                        .build());
            }

            String fillMode = aiExtractedCount > 0 ? "AI_MATCHED" : "LOCAL_MATCHED";
            StringBuilder summaryMsg = new StringBuilder();
            if (skippedAiAllExisting) {
                summaryMsg.append("所选方向均已有配置，已跳过 AI 重复分析：");
            } else if (batchFailed) {
                summaryMsg.append(batchFailureReason).append("：");
            } else if (aiExtractedCount > 0) {
                summaryMsg.append("AI 智能分析完成：");
            } else {
                summaryMsg.append("本地规则提取完成：");
            }
            summaryMsg.append("已填充 ").append(filledCount).append(" 个方向");
            if (keptExistingCount > 0) summaryMsg.append("，保留 ").append(keptExistingCount).append(" 个已有配置");
            if (skippedCrossDomainCount > 0) summaryMsg.append("，").append(skippedCrossDomainCount).append(" 个跨方向已诚实保留空白");
            if (needsConfirmationCount > 0) summaryMsg.append("，").append(needsConfirmationCount).append(" 个方向待确认");
            if (!batchFailed && fallbackCount > 0) summaryMsg.append("，其中 ").append(fallbackCount).append(" 个由本机规则兜底");
            return SmartFillTracksFromResumeResponse.builder()
                    .resumeId(targetResumeId)
                    .resumeTitle(resumeDetail.resume().getTitle())
                    .mode(fillMode)
                    .modelUsed(aiExtractedCount > 0 ? fillModel : null)
                    .filledCount(filledCount)
                    .keptExistingCount(keptExistingCount)
                    .skippedCrossDomainCount(skippedCrossDomainCount)
                    .fallbackCount(fallbackCount)
                    .aiTimedOutOrFailed(batchFailed)
                    .aiFallbackReason(batchFailureReason)
                    .items(items)
                    .updatedTrackIds(updatedTrackIds)
                    .resumeBindingChangedTrackIds(bindingChangedTrackIds)
                    .message(summaryMsg.toString())
                    .build();
        });
    }

    /**
     * 15 秒偏好问卷批量应用：
     * 一次性把选定的 5 选 1 求职倾向（presetMode + 10 维星级权重）、避坑底线、城市/学历/底薪应用到目标方向与默认主岗基线，
     * 后续新建或平台自动导入的新方向将自动继承这份倾向策略。
     */
    public ApplyOnboardingPreferencesResponse applyOnboardingPreferences(ApplyOnboardingPreferencesRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("偏好问卷参数不能为空");
        }
        String requestedCode = req.getPresetMode() != null && !req.getPresetMode().isBlank()
                ? req.getPresetMode().trim().toUpperCase(Locale.ROOT)
                : "BALANCED";
        ScoringModels.PresetDefinition preset = ScoringModels.defaultPresets().stream()
                .filter(p -> p.getCode().equalsIgnoreCase(requestedCode))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("不支持的求职倾向预设：" + requestedCode));

        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeTrackWriteLock,
                () -> applyOnboardingPreferences(req, preset));
    }

    private ApplyOnboardingPreferencesResponse applyOnboardingPreferences(
            ApplyOnboardingPreferencesRequest req, ScoringModels.PresetDefinition preset) {
        List<JobTrackEntity> allTracks = listTrackEntities();
        List<JobTrackEntity> targetTracks = selectTargetTracks(allTracks, req.getTrackIds());
        if (req.getTrackIds() != null && targetTracks.isEmpty()) {
            throw new IllegalArgumentException("请至少选择 1 个有效的求职方向");
        }
        JobTrackEntity defaultTrack = pickDefaultEntity(allTracks);

        LinkedHashMap<Long, JobTrackEntity> toUpdate = new LinkedHashMap<>();
        if (defaultTrack != null && defaultTrack.getId() != null
                && (targetTracks.isEmpty() || isRetirableBlankBaseline(defaultTrack))) {
            // 仅当尚无真实方向（空白基线占位）时自动纳入默认占位轨；真实方向严格按用户所选范围更新，绝不悄悄改写未勾选方向
            toUpdate.put(defaultTrack.getId(), defaultTrack);
        }
        for (JobTrackEntity t : targetTracks) {
            if (t != null && t.getId() != null) {
                toUpdate.put(t.getId(), t);
            }
        }

        String cleanCity = PreferenceProfileService.normalizeHomeCity(req.getHomeCity());
        List<String> cleanDistricts = PreferenceProfileService.isNationwideCity(cleanCity)
                ? Collections.emptyList()
                : (req.getPreferredDistricts() != null ? cleanKeywords(req.getPreferredDistricts()) : null);
        String cleanDegree = req.getUserDegree() != null ? req.getUserDegree().trim() : "";
        List<String> cleanExcludes = req.getExcludeKeywords() != null ? cleanKeywords(req.getExcludeKeywords()) : null;

        List<Long> updatedIds = new ArrayList<>();
        List<Long> weightsOnlyTrackIds = new ArrayList<>();
        boolean defaultCityChanged = false;
        for (JobTrackEntity track : toUpdate.values()) {
            PreferenceProfileDto prof = getProfileForTrack(track.getId());
            if (prof == null) continue;
            prof.setPresetMode(preset.getCode());
            prof.setSubjectiveRatio(preset.getSubjectiveRatio());
            prof.setDimensionStars(new LinkedHashMap<>(preset.getStars()));
            prof.setWeights(new LinkedHashMap<>(preset.getWeights()));

            if (!cleanDegree.isBlank()) {
                prof.setUserDegree(cleanDegree);
            }
            String priorCity = prof.getHomeCity() != null ? prof.getHomeCity().trim() : "";
            if (!cleanCity.isBlank() && (req.isOverwriteTrackCity() || priorCity.isBlank())
                    && !cleanCity.equals(priorCity)) {
                prof.setHomeCity(cleanCity);
                prof.setPreferredDistricts(new ArrayList<>());
                if (Integer.valueOf(1).equals(track.getIsDefault())) {
                    defaultCityChanged = true;
                }
            }
            if (cleanDistricts != null && !cleanCity.isBlank() && cleanCity.equals(prof.getHomeCity())) {
                prof.setPreferredDistricts(new ArrayList<>(cleanDistricts));
            }
            if (req.getHardVetoRules() != null) {
                HardVetoRules r = req.getHardVetoRules();
                prof.setHardVetoRules(HardVetoRules.builder()
                        .vetoBlacklist(r.isVetoBlacklist())
                        .vetoOutsource(r.isVetoOutsource())
                        .vetoHeadhunter(r.isVetoHeadhunter())
                        .vetoBelowFloorSalary(r.isVetoBelowFloorSalary())
                        .vetoSingleRest(r.isVetoSingleRest())
                        .vetoDegreeMismatch(r.isVetoDegreeMismatch())
                        .build());
            }
            if (req.getVetoPatch() != null) {
                OnboardingVetoPatch patch = req.getVetoPatch();
                HardVetoRules rules = prof.getHardVetoRules() != null ? prof.getHardVetoRules() : new HardVetoRules();
                if (patch.vetoOutsource() != null) rules.setVetoOutsource(patch.vetoOutsource());
                if (patch.vetoHeadhunter() != null) rules.setVetoHeadhunter(patch.vetoHeadhunter());
                if (patch.vetoBelowFloorSalary() != null) rules.setVetoBelowFloorSalary(patch.vetoBelowFloorSalary());
                if (patch.vetoSingleRest() != null) rules.setVetoSingleRest(patch.vetoSingleRest());
                prof.setHardVetoRules(rules);
            }
            if (req.getFilterDeadHr() != null) {
                prof.setFilterDeadHr(req.getFilterDeadHr());
            }
            if (cleanExcludes != null) {
                LinkedHashSet<String> merged = new LinkedHashSet<>();
                if (prof.getExcludeKeywords() != null) merged.addAll(prof.getExcludeKeywords());
                merged.addAll(cleanExcludes);
                prof.setExcludeKeywords(new ArrayList<>(merged));
            }
            Integer reqMinK = (req.getExpectedSalaryMinK() != null && req.getExpectedSalaryMinK() > 0)
                    ? req.getExpectedSalaryMinK() : null;
            Integer reqMaxK = (req.getExpectedSalaryMaxK() != null && req.getExpectedSalaryMaxK() > 0)
                    ? req.getExpectedSalaryMaxK() : null;
            if (reqMinK != null && reqMaxK != null && reqMaxK < reqMinK) {
                Integer tmp = reqMinK;
                reqMinK = reqMaxK;
                reqMaxK = tmp;
            }
            if (req.isOverwriteTrackSalary() || reqMinK != null || reqMaxK != null) {
                boolean hasSalary = (prof.getExpectedSalaryMinK() != null && prof.getExpectedSalaryMinK() > 0)
                        || (prof.getExpectedSalaryMaxK() != null && prof.getExpectedSalaryMaxK() > 0);
                if (req.isOverwriteTrackSalary() || !hasSalary) {
                    if (reqMinK != null) {
                        prof.setExpectedSalaryMinK(reqMinK);
                    } else if (req.isOverwriteTrackSalary()) {
                        prof.setExpectedSalaryMinK(0);
                    }
                    if (reqMaxK != null) {
                        prof.setExpectedSalaryMaxK(reqMaxK);
                    } else if (req.isOverwriteTrackSalary()) {
                        prof.setExpectedSalaryMaxK(0);
                    }
                    if (prof.getExpectedSalaryMinK() != null && prof.getExpectedSalaryMinK() > 0
                            && prof.getExpectedSalaryMaxK() != null && prof.getExpectedSalaryMaxK() > 0
                            && prof.getExpectedSalaryMaxK() < prof.getExpectedSalaryMinK()) {
                        prof.setExpectedSalaryMaxK(prof.getExpectedSalaryMinK());
                    }
                }
            }
            if (req.getHardFloorSalaryK() != null && req.getHardFloorSalaryK() > 0) {
                prof.setHardFloorSalaryK(req.getHardFloorSalaryK());
            }
            if ("FRESH_GRAD".equalsIgnoreCase(preset.getCode())
                    && (prof.getTargetLevels() == null || prof.getTargetLevels().isEmpty() || List.of("MID").equals(prof.getTargetLevels()))) {
                prof.setTargetLevels(new ArrayList<>(List.of("JUNIOR")));
                prof.setTargetLevel("JUNIOR");
            }

            boolean syncDefaultSalary = req.isOverwriteTrackSalary() && Integer.valueOf(1).equals(track.getIsDefault());
            var outcome = preferenceProfileService.saveProfileById(track.getProfileId(), prof, syncDefaultSalary);
            if (outcome.weightsOnlyChanged()) weightsOnlyTrackIds.add(track.getId());
            updatedIds.add(track.getId());
        }

        int questionnaireTrackCount = updatedIds.size();
        // 默认城市被首次补齐或显式改写后，为未勾选且尚未设置地点偏好的空白方向同步补齐城市（绝不覆盖已有城市）。
        if (defaultCityChanged) {
            for (JobTrackEntity other : allTracks) {
                if (other == null || other.getId() == null || other.getProfileId() == null
                        || toUpdate.containsKey(other.getId())) {
                    continue;
                }
                PreferenceProfileDto otherProf = preferenceProfileService.getProfileById(other.getProfileId());
                if (otherProf == null) continue;
                if ((otherProf.getHomeCity() == null || otherProf.getHomeCity().isBlank())
                        && (otherProf.getPreferredDistricts() == null || otherProf.getPreferredDistricts().isEmpty())) {
                    otherProf.setHomeCity(cleanCity);
                    otherProf.setPreferredDistricts(cleanDistricts != null ? new ArrayList<>(cleanDistricts) : new ArrayList<>());
                    preferenceProfileService.saveProfileById(other.getProfileId(), otherProf, false);
                    updatedIds.add(other.getId());
                }
            }
        }

        String message = String.format("已应用「%s」求职倾向与避坑设置至 %d 个方向（后续新方向将自动继承）",
                preset.getName(), questionnaireTrackCount);
        int filledCityCount = updatedIds.size() - questionnaireTrackCount;
        if (filledCityCount > 0) {
            message += String.format("，另为 %d 个未设置地点偏好的方向补齐城市", filledCityCount);
        }
        return ApplyOnboardingPreferencesResponse.builder()
                .presetMode(preset.getCode())
                .presetName(preset.getName())
                .updatedTrackCount(updatedIds.size())
                .updatedTrackIds(updatedIds)
                .weightsOnlyTrackIds(weightsOnlyTrackIds)
                .message(message)
                .build();
    }

    private void bindResumeToTrackInternal(JobTrackEntity track, Long resumeId) {
        if (track == null || track.getId() == null || resumeId == null) return;
        jobTrackMapper.update(null, new UpdateWrapper<JobTrackEntity>()
                .eq("id", track.getId())
                .set("resume_id", resumeId)
                .set("updated_at", LocalDateTime.now()));
        track.setResumeId(resumeId);
        preferenceProfileService.updateProfileActiveResumeId(track.getProfileId(), resumeId,
                Integer.valueOf(1).equals(track.getIsDefault()));
    }

    private List<JobTrackEntity> selectTargetTracks(List<JobTrackEntity> allTracks, List<Long> requestedIds) {
        if (allTracks == null || allTracks.isEmpty()) return List.of();
        if (requestedIds == null) {
            return allTracks.stream().filter(t -> Integer.valueOf(1).equals(t.getEnabled())).toList();
        }
        Set<Long> idSet = new LinkedHashSet<>(requestedIds);
        return allTracks.stream().filter(t -> idSet.contains(t.getId())).toList();
    }

    private boolean hasAvailableLlm() {
        if (llmCallerOverrideForTesting != null) return true;
        return aiService != null && userResumeService != null && userResumeService.isAiConfigured();
    }

    private record AiSmartFillResult(String modelUsed, Map<Long, TrackMatchDraft> matches) {}

    private AiSmartFillResult runAiTrackMatching(
            String sanitizedResume,
            String rawSanitizedResume,
            ParsedResumeDraftDto draft,
            List<JobTrackEntity> tracks,
            boolean useOriginalEvidence
    ) {
        JSONArray trackArr = new JSONArray();
        for (JobTrackEntity t : tracks) {
            JSONObject obj = new JSONObject();
            obj.put("trackId", t.getId());
            obj.put("name", t.getName());
            obj.put("keywords", new JSONArray(parseStringList(t.getSearchKeywordsJson())));
            trackArr.put(obj);
        }

        String sysPrompt = """
                你是择栖（ZeQi）求职助手的零编造简历分析器。
                你的任务是根据求职者【已脱敏的真实简历】和给定的【多个目标求职方向】，逐个方向判断该简历是否与该方向相关，并只提取简历中真实体现的技能与职级。
                严格规则：
                1. 严禁编造简历中未出现的技能、工具、学历或经历！
                2. 若某方向与简历跨度很大（例如简历是电商运营，而目标是运维工程师），必须将 relevance 设为 "LOW"，coreSkills 和 bonusSkills 置为空数组，并在 reason 中诚实说明“跨方向，建议补充专属简历或手动点选技能”。
                3. 若高度或中度相关（relevance 为 "HIGH" 或 "MEDIUM"），只挑选与该方向直接相关的真实核心技能（最多 10 项）与加分技能（最多 6 项）。
                4. targetLevels 只能从 ["JUNIOR","MID","SENIOR","STAFF_EXPERT","MANAGER"] 中选择。
                5. 严格输出纯 JSON 对象，不要包含 Markdown 代码块或额外解释，格式：
                {"tracks":[{"trackId":1,"relevance":"HIGH|MEDIUM|LOW","coreSkills":["..."],"bonusSkills":["..."],"targetLevels":["MID"],"reason":"不超过40字的中文说明"}]}
                """;
        String userPrompt = "### 目标求职方向列表\n" + trackArr + "\n\n### 求职者脱敏简历正文\n"
                + trimLen(sanitizedResume, 8000);

        AiService.AiChatResult res = llmCallerOverrideForTesting != null
                ? llmCallerOverrideForTesting.call(sysPrompt, userPrompt, true, AI_TRACK_MATCH_TIMEOUT_SECONDS)
                : aiService.sendChatCompletion(sysPrompt, userPrompt, true, AI_TRACK_MATCH_TIMEOUT_SECONDS);
        if (res == null || res.content() == null || res.content().isBlank()) return null;

        String raw = res.content().trim();
        if (raw.startsWith("```")) {
            int firstNl = raw.indexOf('\n');
            int lastFence = raw.lastIndexOf("```");
            if (firstNl > 0 && lastFence > firstNl) {
                raw = raw.substring(firstNl + 1, lastFence).trim();
            }
        }
        int jsonStart = raw.indexOf('{');
        int jsonEnd = raw.lastIndexOf('}');
        if (jsonStart < 0 || jsonEnd <= jsonStart) return null;
        JSONObject root = new JSONObject(raw.substring(jsonStart, jsonEnd + 1));
        JSONArray outArr = root.optJSONArray("tracks");
        if (outArr == null) return null;

        Map<Long, TrackMatchDraft> map = new LinkedHashMap<>();
        for (int i = 0; i < outArr.length(); i++) {
            JSONObject item = outArr.optJSONObject(i);
            if (item == null) continue;
            long tid = item.optLong("trackId", -1L);
            if (tid <= 0) continue;
            String rel = item.optString("relevance", "MEDIUM").trim().toUpperCase(Locale.ROOT);
            if (!Set.of("HIGH", "MEDIUM", "LOW").contains(rel)) rel = "MEDIUM";
            List<String> rawCore = cleanKeywords(jsonArrayToList(item.optJSONArray("coreSkills")));
            List<String> rawBonus = cleanKeywords(jsonArrayToList(item.optJSONArray("bonusSkills")));
            List<String> core = groundedSkills(item.optJSONArray("coreSkills"), sanitizedResume, rawSanitizedResume,
                    useOriginalEvidence ? draft.getCoreSkills() : null);
            if (core.size() > 12) core = core.subList(0, 12);
            List<String> bonus = groundedSkills(item.optJSONArray("bonusSkills"), sanitizedResume, rawSanitizedResume,
                    useOriginalEvidence ? draft.getBonusSkills() : null);
            if (bonus.size() > 8) bonus = bonus.subList(0, 8);
            List<String> levels = jsonArrayToList(item.optJSONArray("targetLevels")).stream()
                    .map(s -> s.trim().toUpperCase(Locale.ROOT))
                    .filter(ResumeParserService.ALLOWED_TARGET_LEVELS::contains)
                    .filter(level -> draft.getSuggestedTargetLevels() != null && draft.getSuggestedTargetLevels().contains(level))
                    .distinct()
                    .toList();
            String reason = trimLen(item.optString("reason", ""), 80);
            if (!"LOW".equals(rel) && (!rawCore.isEmpty() || !rawBonus.isEmpty())
                    && core.isEmpty() && bonus.isEmpty()) {
                rel = "LOW";
                levels = List.of();
                reason = "模型提取的技能在当前简历中缺少证据，为防误填已保留空白";
            }
            if ("LOW".equals(rel)) {
                core = List.of();
                bonus = List.of();
                levels = List.of();
                if (reason.isBlank()) reason = "该方向与当前简历跨度较大，已诚实保留空白";
            } else if (reason.isBlank()) {
                reason = "已按当前简历真实经历定向提取 " + core.size() + " 项核心技能";
            }
            map.put(tid, new TrackMatchDraft(rel, core, bonus, levels, reason));
        }
        return new AiSmartFillResult(res.modelUsed(), map);
    }

    private TrackMatchDraft matchTrackLocally(
            JobTrackEntity track,
            PreferenceProfileDto profile,
            String sanitizedText,
            ParsedResumeDraftDto draft,
            boolean useOriginalEvidence
    ) {
        String currentText = sanitizedText.toLowerCase(Locale.ROOT);
        String resumeLower = useOriginalEvidence ? (sanitizedText + " "
                + String.join(" ", draft.getSuggestedTargetRoles() != null ? draft.getSuggestedTargetRoles() : List.of()) + " "
                + String.join(" ", draft.getCoreSkills() != null ? draft.getCoreSkills() : List.of()))
                .toLowerCase(Locale.ROOT) : currentText;

        List<String> trackTerms = new ArrayList<>();
        if (track.getName() != null && !track.getName().isBlank()) trackTerms.add(track.getName().trim());
        trackTerms.addAll(resolveTrackKeywords(track, profile));

        boolean exactMatch = false;
        boolean weakMatch = false;
        for (String term : trackTerms) {
            String t = term.toLowerCase(Locale.ROOT).trim();
            if (t.length() < 2 || GENERIC_TRACK_BIGRAMS.contains(t)) continue;
            if (resumeLower.contains(t)) {
                exactMatch = true;
                break;
            }
            for (int i = 0; i < t.length() - 1 && !weakMatch; i++) {
                String gram = t.substring(i, i + 2);
                weakMatch = !GENERIC_TRACK_BIGRAMS.contains(gram)
                        && gram.chars().allMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)
                        && resumeLower.contains(gram);
            }
        }

        if (!exactMatch && !weakMatch) {
            return new TrackMatchDraft(
                    "LOW",
                    List.of(),
                    List.of(),
                    List.of(),
                    "该方向与当前简历内容跨度较大，为防误填已保留空白，可补充专属简历或手动点选技能"
            );
        }

        List<String> core = draft.getCoreSkills() != null ? cleanKeywords(draft.getCoreSkills()) : List.of();
        List<String> bonus = draft.getBonusSkills() != null ? cleanKeywords(draft.getBonusSkills()) : List.of();
        if (!useOriginalEvidence) {
            core = core.stream().filter(skill -> CrossIndustrySkillCatalog.matchesProfileSkill(currentText, skill)).toList();
            bonus = bonus.stream().filter(skill -> CrossIndustrySkillCatalog.matchesProfileSkill(currentText, skill)).toList();
        }
        List<String> levels = draft.getSuggestedTargetLevels() != null
                ? draft.getSuggestedTargetLevels().stream().filter(ResumeParserService.ALLOWED_TARGET_LEVELS::contains).distinct().toList()
                : List.of();
        String rel = exactMatch ? "HIGH" : "MEDIUM";
        String reason = core.isEmpty()
                ? "已关联当前简历并填充脱敏经历背景（本地规则未检出细分技能词，可按需补充）"
                : "已从当前简历提取 " + core.size() + " 项真实核心技能并填充经历背景";
        return new TrackMatchDraft(rel, core, bonus, levels, reason);
    }

    private static List<String> groundedSkills(
            JSONArray skills,
            String resume,
            String rawSanitizedResume,
            List<String> extracted
    ) {
        String lower = resume != null ? resume.toLowerCase(Locale.ROOT) : "";
        String lowerRaw = rawSanitizedResume != null ? rawSanitizedResume.toLowerCase(Locale.ROOT) : "";
        return cleanKeywords(jsonArrayToList(skills)).stream()
                .filter(skill -> CrossIndustrySkillCatalog.matchesProfileSkill(lower, skill)
                        || (!lowerRaw.isEmpty() && CrossIndustrySkillCatalog.matchesProfileSkill(lowerRaw, skill))
                        || (extracted != null && extracted.stream().anyMatch(skill::equalsIgnoreCase)))
                .toList();
    }

    private static boolean isTimeoutException(Throwable t) {
        Throwable cursor = t;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof java.net.http.HttpTimeoutException
                    || cursor instanceof java.net.SocketTimeoutException
                    || cursor instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            String msg = cursor.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("timed out") || lower.contains("timeout") || msg.contains("超时")) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static List<String> jsonArrayToList(JSONArray arr) {
        if (arr == null) return List.of();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (!s.isBlank()) out.add(s);
        }
        return out;
    }
}
