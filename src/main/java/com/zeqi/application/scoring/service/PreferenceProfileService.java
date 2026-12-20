package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.AiEntity;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.UserPreferenceProfileEntity;
import com.zeqi.application.scoring.entity.UserResumeEntity;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用户求职偏好档案服务：
 * - 管理 9 维偏好问卷配置（支持多选职级、0-10 打星制权重）
 * - 支持与现有 Boss 平台筛选配置（关键词/城市/薪资/经验/行业/学历/规模/融资）自动联动与一键同步
 * - 与现有 ai.introduce 双向同步，避免重复维护简历背景
 * - 计算非权重输入哈希 profile_input_hash，区分「仅调星级权重（0 AI 消耗）」与「偏好输入变更重评」
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PreferenceProfileService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern DISTRICT_EXTRACT_PATTERN = Pattern.compile("([\\p{IsHan}]{2,6}(?:区|新区|高新区|开发区|商务区|科技园|软件园|CBD))");
    public static final Pattern TAG_SPLIT_PATTERN = Pattern.compile("[,，、;；\\r\\n]+");
    private static final Pattern TAG_CONTROL_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]");

    // 技能提取已统一收口至 CrossIndustrySkillCatalog（含用户自定义与停用词条）

    private static final Map<String, List<String>> BUILTIN_CITY_DISTRICTS = Map.ofEntries(
            Map.entry("南宁", List.of("青秀区", "良庆区", "五象新区", "西乡塘区", "兴宁区", "江南区", "邕宁区", "高新区", "东盟商务区", "琅东", "航洋城", "万象城")),
            Map.entry("上海", List.of("浦东新区", "张江", "陆家嘴", "徐汇区", "漕河泾", "静安区", "黄浦区", "长宁区", "闵行区", "杨浦区", "普陀区", "虹口区", "虹桥")),
            Map.entry("北京", List.of("海淀区", "中关村", "西二旗", "上地", "朝阳区", "望京", "国贸", "东城区", "西城区", "丰台区", "大兴区", "亦庄", "昌平区")),
            Map.entry("深圳", List.of("南山区", "科技园", "粤海", "后海", "福田区", "车公庙", "宝安区", "龙华区", "龙岗区", "坂田", "罗湖区", "光明区")),
            Map.entry("广州", List.of("天河区", "珠江新城", "科韵路", "海珠区", "琶洲", "越秀区", "黄埔区", "科学城", "番禺区", "白云区", "南沙区")),
            Map.entry("杭州", List.of("余杭区", "未来科技城", "滨江区", "西湖区", "拱墅区", "上城区", "钱塘区", "萧山区", "临平区")),
            Map.entry("成都", List.of("高新区", "天府软件园", "天府新区", "武侯区", "锦江区", "青羊区", "成华区", "金牛区", "双流区")),
            Map.entry("武汉", List.of("东湖高新区", "光谷", "洪山区", "武昌区", "江汉区", "江岸区", "汉阳区", "江夏区", "经开区")),
            Map.entry("南京", List.of("雨花台区", "软件谷", "建邺区", "河西", "鼓楼区", "玄武区", "江宁区", "浦口区", "江北新区", "栖霞区")),
            Map.entry("苏州", List.of("工业园区", "高新区", "姑苏区", "吴中区", "相城区", "吴江区", "昆山")),
            Map.entry("西安", List.of("高新区", "软件新城", "雁塔区", "曲江新区", "未央区", "碑林区", "莲湖区", "长安区", "西咸新区")),
            Map.entry("重庆", List.of("渝北区", "两江新区", "照母山", "江北区", "渝中区", "南岸区", "九龙坡区", "沙坪坝区", "高新区")),
            Map.entry("长沙", List.of("岳麓区", "梅溪湖", "高新区", "麓谷", "芙蓉区", "开福区", "雨花区", "天心区", "星沙")),
            Map.entry("合肥", List.of("高新区", "政务区", "滨湖新区", "蜀山区", "包河区", "庐阳区", "瑶海区", "经开区")),
            Map.entry("郑州", List.of("郑东新区", "高新区", "金水区", "中原区", "二七区", "管城区", "经开区")),
            Map.entry("厦门", List.of("思明区", "软件园二期", "湖里区", "集美区", "软件园三期", "海沧区", "同安区")),
            Map.entry("青岛", List.of("市南区", "市北区", "崂山区", "黄岛区", "西海岸新区", "城阳区", "李沧区")),
            Map.entry("天津", List.of("滨海新区", "南开区", "和平区", "河西区", "西青区", "河东区", "华苑")),
            Map.entry("福州", List.of("鼓楼区", "台江区", "仓山区", "晋安区", "高新区", "闽侯", "软件园")),
            Map.entry("济南", List.of("高新区", "历下区", "历城区", "市中区", "槐荫区", "天桥区", "汉峪金谷")),
            Map.entry("昆明", List.of("五华区", "盘龙区", "官渡区", "西山区", "呈贡区", "高新区")),
            Map.entry("贵阳", List.of("观山湖区", "南明区", "云岩区", "高新区", "花溪区", "贵安新区"))
    );

    private final UserPreferenceProfileMapper profileMapper;
    private final AiService aiService;
    private final BossService bossService;

    @Autowired(required = false)
    private ZhilianService zhilianService;

    @Autowired(required = false)
    private LiepinService liepinService;

    @Autowired(required = false)
    private Job51Service job51Service;

    @Autowired(required = false)
    private com.zeqi.application.gxrc.service.GxrcService gxrcService;

    @Autowired(required = false)
    private UserResumeMapper userResumeMapper;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public void setMultiPlatformServicesForTesting(
            ZhilianService zhilianService,
            LiepinService liepinService,
            Job51Service job51Service
    ) {
        this.zhilianService = zhilianService;
        this.liepinService = liepinService;
        this.job51Service = job51Service;
    }

    public record SaveProfileOutcome(
            PreferenceProfileDto profile,
            boolean weightsOnlyChanged,
            boolean inputChanged,
            List<String> bossSyncedFields,
            List<String> bossPreservedOverrides
    ) {
        public SaveProfileOutcome(PreferenceProfileDto profile, boolean weightsOnlyChanged, boolean inputChanged) {
            this(profile, weightsOnlyChanged, inputChanged, Collections.emptyList(), Collections.emptyList());
        }
    }

    public record BossCascadeResult(
            List<String> syncedFields,
            List<String> preservedOverrides
    ) {}

    public record SalaryBand(Integer minK, Integer maxK) {}

    public static boolean isNationwideCity(String city) {
        if (city == null) return false;
        String trimmed = city.trim();
        return "全国".equals(trimmed) || "不限".equals(trimmed);
    }

    public static String normalizeHomeCity(String city) {
        if (city == null) return "";
        String trimmed = city.trim();
        return "不限".equals(trimmed) ? "全国" : trimmed;
    }

    /**
     * 获取当前活跃偏好档案；首次使用时从现有 Boss 配置与 ai.introduce 自动引导生成。
     * <p>
     * 读路径先走无锁快查；仅在空库首次缺失时进入 {@link ScoringWriteLock#executeInWriteTransaction}
     * 先抢占 SQLite 写锁再二次确认建档，避免首屏并发请求（如总览与侧边栏气泡）在 DEFERRED 事务中
     * 读后升级写锁触发 SQLITE_BUSY（HTTP 500）或写入重复默认档案。
     */
    public PreferenceProfileDto getOrCreateActiveProfile() {
        UserPreferenceProfileEntity entity = findActiveEntity();
        if (entity != null) {
            return toDto(entity);
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    UserPreferenceProfileEntity existing = findActiveEntity();
                    if (existing != null) {
                        return toDto(existing);
                    }
                    return toDto(createBootstrapProfile());
                }
        );
    }

    /** 由出厂基线迁移在同一个写事务内调用，保留档案的编辑标记。 */
    boolean clearLegacySalaryWithoutChangingRevision(PreferenceProfileDto profile) {
        profile.setExpectedSalaryMinK(null);
        profile.setExpectedSalaryMaxK(null);
        profile.setHardFloorSalaryK(null);
        return profileMapper.update(null, new UpdateWrapper<UserPreferenceProfileEntity>()
                .eq("id", profile.getId())
                .set("expected_salary_min_k", null)
                .set("expected_salary_max_k", null)
                .set("hard_floor_salary_k", null)
                .set("profile_input_hash", computeInputHash(profile))) > 0;
    }

    /**
     * 幂等清洗存量偏好档案中的顿号/分号粘连串及大小写重复标签（仅改实际有脏数据的行，绝不触碰固定选项字典）。
     * 返回发生变更的 profileId -> 最新 PreferenceProfileDto，供上层仅对受影响方向触发 AI 过期标记与规则重算。
     */
    public Map<Long, PreferenceProfileDto> sanitizeLegacyDirtyTagProfiles() {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    List<UserPreferenceProfileEntity> all = profileMapper.selectList(null);
                    if (all == null || all.isEmpty()) return Collections.emptyMap();
                    Map<Long, PreferenceProfileDto> changed = new LinkedHashMap<>();
                    LocalDateTime now = LocalDateTime.now();
                    for (UserPreferenceProfileEntity entity : all) {
                        if (entity == null || entity.getId() == null) continue;
                        PreferenceProfileDto dto = toDto(entity);
                        List<String> rawRoles = dto.getTargetRoles() != null ? dto.getTargetRoles() : Collections.emptyList();
                        List<String> rawCore = dto.getCoreSkills() != null ? dto.getCoreSkills() : Collections.emptyList();
                        List<String> rawBonus = dto.getBonusSkills() != null ? dto.getBonusSkills() : Collections.emptyList();
                        List<String> rawExcludes = dto.getExcludeKeywords() != null ? dto.getExcludeKeywords() : Collections.emptyList();
                        List<String> rawDistricts = dto.getPreferredDistricts() != null ? dto.getPreferredDistricts() : Collections.emptyList();

                        List<String> cleanRoles = splitAndCleanTagList(rawRoles);
                        List<String> cleanCore = splitAndCleanTagList(rawCore);
                        List<String> cleanBonus = splitAndCleanTagList(rawBonus);
                        List<String> cleanExcludes = splitAndCleanTagList(rawExcludes);
                        List<String> cleanDistricts = splitAndCleanTagList(rawDistricts);

                        if (cleanRoles.equals(rawRoles)
                                && cleanCore.equals(rawCore)
                                && cleanBonus.equals(rawBonus)
                                && cleanExcludes.equals(rawExcludes)
                                && cleanDistricts.equals(rawDistricts)) {
                            continue;
                        }

                        dto.setTargetRoles(cleanRoles);
                        dto.setCoreSkills(cleanCore);
                        dto.setBonusSkills(cleanBonus);
                        dto.setExcludeKeywords(cleanExcludes);
                        dto.setPreferredDistricts(cleanDistricts);

                        String newHash = computeInputHash(dto);
                        dto.setProfileInputHash(newHash);
                        applyDtoToEntity(dto, entity);
                        long nextRev = entity.getScoringRevision() != null ? entity.getScoringRevision() + 1 : 1L;
                        entity.setScoringRevision(nextRev);
                        entity.setUpdatedAt(now);
                        profileMapper.updateById(entity);

                        dto.setScoringRevision(nextRev);
                        dto.setUpdatedAt(now);
                        changed.put(entity.getId(), dto);
                        log.info("已幂等清洗偏好档案(profileId={})中的历史粘连/重复标签，scoringRevision={}", entity.getId(), nextRev);
                    }
                    return changed;
                }
        );
    }

    /**
     * 按 profileId 获取指定求职岗位的偏好档案（不存在时返回 null）。
     */
    public PreferenceProfileDto getProfileById(Long profileId) {
        if (profileId == null || profileId <= 0) return null;
        UserPreferenceProfileEntity entity = profileMapper.selectById(profileId);
        return entity != null ? toDto(entity) : null;
    }

    /**
     * 为新建「求职岗位（Job Track）」创建独立偏好档案行（不覆写全局默认档案，也不污染 ai.introduce）。
     */
    public PreferenceProfileDto createProfile(PreferenceProfileDto seed, boolean markActive) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    PreferenceProfileDto normalized = sanitizeRequest(seed, null);
                    String newInputHash = computeInputHash(normalized);
                    normalized.setProfileInputHash(newInputHash);

                    LocalDateTime now = LocalDateTime.now();
                    UserPreferenceProfileEntity entity = new UserPreferenceProfileEntity();
                    applyDtoToEntity(normalized, entity);
                    entity.setScoringRevision(1L);
                    entity.setIsActive(markActive ? 1 : 0);
                    entity.setCreatedAt(now);
                    entity.setUpdatedAt(now);
                    profileMapper.insert(entity);

                    normalized.setId(entity.getId());
                    normalized.setScoringRevision(1L);
                    normalized.setUpdatedAt(now);
                    return normalized;
                }
        );
    }

    /**
     * 切换默认求职岗位时同步切换 user_preference_profile.is_active（保持与旧单轨接口 100% 一致）。
     */
    public void setActiveProfileId(Long profileId) {
        if (profileId == null || profileId <= 0) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    profileMapper.update(null, new UpdateWrapper<UserPreferenceProfileEntity>()
                            .ne("id", profileId)
                            .eq("is_active", 1)
                            .set("is_active", 0));
                    profileMapper.update(null, new UpdateWrapper<UserPreferenceProfileEntity>()
                            .eq("id", profileId)
                            .set("is_active", 1));
                    return null;
                }
        );
    }

    /**
     * 删除指定轨道的偏好档案行。
     */
    public void deleteProfileById(Long profileId) {
        if (profileId == null || profileId <= 0) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    profileMapper.deleteById(profileId);
                    return null;
                }
        );
    }

    /**
     * 按 profileId 保存指定求职岗位的偏好档案。
     * 仅默认轨道才联动同步 ai.introduce / 全局活跃简历与 Boss 默认配置，彻底防止多轨互相污染。
     */
    public SaveProfileOutcome saveProfileById(Long profileId, PreferenceProfileDto request, boolean isDefaultTrack) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    if (profileId == null || profileId <= 0) {
                        return saveProfileInternal(request, isDefaultTrack);
                    }
                    UserPreferenceProfileEntity existing = profileMapper.selectById(profileId);
                    if (existing == null) {
                        throw new NoSuchElementException("未找到对应的求职偏好档案 (profileId=" + profileId + ")");
                    }
                    String oldInputHash = existing.getProfileInputHash();
                    PreferenceProfileDto previous = toDto(existing);
                    PreferenceProfileDto normalized = sanitizeRequest(request, previous);
                    String newInputHash = computeInputHash(normalized);
                    normalized.setProfileInputHash(newInputHash);

                    LocalDateTime now = LocalDateTime.now();
                    applyDtoToEntity(normalized, existing);
                    existing.setScoringRevision(existing.getScoringRevision() != null ? existing.getScoringRevision() + 1 : 1L);
                    if (isDefaultTrack) {
                        existing.setIsActive(1);
                    }
                    existing.setUpdatedAt(now);
                    profileMapper.updateById(existing);

                    normalized.setId(existing.getId());
                    normalized.setScoringRevision(existing.getScoringRevision());
                    normalized.setUpdatedAt(now);

                    BossCascadeResult cascade = new BossCascadeResult(Collections.emptyList(), Collections.emptyList());
                    if (isDefaultTrack) {
                        syncResumeToAiIntroduce(normalized.getGreetingIntroduce(), normalized.getResumeText());
                        syncActiveResumeSelection(normalized.getActiveResumeId());
                        cascade = cascadeNonOverriddenFiltersToBoss(previous, normalized);
                    }

                    boolean inputChanged = oldInputHash == null || !Objects.equals(oldInputHash, newInputHash);
                    boolean weightsOnlyChanged = !inputChanged
                            && PreScreenScoringService.freshnessWeighted(previous) == PreScreenScoringService.freshnessWeighted(normalized);
                    return new SaveProfileOutcome(
                            normalized,
                            weightsOnlyChanged,
                            inputChanged,
                            cascade.syncedFields(),
                            cascade.preservedOverrides()
                    );
                }
        );
    }

    /**
     * 将个人共享基线（真实学历、常驻城市、通勤偏好区域、全局排雷红线、屏蔽词、沉降天数）
     * 同步到其他求职岗位档案，并返回被更新后的目标档案列表（供调用方按轨道重算）。
     */
    public List<PreferenceProfileDto> syncPersonalBaselineToProfiles(PreferenceProfileDto source, List<Long> targetProfileIds) {
        if (source == null || targetProfileIds == null || targetProfileIds.isEmpty()) {
            return Collections.emptyList();
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    List<PreferenceProfileDto> updatedList = new ArrayList<>();
                    LocalDateTime now = LocalDateTime.now();
                    for (Long targetId : new LinkedHashSet<>(targetProfileIds)) {
                        if (targetId == null || targetId <= 0 || Objects.equals(targetId, source.getId())) continue;
                        UserPreferenceProfileEntity entity = profileMapper.selectById(targetId);
                        if (entity == null) continue;
                        PreferenceProfileDto dto = toDto(entity);
                        dto.setUserDegree(source.getUserDegree());
                        dto.setHomeCity(source.getHomeCity());
                        dto.setPreferredDistricts(source.getPreferredDistricts() != null
                                ? new ArrayList<>(source.getPreferredDistricts()) : new ArrayList<>());
                        dto.setHardVetoRules(source.getHardVetoRules() != null
                                ? HardVetoRules.builder()
                                        .vetoBlacklist(source.getHardVetoRules().isVetoBlacklist())
                                        .vetoOutsource(source.getHardVetoRules().isVetoOutsource())
                                        .vetoHeadhunter(source.getHardVetoRules().isVetoHeadhunter())
                                        .vetoBelowFloorSalary(source.getHardVetoRules().isVetoBelowFloorSalary())
                                        .vetoSingleRest(source.getHardVetoRules().isVetoSingleRest())
                                        .vetoDegreeMismatch(source.getHardVetoRules().isVetoDegreeMismatch())
                                        .build()
                                : new HardVetoRules());
                        dto.setExcludeKeywords(source.getExcludeKeywords() != null
                                ? new ArrayList<>(source.getExcludeKeywords()) : new ArrayList<>());
                        dto.setUnseenWarnDays(source.getUnseenWarnDays());
                        dto.setUnseenDemoteDays(source.getUnseenDemoteDays());

                        String newHash = computeInputHash(dto);
                        boolean changed = !Objects.equals(newHash, entity.getProfileInputHash());
                        dto.setProfileInputHash(newHash);
                        applyDtoToEntity(dto, entity);
                        if (changed) {
                            entity.setScoringRevision(entity.getScoringRevision() != null ? entity.getScoringRevision() + 1 : 1L);
                        }
                        entity.setUpdatedAt(now);
                        profileMapper.updateById(entity);
                        dto.setScoringRevision(entity.getScoringRevision());
                        dto.setUpdatedAt(now);
                        updatedList.add(dto);
                    }
                    return updatedList;
                }
        );
    }

    /**
     * 统一更新全部求职岗位共享的个人基线（学历、默认常驻城市/商圈、远程偏好、通用一票否决红线、沉降天数），
     * 绝不覆盖各求职岗位各自独立的搜索词、技能栈、期望薪资与 10 维打星权重。
     */
    public List<PreferenceProfileDto> updatePersonalBaselineAcrossProfiles(
            com.zeqi.application.scoring.dto.JobTrackModels.UpdatePersonalBaselineRequest req,
            List<Long> allProfileIds
    ) {
        if (req == null || allProfileIds == null || allProfileIds.isEmpty()) {
            return Collections.emptyList();
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    List<PreferenceProfileDto> updatedList = new ArrayList<>();
                    LocalDateTime now = LocalDateTime.now();
                    for (Long targetId : new LinkedHashSet<>(allProfileIds)) {
                        if (targetId == null || targetId <= 0) continue;
                        UserPreferenceProfileEntity entity = profileMapper.selectById(targetId);
                        if (entity == null) continue;
                        PreferenceProfileDto dto = toDto(entity);
                        if (req.getUserDegree() != null) {
                            dto.setUserDegree(req.getUserDegree().trim());
                        }
                        if (req.isApplyCityToAllTracks()) {
                            String normalizedCity = normalizeHomeCity(req.getHomeCity());
                            if (!normalizedCity.isEmpty()) {
                                dto.setHomeCity(normalizedCity);
                            }
                            if (isNationwideCity(dto.getHomeCity())) {
                                dto.setPreferredDistricts(new ArrayList<>());
                            } else if (req.getPreferredDistricts() != null) {
                                dto.setPreferredDistricts(splitAndCleanTagList(req.getPreferredDistricts()));
                            }
                        }
                        if (req.getRemotePreference() != null && !req.getRemotePreference().isBlank()) {
                            dto.setRemotePreference(req.getRemotePreference().trim());
                        }
                        if (req.getHardVetoRules() != null) {
                            HardVetoRules curVeto = dto.getHardVetoRules() != null ? dto.getHardVetoRules() : new HardVetoRules();
                            HardVetoRules inc = req.getHardVetoRules();
                            dto.setHardVetoRules(HardVetoRules.builder()
                                    .vetoBlacklist(inc.isVetoBlacklist())
                                    .vetoOutsource(inc.isVetoOutsource())
                                    .vetoHeadhunter(inc.isVetoHeadhunter())
                                    .vetoBelowFloorSalary(curVeto.isVetoBelowFloorSalary())
                                    .vetoSingleRest(inc.isVetoSingleRest())
                                    .vetoDegreeMismatch(inc.isVetoDegreeMismatch())
                                    .build());
                        }
                        if (req.getUnseenWarnDays() != null && req.getUnseenWarnDays() >= 1) {
                            dto.setUnseenWarnDays(Math.min(90, req.getUnseenWarnDays()));
                        }
                        if (req.getUnseenDemoteDays() != null && req.getUnseenDemoteDays() >= 1) {
                            int minDemote = dto.getUnseenWarnDays() != null ? dto.getUnseenWarnDays() : 1;
                            dto.setUnseenDemoteDays(Math.max(minDemote, Math.min(180, req.getUnseenDemoteDays())));
                        }

                        String newHash = computeInputHash(dto);
                        boolean changed = !Objects.equals(newHash, entity.getProfileInputHash());
                        dto.setProfileInputHash(newHash);
                        applyDtoToEntity(dto, entity);
                        if (changed) {
                            entity.setScoringRevision(entity.getScoringRevision() != null ? entity.getScoringRevision() + 1 : 1L);
                        }
                        entity.setUpdatedAt(now);
                        profileMapper.updateById(entity);
                        dto.setScoringRevision(entity.getScoringRevision());
                        dto.setUpdatedAt(now);
                        updatedList.add(dto);
                    }
                    return updatedList;
                }
        );
    }

    /**
     * 轻量更新指定偏好档案的关联简历 ID（不修改 profile_input_hash，也不覆盖其他偏好字段）。
     */
    public void updateProfileActiveResumeId(Long profileId, Long resumeId, boolean syncGlobalActiveFlag) {
        if (profileId == null || profileId <= 0) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    profileMapper.update(null, new UpdateWrapper<UserPreferenceProfileEntity>()
                            .eq("id", profileId)
                            .set("active_resume_id", resumeId));
                    if (syncGlobalActiveFlag && resumeId != null && resumeId > 0) {
                        syncActiveResumeSelection(resumeId);
                    }
                    return null;
                }
        );
    }

    /**
     * 切换或清空轨道绑定母版简历时，同步刷新关联档案的 active_resume_id、resume_text 与 greeting_introduce，
     * 防止旧母版的派生正文与个人简介残留在新简历来源或「跟随全局默认简历」状态下。
     */
    public void syncProfileResumeBinding(
            Long profileId,
            Long resumeId,
            boolean syncGlobalActiveFlag,
            String nextResumeText,
            String nextGreetingIntroduce
    ) {
        if (profileId == null || profileId <= 0) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    UserPreferenceProfileEntity entity = profileMapper.selectById(profileId);
                    if (entity == null) return null;
                    PreferenceProfileDto dto = toDto(entity);
                    dto.setActiveResumeId(resumeId);
                    dto.setResumeText(nextResumeText != null ? nextResumeText : "");
                    dto.setGreetingIntroduce(nextGreetingIntroduce != null ? nextGreetingIntroduce : "");
                    String newHash = computeInputHash(dto);
                    boolean hashChanged = !Objects.equals(newHash, entity.getProfileInputHash());
                    dto.setProfileInputHash(newHash);
                    applyDtoToEntity(dto, entity);
                    entity.setActiveResumeId(resumeId);
                    if (hashChanged) {
                        entity.setScoringRevision(entity.getScoringRevision() != null ? entity.getScoringRevision() + 1 : 1L);
                    }
                    entity.setUpdatedAt(LocalDateTime.now());
                    UpdateWrapper<UserPreferenceProfileEntity> write = new UpdateWrapper<UserPreferenceProfileEntity>().eq("id", profileId);
                    if (resumeId == null) {
                        write.set("active_resume_id", null);
                    }
                    profileMapper.update(entity, write);
                    if (syncGlobalActiveFlag && resumeId != null && resumeId > 0) {
                        syncActiveResumeSelection(resumeId);
                    }
                    return null;
                }
        );
    }

    /**
     * 轻量同步轨道的搜索词到其偏好档案的 target_roles_json。
     */
    public PreferenceProfileDto updateProfileTargetRoles(Long profileId, List<String> roles) {
        if (profileId == null || profileId <= 0) return null;
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    UserPreferenceProfileEntity entity = profileMapper.selectById(profileId);
                    if (entity == null) return null;
                    PreferenceProfileDto dto = toDto(entity);
                    List<String> cleaned = splitAndCleanTagList(roles);
                    dto.setTargetRoles(cleaned);
                    String newHash = computeInputHash(dto);
                    boolean changed = !Objects.equals(newHash, entity.getProfileInputHash());
                    dto.setProfileInputHash(newHash);
                    applyDtoToEntity(dto, entity);
                    if (changed) {
                        entity.setScoringRevision(entity.getScoringRevision() != null ? entity.getScoringRevision() + 1 : 1L);
                    }
                    entity.setUpdatedAt(LocalDateTime.now());
                    profileMapper.updateById(entity);
                    dto.setScoringRevision(entity.getScoringRevision());
                    dto.setUpdatedAt(entity.getUpdatedAt());
                    return dto;
                }
        );
    }

    /**
     * 保存或更新偏好档案，返回变更类型（仅改星级权重 vs 输入条件变更），
     * 并自动将“原本与旧全局一致（未单独覆写）”的 Boss 抓取筛选条件联动更新为新全局值，同时完整保留 Boss 独立覆写项。
     */
    public SaveProfileOutcome saveProfile(PreferenceProfileDto request) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> saveProfileInternal(request, true)
        );
    }

    private SaveProfileOutcome saveProfileInternal(PreferenceProfileDto request, boolean cascadeToBoss) {
        UserPreferenceProfileEntity existing = findActiveEntity();
        String oldInputHash = existing != null ? existing.getProfileInputHash() : null;

        PreferenceProfileDto previous = existing != null ? toDto(existing) : null;
        PreferenceProfileDto normalized = sanitizeRequest(request, previous);
        String newInputHash = computeInputHash(normalized);
        normalized.setProfileInputHash(newInputHash);

        LocalDateTime now = LocalDateTime.now();
        UserPreferenceProfileEntity entity = existing != null ? existing : new UserPreferenceProfileEntity();
        applyDtoToEntity(normalized, entity);
        entity.setScoringRevision(existing != null && existing.getScoringRevision() != null
                ? existing.getScoringRevision() + 1 : 1L);
        entity.setIsActive(1);
        entity.setUpdatedAt(now);

        if (existing == null) {
            entity.setCreatedAt(now);
            profileMapper.insert(entity);
        } else {
            profileMapper.updateById(entity);
        }
        normalized.setId(entity.getId());
        normalized.setScoringRevision(entity.getScoringRevision());
        normalized.setUpdatedAt(now);

        // 双粒度同步至 ai.introduce：优先同步精炼打招呼简介，留空时回退完整履历
        syncResumeToAiIntroduce(normalized.getGreetingIntroduce(), normalized.getResumeText());

        // 若关联了本地简历档案，同步标记该版本为当前激活简历（不参与 profile_input_hash）
        syncActiveResumeSelection(normalized.getActiveResumeId());

        // 三方智能继承：全局「求职偏好」变更时，自动联动未单独覆写的 Boss 抓取筛选字段，绝不覆盖用户手动覆写项
        BossCascadeResult cascade = (cascadeToBoss && previous != null)
                ? cascadeNonOverriddenFiltersToBoss(previous, normalized)
                : new BossCascadeResult(Collections.emptyList(), Collections.emptyList());

        boolean inputChanged = oldInputHash == null || !Objects.equals(oldInputHash, newInputHash);
        boolean weightsOnlyChanged = previous != null && !inputChanged
                && PreScreenScoringService.freshnessWeighted(previous) == PreScreenScoringService.freshnessWeighted(normalized);
        return new SaveProfileOutcome(
                normalized,
                weightsOnlyChanged,
                inputChanged,
                cascade.syncedFields(),
                cascade.preservedOverrides()
        );
    }

    private void lockProfileWrites() {
        // Acquire SQLite's write transaction before reading the profile revision.
        profileMapper.update(null, new UpdateWrapper<UserPreferenceProfileEntity>()
                .setSql("scoring_revision = scoring_revision").apply("1 = 0"));
    }

    /**
     * 从当前 Boss 平台筛选配置同步到求职偏好（保留用户已调好的星级权重、核心技能、意向商圈与简历文本）。
     *
     * @param force true=用户手动点击「一键同步」；false=Boss 保存配置自动联动（仅当开启 syncWithBossConfig 时生效）
     */
    public SaveProfileOutcome syncFromBossConfig(boolean force) {
        if (bossService == null) return null;
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    BossConfigEntity bossCfg = bossService.getFirstConfig();
                    if (bossCfg == null) return null;

                    PreferenceProfileDto current = getOrCreateActiveProfile();
                    if (!force && !current.isSyncWithBossConfig()) {
                        return null;
                    }

                    List<String> bossKeywords = splitAndCleanTagList(parseFlexibleList(bossCfg.getKeywords()));
                    if (!bossKeywords.isEmpty()) {
                        current.setTargetRoles(bossKeywords);
                    }

                    String bossCity = bossService.normalizeCityToName(bossCfg.getCityCode());
                    if (bossCity != null && !bossCity.isBlank() && !"不限".equals(bossCity)) {
                        if (!Objects.equals(bossCity, current.getHomeCity())) {
                            current.setHomeCity(bossCity);
                            if (isNationwideCity(bossCity)) {
                                current.setPreferredDistricts(new ArrayList<>());
                            }
                        }
                    }

                    SalaryBand band = resolveBossSalaryBand(bossCfg, getOptionNames("salary"));
                    if (band != null) {
                        current.setExpectedSalaryMinK(band.minK() != null ? band.minK() : 0);
                        current.setExpectedSalaryMaxK(band.maxK() != null ? band.maxK() : 0);
                    }

                    List<String> mappedLevels = inferTargetLevels(bossCfg.getExperience());
                    if (!mappedLevels.isEmpty()) {
                        current.setTargetLevels(mappedLevels);
                        current.setTargetLevel(mappedLevels.get(0));
                    }

                    current.setPreferredExperiences(filterUnlimited(parseFlexibleList(bossCfg.getExperience())));
                    current.setJobType(nonBlankOr(bossCfg.getJobType(), current.getJobType(), "全职"));
                    if (bossCfg.getFilterDeadHr() != null) {
                        current.setFilterDeadHr(bossCfg.getFilterDeadHr() == 1);
                    }
                    current.setPreferredIndustries(filterUnlimited(parseFlexibleList(bossCfg.getIndustry())));
                    current.setPreferredScales(filterUnlimited(parseFlexibleList(bossCfg.getScale())));
                    current.setPreferredStages(filterUnlimited(parseFlexibleList(bossCfg.getStage())));
                    current.setPreferredDegrees(filterUnlimited(parseFlexibleList(bossCfg.getDegree())));

                    return saveProfileInternal(current, false);
                }
        );
    }

    /**
     * 返回当前 Boss 平台配置的摘要，供偏好页直观展示已关联的网站固定筛选条件。
     */
    public Map<String, Object> getBossConfigReferenceSummary() {
        Map<String, Object> ref = new LinkedHashMap<>();
        if (bossService == null) return ref;
        try {
            BossConfigEntity cfg = bossService.getFirstConfig();
            if (cfg == null) return ref;
            String city = bossService.normalizeCityToName(cfg.getCityCode());
            SalaryBand band = resolveBossSalaryBand(cfg, getOptionNames("salary"));
            ref.put("keywords", parseFlexibleList(cfg.getKeywords()));
            ref.put("city", city);
            ref.put("salaryLabels", filterUnlimited(parseFlexibleList(cfg.getSalary())));
            ref.put("salaryMinK", band != null ? band.minK() : null);
            ref.put("salaryMaxK", band != null ? band.maxK() : null);
            ref.put("experienceLabels", filterUnlimited(parseFlexibleList(cfg.getExperience())));
            ref.put("mappedTargetLevels", inferTargetLevels(cfg.getExperience()));
            ref.put("industries", filterUnlimited(parseFlexibleList(cfg.getIndustry())));
            ref.put("degrees", filterUnlimited(parseFlexibleList(cfg.getDegree())));
            ref.put("scales", filterUnlimited(parseFlexibleList(cfg.getScale())));
            ref.put("stages", filterUnlimited(parseFlexibleList(cfg.getStage())));
        } catch (Exception e) {
            log.debug("读取 Boss 配置参考摘要失败: {}", e.getMessage());
        }
        return ref;
    }

    /**
     * 将当前全局求职偏好作为默认选项下发映射到 Boss 平台配置（boss_config）。
     * 各平台保存后仍可独立覆写差异化条件，互不冲突。
     */
    public Map<String, Object> applyProfileToBossConfig() {
        if (bossService == null) {
            throw new IllegalStateException("BossService 未就绪");
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                this::applyProfileToBossConfigInternal
        );
    }

    private Map<String, Object> applyProfileToBossConfigInternal() {
        PreferenceProfileDto profile = getOrCreateActiveProfile();
        BossConfigEntity patch = new BossConfigEntity();

        Map<String, Object> summary = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();

        // 1. 关键词（目标岗位方向）
        List<String> roles = splitAndCleanTagList(profile.getTargetRoles());
        if (!roles.isEmpty()) {
            patch.setKeywords(toJson(roles));
        }

        // 2. 目标城市（严格按真实字典项校验，避免未命中返回 "0" 被当成有效城市覆盖为「不限」）
        if (profile.getHomeCity() != null && !profile.getHomeCity().isBlank()) {
            String rawCity = profile.getHomeCity().trim();
            String normalizedCity = bossService.normalizeCityToName(rawCity);
            BossOptionEntity matchedCity = bossService.findOptionByTypeAndName("city", normalizedCity);
            if (matchedCity == null) {
                matchedCity = bossService.getOptionByTypeAndCode("city", rawCity);
            }
            boolean validBossCity = matchedCity != null
                    && matchedCity.getCode() != null
                    && !"0".equals(matchedCity.getCode().trim())
                    && matchedCity.getName() != null
                    && !"不限".equals(matchedCity.getName().trim());
            if (validBossCity) {
                patch.setCityCode(matchedCity.getName().trim());
            } else if (isNationwideCity(rawCity)) {
                patch.setCityCode("全国");
            } else {
                warnings.add("城市「" + rawCity + "」未在 Boss 城市字典中匹配到，已保留原 Boss 城市设置");
            }
        }

        // 3. 薪资区间 -> 精确映射 Boss 薪资字典多选档位
        List<String> bossSalaryOptions = getOptionNames("salary");
        List<String> mappedSalaries = mapSalaryRangeToBossLabels(
                profile.getExpectedSalaryMinK(),
                profile.getExpectedSalaryMaxK(),
                bossSalaryOptions
        );
        patchBossSalary(patch, profile, mappedSalaries);

        // 4. 工作经验：忠实遵守界面承诺「留空 = 不限」，不再用期望职级悄悄推导硬筛选
        List<String> explicitExps = filterUnlimited(profile.getPreferredExperiences());
        patch.setExperience(bossService.toBracketListString(explicitExps.isEmpty() ? List.of("不限") : explicitExps));

        // 5. 职位类型 & HR 活跃过滤
        String jobType = nonBlankOr(profile.getJobType(), "全职", "全职");
        patch.setJobType(jobType);
        patch.setFilterDeadHr(profile.isFilterDeadHr() ? 1 : 0);

        // 6. 行业 / 学历 / 公司规模 / 融资阶段（空表示不限）
        List<String> industries = filterUnlimited(profile.getPreferredIndustries());
        patch.setIndustry(bossService.toBracketListString(industries.isEmpty() ? List.of("不限") : industries));

        List<String> degrees = filterUnlimited(profile.getPreferredDegrees());
        patch.setDegree(bossService.toBracketListString(degrees.isEmpty() ? List.of("不限") : degrees));

        List<String> scales = filterUnlimited(profile.getPreferredScales());
        patch.setScale(bossService.toBracketListString(scales.isEmpty() ? List.of("不限") : scales));

        List<String> stages = filterUnlimited(profile.getPreferredStages());
        patch.setStage(bossService.toBracketListString(stages.isEmpty() ? List.of("不限") : stages));

        BossConfigEntity saved = bossService.saveOrUpdateFirstSelective(patch);

        summary.put("keywords", roles);
        summary.put("city", saved.getCityCode());
        summary.put("jobType", jobType);
        summary.put("filterDeadHr", profile.isFilterDeadHr());
        summary.put("salary", mappedSalaries);
        summary.put("experience", explicitExps.isEmpty() ? List.of("不限") : explicitExps);
        summary.put("industry", industries.isEmpty() ? List.of("不限") : industries);
        summary.put("degree", degrees.isEmpty() ? List.of("不限") : degrees);
        summary.put("scale", scales.isEmpty() ? List.of("不限") : scales);
        summary.put("stage", stages.isEmpty() ? List.of("不限") : stages);
        if (!warnings.isEmpty()) {
            summary.put("warnings", warnings);
        }
        return summary;
    }

    /**
     * Phase 5-C：将当前全局求职偏好一键同步到全部 4 个平台（Boss / 智联 / 猎聘 / 51job）。
     * <p>
     * 严守安全红线：
     * 1. 仅同步搜索关键词、目标城市与期望月薪区间（Boss 同时同步通用字典筛选）；
     * 2. 绝不覆盖任何平台的 autoDeliver / autoGreet / monitorEnabled 安全开关；
     * 3. 某平台城市字典未匹配到时保留其原城市并在 warnings 中明确提示。
     */
    public Map<String, Object> applyProfileToAllPlatforms() {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                this::applyProfileToAllPlatformsInternal
        );
    }

    private Map<String, Object> applyProfileToAllPlatformsInternal() {
        PreferenceProfileDto profile = getOrCreateActiveProfile();
        List<String> roles = cleanStringList(profile.getTargetRoles());
        String rawCity = profile.getHomeCity() != null ? profile.getHomeCity().trim() : "";
        String trimmedCity = rawCity.endsWith("市") && rawCity.length() > 1
                ? rawCity.substring(0, rawCity.length() - 1) : rawCity;
        Integer minK = profile.getExpectedSalaryMinK();
        Integer maxK = profile.getExpectedSalaryMaxK();

        Map<String, Object> platforms = new LinkedHashMap<>();
        List<String> allWarnings = new ArrayList<>();
        List<String> syncedPlatforms = new ArrayList<>();

        // 1. Boss直聘
        if (bossService != null) {
            Map<String, Object> bossSummary = applyProfileToBossConfig();
            bossSummary.put("synced", true);
            bossSummary.put("platformLabel", "Boss直聘");
            platforms.put(ScoringModels.PLATFORM_BOSS, bossSummary);
            syncedPlatforms.add("Boss直聘");
            Object bw = bossSummary.get("warnings");
            if (bw instanceof List<?> wl) {
                for (Object w : wl) {
                    if (w != null && !String.valueOf(w).isBlank()) {
                        allWarnings.add("Boss直聘：" + w);
                    }
                }
            }
        }

        // 2. 智联招聘
        if (zhilianService != null) {
            Map<String, Object> zlSummary = new LinkedHashMap<>();
            List<String> zlWarnings = new ArrayList<>();
            ZhilianConfigEntity patch = new ZhilianConfigEntity();
            if (!roles.isEmpty()) {
                patch.setKeywords(toJson(roles));
            }
            String matchedCityCode = "";
            if (!rawCity.isEmpty()) {
                if (isNationwideCity(rawCity)) {
                    matchedCityCode = "0";
                    patch.setCityCode("0");
                } else {
                    String code = zhilianService.getCodeByTypeAndName("city", rawCity);
                    if ((code == null || code.isBlank()) && !trimmedCity.equals(rawCity)) {
                        code = zhilianService.getCodeByTypeAndName("city", trimmedCity);
                    }
                    if (code != null && !code.isBlank()) {
                        matchedCityCode = code.trim();
                        patch.setCityCode(matchedCityCode);
                    } else {
                        String warn = "城市「" + rawCity + "」未在智联城市字典中匹配到，已保留原智联城市设置";
                        zlWarnings.add(warn);
                        allWarnings.add("智联招聘：" + warn);
                    }
                }
            }
            String salaryText = PlatformSalaryFilters.zhilianRange(minK, maxK);
            patch.setSalary(salaryText);
            zhilianService.saveOrUpdateFirstSelective(patch);
            zlSummary.put("synced", true);
            zlSummary.put("platformLabel", "智联招聘");
            zlSummary.put("keywords", roles);
            zlSummary.put("cityCode", matchedCityCode);
            zlSummary.put("salary", salaryText);
            if (!zlWarnings.isEmpty()) zlSummary.put("warnings", zlWarnings);
            platforms.put(ScoringModels.PLATFORM_ZHILIAN, zlSummary);
            syncedPlatforms.add("智联招聘");
        }

        // 3. 猎聘
        if (liepinService != null) {
            Map<String, Object> lpSummary = new LinkedHashMap<>();
            List<String> lpWarnings = new ArrayList<>();
            LiepinConfigEntity patch = new LiepinConfigEntity();
            if (!roles.isEmpty()) {
                patch.setKeywords(toJson(roles));
            }
            String matchedCityName = "";
            if (!rawCity.isEmpty()) {
                if (isNationwideCity(rawCity)) {
                    matchedCityName = "全国";
                    patch.setCity("全国");
                } else {
                    String code = liepinService.getCodeByTypeAndName("city", rawCity);
                    if (code != null && !code.isBlank()) {
                        matchedCityName = rawCity;
                    } else if (!trimmedCity.equals(rawCity)) {
                        String trimmedCode = liepinService.getCodeByTypeAndName("city", trimmedCity);
                        if (trimmedCode != null && !trimmedCode.isBlank()) {
                            matchedCityName = trimmedCity;
                        }
                    }
                    if (!matchedCityName.isEmpty()) {
                        patch.setCity(matchedCityName);
                    } else {
                        String warn = "城市「" + rawCity + "」未在猎聘城市字典中匹配到，已保留原猎聘城市设置";
                        lpWarnings.add(warn);
                        allWarnings.add("猎聘：" + warn);
                    }
                }
            }
            String salaryCode = PlatformSalaryFilters.liepinCode(minK, maxK);
            patch.setSalaryCode(salaryCode);
            liepinService.saveOrUpdateFirstSelective(patch);
            lpSummary.put("synced", true);
            lpSummary.put("platformLabel", "猎聘");
            lpSummary.put("keywords", roles);
            lpSummary.put("city", matchedCityName);
            lpSummary.put("salaryCode", salaryCode);
            if (!lpWarnings.isEmpty()) lpSummary.put("warnings", lpWarnings);
            platforms.put(ScoringModels.PLATFORM_LIEPIN, lpSummary);
            syncedPlatforms.add("猎聘");
        }

        // 4. 51job（统一写入标准 JSON 数组，避免前端配置页保存时把方括号写回字段值）
        if (job51Service != null) {
            Map<String, Object> j51Summary = new LinkedHashMap<>();
            List<String> j51Warnings = new ArrayList<>();
            Job51ConfigEntity patch = new Job51ConfigEntity();
            if (!roles.isEmpty()) {
                patch.setKeywords(toJson(roles));
            }
            String matchedCityName = "";
            if (!rawCity.isEmpty()) {
                if (isNationwideCity(rawCity)) {
                    matchedCityName = "不限";
                    patch.setJobArea(toJson(List.of("不限")));
                } else {
                    List<Job51OptionEntity> areaOptions = job51Service.getOptionsByType("jobArea");
                    if (areaOptions != null) {
                        for (Job51OptionEntity opt : areaOptions) {
                            if (opt != null && (rawCity.equals(opt.getName()) || trimmedCity.equals(opt.getName()))) {
                                matchedCityName = opt.getName();
                                break;
                            }
                        }
                    }
                    if (!matchedCityName.isEmpty()) {
                        patch.setJobArea(toJson(List.of(matchedCityName)));
                    } else {
                        String warn = "城市「" + rawCity + "」未在 51job 地区字典中匹配到，已保留原 51job 城市设置";
                        j51Warnings.add(warn);
                        allWarnings.add("51job：" + warn);
                    }
                }
            }
            List<String> matchedSalaryNames = PlatformSalaryFilters.matchingBuckets(
                            minK, maxK, job51Service.getOptionsByType("salary"), Job51OptionEntity::getName)
                    .stream().map(Job51OptionEntity::getName).distinct().toList();
            patch.setSalary(toJson(matchedSalaryNames));
            job51Service.saveOrUpdateFirstSelective(patch);
            j51Summary.put("synced", true);
            j51Summary.put("platformLabel", "51job");
            j51Summary.put("keywords", roles);
            j51Summary.put("city", matchedCityName);
            j51Summary.put("salary", matchedSalaryNames);
            if (!j51Warnings.isEmpty()) j51Summary.put("warnings", j51Warnings);
            platforms.put(ScoringModels.PLATFORM_JOB51, j51Summary);
            syncedPlatforms.add("51job");
        }

        // 5. 广西人才网（仅接受广西区内城市/区县，区外城市提示跳过且绝不静默改为全广西）
        if (gxrcService != null) {
            Map<String, Object> gxrcSummary = new LinkedHashMap<>();
            List<String> gxrcWarnings = new ArrayList<>();
            com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto current = gxrcService.getConfig();
            if (!roles.isEmpty()) {
                current.setKeywords(new ArrayList<>(roles));
            }
            List<String> matchedCityNames = new ArrayList<>();
            if (!rawCity.isEmpty()) {
                if (isNationwideCity(rawCity)) {
                    String warn = "全局城市为「" + rawCity + "」，广西人才网已保留原有区内城市设置（如需全区扫描请显式勾选全广西）";
                    gxrcWarnings.add(warn);
                    allWarnings.add("广西人才网：" + warn);
                } else {
                    var loc = com.zeqi.worker.gxrc.GxrcDictionaries.resolveSearchLocations(
                            List.of(rawCity), profile.getPreferredDistricts());
                    if (loc.hasValidTarget()) {
                        List<String> nextCities = new ArrayList<>();
                        if (loc.explicitAllGuangxi()) {
                            nextCities.add(com.zeqi.worker.gxrc.GxrcDictionaries.ALL_GUANGXI_CODE);
                        } else {
                            for (Integer wp : loc.workPlaceCodes()) {
                                nextCities.add(String.valueOf(wp));
                            }
                            if (nextCities.isEmpty() && loc.parentCityHint() != null) {
                                var parentCity = com.zeqi.worker.gxrc.GxrcDictionaries.resolveCity(loc.parentCityHint());
                                if (parentCity != null) nextCities.add(parentCity.code());
                            }
                        }
                        current.setTargetCities(nextCities);
                        current.setTargetDistricts(new ArrayList<>(loc.businessDistinctCodes()));
                        matchedCityNames.addAll(loc.matchedCityNames());
                    } else {
                        String warn = "城市「" + rawCity + "」不在广西人才网支持的广西区内范围内，已保留原城市设置";
                        gxrcWarnings.add(warn);
                        allWarnings.add("广西人才网：" + warn);
                    }
                }
            }
            String salaryCode = com.zeqi.worker.gxrc.GxrcDictionaries.mapExpectedSalaryToPaypackage(minK, maxK);
            if (!salaryCode.isEmpty()) {
                current.setSalaryCodes(List.of(salaryCode));
            }
            gxrcService.saveConfig(current);
            gxrcSummary.put("synced", true);
            gxrcSummary.put("platformLabel", "广西人才网");
            gxrcSummary.put("keywords", roles);
            gxrcSummary.put("city", String.join("、", matchedCityNames));
            gxrcSummary.put("salary", salaryCode.isEmpty() ? List.of() : List.of(salaryCode));
            if (!gxrcWarnings.isEmpty()) gxrcSummary.put("warnings", gxrcWarnings);
            platforms.put(ScoringModels.PLATFORM_GXRC, gxrcSummary);
            syncedPlatforms.add("广西人才网");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("platforms", platforms);
        result.put("syncedPlatforms", syncedPlatforms);
        result.put("syncedCount", syncedPlatforms.size());
        result.put("warnings", allWarnings);
        return result;
    }

    /**
     * 只读计算当前全局「求职偏好」映射到 Boss 抓取筛选 10 项字段的期望默认值（同时返回 code 与展示名），
     * 供 Boss「抓取筛选」页逐字段对比“同全局 / 已单独覆写”与单项一键还原（与 applyProfileToBossConfig 100% 同源）。
     */
    public Map<String, Object> computeExpectedBossFilterDefaults() {
        PreferenceProfileDto profile = getOrCreateActiveProfile();
        Map<String, Object> out = new LinkedHashMap<>();

        List<String> roles = cleanStringList(profile.getTargetRoles());
        out.put("keywords", roles);

        String cityCode = "";
        String cityName = "";
        if (bossService != null && profile.getHomeCity() != null && !profile.getHomeCity().isBlank()) {
            String rawCity = profile.getHomeCity().trim();
            String normalizedCity = bossService.normalizeCityToName(rawCity);
            BossOptionEntity matchedCity = bossService.findOptionByTypeAndName("city", normalizedCity);
            if (matchedCity == null) {
                matchedCity = bossService.getOptionByTypeAndCode("city", rawCity);
            }
            if (matchedCity != null && matchedCity.getCode() != null && !"0".equals(matchedCity.getCode().trim())
                    && matchedCity.getName() != null && !"不限".equals(matchedCity.getName().trim())) {
                cityCode = matchedCity.getCode().trim();
                cityName = matchedCity.getName().trim();
            } else if (isNationwideCity(rawCity)) {
                cityCode = BossService.NATIONWIDE_CITY_CODE;
                cityName = "全国";
            } else {
                cityName = rawCity;
            }
        }
        out.put("cityCode", cityCode);
        out.put("cityName", cityName);

        String jobTypeName = nonBlankOr(profile.getJobType(), "全职", "全职");
        out.put("jobTypeName", jobTypeName);
        out.put("jobType", resolveSingleBossOptionCode("jobType", jobTypeName));

        List<String> bossSalaryOptions = getOptionNames("salary");
        List<String> mappedSalaryNames = mapSalaryRangeToBossLabels(
                profile.getExpectedSalaryMinK(),
                profile.getExpectedSalaryMaxK(),
                bossSalaryOptions
        );
        out.put("expectedSalaryMinK", profile.getExpectedSalaryMinK());
        out.put("expectedSalaryMaxK", profile.getExpectedSalaryMaxK());
        out.put("salaryNames", mappedSalaryNames);
        out.put("salary", resolveBossOptionCodes("salary", mappedSalaryNames));

        List<String> expNames = filterUnlimited(profile.getPreferredExperiences());
        out.put("experienceNames", expNames);
        out.put("experience", resolveBossOptionCodes("experience", expNames));

        List<String> degNames = filterUnlimited(profile.getPreferredDegrees());
        out.put("degreeNames", degNames);
        out.put("degree", resolveBossOptionCodes("degree", degNames));

        List<String> indNames = filterUnlimited(profile.getPreferredIndustries());
        out.put("industryNames", indNames);
        out.put("industry", resolveBossOptionCodes("industry", indNames));

        List<String> scaleNames = filterUnlimited(profile.getPreferredScales());
        out.put("scaleNames", scaleNames);
        out.put("scale", resolveBossOptionCodes("scale", scaleNames));

        List<String> stageNames = filterUnlimited(profile.getPreferredStages());
        out.put("stageNames", stageNames);
        out.put("stage", resolveBossOptionCodes("stage", stageNames));

        out.put("filterDeadHr", profile.isFilterDeadHr() ? 1 : 0);
        return out;
    }

    private String resolveSingleBossOptionCode(String type, String nameOrCode) {
        if (bossService == null || nameOrCode == null || nameOrCode.isBlank()) return "";
        BossOptionEntity opt = bossService.findOptionByTypeAndName(type, nameOrCode.trim());
        if (opt == null) opt = bossService.getOptionByTypeAndCode(type, nameOrCode.trim());
        return (opt != null && opt.getCode() != null) ? opt.getCode().trim() : "";
    }

    private List<String> resolveBossOptionCodes(String type, List<String> names) {
        if (bossService == null || names == null || names.isEmpty()) return Collections.emptyList();
        List<String> codes = new ArrayList<>();
        for (String name : names) {
            if (name == null || name.isBlank() || "不限".equals(name.trim())) continue;
            BossOptionEntity opt = bossService.findOptionByTypeAndName(type, name.trim());
            if (opt == null) opt = bossService.getOptionByTypeAndCode(type, name.trim());
            if (opt != null && opt.getCode() != null && !"0".equals(opt.getCode().trim())) {
                String code = opt.getCode().trim();
                if (!codes.contains(code)) codes.add(code);
            }
        }
        return codes;
    }

    /**
     * 三方继承同步：对比「旧全局预期值 vs Boss 当前值 vs 新全局预期值」。
     * - 若 Boss 当前值 == 旧全局预期值（说明用户未在 Boss 单独覆写），则自动更新为新全局预期值；
     * - 若 Boss 当前值 != 旧全局预期值（说明用户在 Boss 单独覆写过），则完整保留用户的 Boss 覆写值。
     */
    BossCascadeResult cascadeNonOverriddenFiltersToBoss(
            PreferenceProfileDto previous,
            PreferenceProfileDto updated
    ) {
        if (bossService == null || previous == null || updated == null) {
            return new BossCascadeResult(Collections.emptyList(), Collections.emptyList());
        }
        BossConfigEntity bossCfg;
        try {
            bossCfg = bossService.getFirstConfig();
        } catch (Exception e) {
            log.debug("读取 Boss 配置失败，跳过三方继承同步: {}", e.getMessage());
            return new BossCascadeResult(Collections.emptyList(), Collections.emptyList());
        }
        if (bossCfg == null) {
            return new BossCascadeResult(Collections.emptyList(), Collections.emptyList());
        }

        BossConfigEntity patch = new BossConfigEntity();
        List<String> syncedFields = new ArrayList<>();
        List<String> preservedOverrides = new ArrayList<>();

        // 1. 搜索关键词
        List<String> oldRoles = cleanStringList(previous.getTargetRoles());
        List<String> newRoles = cleanStringList(updated.getTargetRoles());
        List<String> bossRoles = cleanStringList(parseFlexibleList(bossCfg.getKeywords()));
        Set<String> oldRoleSet = toLowerSet(oldRoles);
        Set<String> newRoleSet = toLowerSet(newRoles);
        Set<String> bossRoleSet = toLowerSet(bossRoles);
        if (!oldRoleSet.equals(newRoleSet)) {
            if (bossRoleSet.equals(oldRoleSet) && !newRoles.isEmpty()) {
                patch.setKeywords(toJson(newRoles));
                syncedFields.add("搜索关键词");
            } else if (!bossRoleSet.equals(newRoleSet)) {
                preservedOverrides.add("搜索关键词");
            }
        }

        // 2. 工作城市（历史档案中的「不限」统一按「全国」对比，不动 Boss 平台自身 0/不限 语义）
        String oldCity = resolveValidBossCityName(normalizeHomeCity(previous.getHomeCity()));
        String newCity = resolveValidBossCityName(normalizeHomeCity(updated.getHomeCity()));
        String bossCity = resolveValidBossCityName(bossCfg.getCityCode());
        if (!Objects.equals(oldCity, newCity)) {
            if (Objects.equals(bossCity, oldCity) && newCity != null) {
                patch.setCityCode(newCity);
                syncedFields.add("工作城市");
            } else if (!Objects.equals(bossCity, newCity)) {
                preservedOverrides.add("工作城市");
            }
        }

        // 3. 职位类型
        String oldJobType = normalizeBossOptionName("jobType", nonBlankOr(previous.getJobType(), "全职", "全职"));
        String newJobType = normalizeBossOptionName("jobType", nonBlankOr(updated.getJobType(), "全职", "全职"));
        String bossJobType = normalizeBossOptionName("jobType", bossCfg.getJobType());
        if (!Objects.equals(oldJobType, newJobType)) {
            if ((bossJobType == null || Objects.equals(bossJobType, oldJobType)) && newJobType != null) {
                patch.setJobType(newJobType);
                syncedFields.add("职位类型");
            } else if (!Objects.equals(bossJobType, newJobType)) {
                preservedOverrides.add("职位类型");
            }
        }

        // 4. 薪资待遇（按 Boss 薪资档位名称集合对比）
        List<String> bossSalaryOptions = getOptionNames("salary");
        List<String> oldSalaries = mapSalaryRangeToBossLabels(
                previous.getExpectedSalaryMinK(), previous.getExpectedSalaryMaxK(), bossSalaryOptions);
        List<String> newSalaries = mapSalaryRangeToBossLabels(
                updated.getExpectedSalaryMinK(), updated.getExpectedSalaryMaxK(), bossSalaryOptions);
        Set<String> oldSalSet = normalizeBossOptionNameSet("salary", oldSalaries);
        Set<String> newSalSet = normalizeBossOptionNameSet("salary", newSalaries);
        Set<String> bossSalSet = normalizeBossOptionNameSet("salary", parseFlexibleList(bossCfg.getSalary()));
        boolean salaryRangeChanged = !Objects.equals(previous.getExpectedSalaryMinK(), updated.getExpectedSalaryMinK())
                || !Objects.equals(previous.getExpectedSalaryMaxK(), updated.getExpectedSalaryMaxK())
                || !oldSalSet.equals(newSalSet);
        if (salaryRangeChanged) {
            if (bossSalSet.equals(oldSalSet)) {
                patchBossSalary(patch, updated, newSalaries);
                syncedFields.add("薪资待遇");
            } else if (!bossSalSet.equals(newSalSet)) {
                preservedOverrides.add("薪资待遇");
            }
        }

        // 5~9. 经验 / 学历 / 行业 / 规模 / 融资阶段（空 = 不限）
        cascadeMultiOptionField("experience", "工作经验",
                previous.getPreferredExperiences(), updated.getPreferredExperiences(), bossCfg.getExperience(),
                patch::setExperience, syncedFields, preservedOverrides);
        cascadeMultiOptionField("degree", "学历要求",
                previous.getPreferredDegrees(), updated.getPreferredDegrees(), bossCfg.getDegree(),
                patch::setDegree, syncedFields, preservedOverrides);
        cascadeMultiOptionField("industry", "公司行业",
                previous.getPreferredIndustries(), updated.getPreferredIndustries(), bossCfg.getIndustry(),
                patch::setIndustry, syncedFields, preservedOverrides);
        cascadeMultiOptionField("scale", "公司规模",
                previous.getPreferredScales(), updated.getPreferredScales(), bossCfg.getScale(),
                patch::setScale, syncedFields, preservedOverrides);
        cascadeMultiOptionField("stage", "融资阶段",
                previous.getPreferredStages(), updated.getPreferredStages(), bossCfg.getStage(),
                patch::setStage, syncedFields, preservedOverrides);

        // 10. 不活跃 HR 过滤
        int oldDeadHr = previous.isFilterDeadHr() ? 1 : 0;
        int newDeadHr = updated.isFilterDeadHr() ? 1 : 0;
        int bossDeadHr = bossCfg.getFilterDeadHr() != null ? bossCfg.getFilterDeadHr() : 0;
        if (oldDeadHr != newDeadHr) {
            if (bossDeadHr == oldDeadHr) {
                patch.setFilterDeadHr(newDeadHr);
                syncedFields.add("不活跃 HR 过滤");
            } else if (bossDeadHr != newDeadHr) {
                preservedOverrides.add("不活跃 HR 过滤");
            }
        }

        if (!syncedFields.isEmpty()) {
            bossService.saveOrUpdateFirstSelective(patch);
            log.info("全局求职偏好更新已自动同步 {} 项未覆写抓取条件至 Boss: {}（保留覆写 {} 项: {}）",
                    syncedFields.size(), syncedFields, preservedOverrides.size(), preservedOverrides);
        }
        return new BossCascadeResult(syncedFields, preservedOverrides);
    }

    private void patchBossSalary(BossConfigEntity patch, PreferenceProfileDto profile, List<String> labels) {
        patch.setSalary(bossService.toBracketListString(labels.isEmpty() ? List.of("不限") : labels));
        patch.setExpectedSalaryMin(profile.getExpectedSalaryMinK() != null ? profile.getExpectedSalaryMinK() : 0);
        patch.setExpectedSalaryMax(profile.getExpectedSalaryMaxK() != null ? profile.getExpectedSalaryMaxK() : 0);
    }

    private void cascadeMultiOptionField(
            String optionType,
            String fieldLabel,
            List<String> oldPrefRaw,
            List<String> newPrefRaw,
            String bossRaw,
            java.util.function.Consumer<String> patchSetter,
            List<String> syncedFields,
            List<String> preservedOverrides
    ) {
        List<String> oldClean = filterUnlimited(oldPrefRaw);
        List<String> newClean = filterUnlimited(newPrefRaw);
        Set<String> oldSet = normalizeBossOptionNameSet(optionType, oldClean);
        Set<String> newSet = normalizeBossOptionNameSet(optionType, newClean);
        if (oldSet.equals(newSet)) {
            return;
        }
        Set<String> bossSet = normalizeBossOptionNameSet(optionType, parseFlexibleList(bossRaw));
        if (bossSet.equals(oldSet)) {
            patchSetter.accept(bossService.toBracketListString(newClean.isEmpty() ? List.of("不限") : newClean));
            syncedFields.add(fieldLabel);
        } else if (!bossSet.equals(newSet)) {
            preservedOverrides.add(fieldLabel);
        }
    }

    private String resolveValidBossCityName(String rawCityOrCode) {
        if (bossService == null || rawCityOrCode == null || rawCityOrCode.isBlank()) return null;
        List<String> parsed = parseFlexibleList(rawCityOrCode);
        String token = parsed.isEmpty() ? rawCityOrCode.trim() : parsed.get(0).trim();
        if (token.isEmpty() || "0".equals(token) || "不限".equals(token)) return null;
        String normalized = bossService.normalizeCityToName(token);
        BossOptionEntity matched = bossService.findOptionByTypeAndName("city", normalized);
        if (matched == null) matched = bossService.getOptionByTypeAndCode("city", token);
        if (matched != null && matched.getCode() != null && !"0".equals(matched.getCode().trim())
                && matched.getName() != null && !"不限".equals(matched.getName().trim())) {
            return matched.getName().trim();
        }
        return (normalized != null && !normalized.isBlank() && !"不限".equals(normalized.trim()))
                ? normalized.trim() : null;
    }

    private String normalizeBossOptionName(String type, String raw) {
        if (raw == null || raw.isBlank()) return null;
        List<String> parsed = parseFlexibleList(raw);
        String token = parsed.isEmpty() ? raw.trim() : parsed.get(0).trim();
        if (token.isEmpty() || "0".equals(token) || "不限".equals(token)) return null;
        if (bossService != null) {
            BossOptionEntity opt = bossService.findOptionByTypeAndName(type, token);
            if (opt == null) opt = bossService.getOptionByTypeAndCode(type, token);
            if (opt != null && opt.getName() != null && !opt.getName().isBlank()) {
                String name = opt.getName().trim();
                return "不限".equals(name) ? null : name;
            }
        }
        return token;
    }

    private Set<String> normalizeBossOptionNameSet(String type, List<String> items) {
        if (items == null || items.isEmpty()) return Collections.emptySet();
        Set<String> set = new TreeSet<>();
        for (String item : items) {
            String normalized = normalizeBossOptionName(type, item);
            if (normalized != null && !normalized.isBlank()) {
                set.add(normalized);
            }
        }
        return set;
    }

    private static Set<String> toLowerSet(List<String> items) {
        if (items == null || items.isEmpty()) return Collections.emptySet();
        Set<String> set = new TreeSet<>();
        for (String s : items) {
            if (s != null && !s.isBlank()) {
                set.add(s.trim().toLowerCase(Locale.ROOT));
            }
        }
        return set;
    }

    /**
     * 将连续月薪区间 [minK, maxK] 映射为所有与之重叠的 Boss 薪资字典档位（如 3..20K -> [3-5K, 5-10K, 10-20K]）
     */
    public static List<String> mapSalaryRangeToBossLabels(Integer minK, Integer maxK, List<String> availableLabels) {
        List<String> candidates = (availableLabels != null && !availableLabels.isEmpty())
                ? availableLabels
                : List.of("3K以下", "3-5K", "5-10K", "10-20K", "20-50K", "50K以上");
        return PlatformSalaryFilters.matchingBuckets(minK, maxK, candidates, label -> label)
                .stream().map(String::trim).distinct().toList();
    }

    /**
     * 将多选期望职级映射为 Boss 经验字典选项名
     */
    public static List<String> mapTargetLevelsToBossExperiences(List<String> targetLevels, List<String> availableExpNames) {
        if (targetLevels == null || targetLevels.isEmpty()) return Collections.emptyList();
        List<String> opts = (availableExpNames != null && !availableExpNames.isEmpty())
                ? availableExpNames
                : List.of("在校/应届", "1年以内", "1-3年", "3-5年", "5-10年", "10年以上");

        LinkedHashSet<String> matched = new LinkedHashSet<>();
        for (String opt : opts) {
            if (opt == null || opt.isBlank() || "不限".equals(opt.trim())) continue;
            if (targetLevels.contains("JUNIOR") && (opt.contains("1年以下") || opt.contains("1年以内") || opt.contains("1-3"))) {
                matched.add(opt.trim());
            }
            if (targetLevels.contains("MID") && opt.contains("3-5")) {
                matched.add(opt.trim());
            }
            if (targetLevels.contains("SENIOR") && opt.contains("5-10")) {
                matched.add(opt.trim());
            }
            if ((targetLevels.contains("STAFF_EXPERT") || targetLevels.contains("MANAGER")) && opt.contains("10年以上")) {
                matched.add(opt.trim());
            }
        }
        return new ArrayList<>(matched);
    }

    /**
     * 返回全局求职偏好可用的所有标准选项字典（城市、商圈、行业、学历、公司规模、融资阶段）
     */
    public Map<String, Object> getGlobalOptionCatalog(String selectedCity) {
        Map<String, Object> result = getLocationOptions(selectedCity);
        result.put("industries", getOptionNames("industry"));
        result.put("degrees", getOptionNames("degree"));
        result.put("scales", getOptionNames("scale"));
        result.put("stages", getOptionNames("stage"));
        result.put("experiences", getOptionNames("experience"));
        List<String> jobTypes = new ArrayList<>();
        jobTypes.add("不限");
        jobTypes.addAll(getOptionNames("jobType"));
        result.put("jobTypes", jobTypes);
        return result;
    }

    private List<String> getOptionNames(String type) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (bossService != null) {
            try {
                for (BossOptionEntity opt : bossService.getOptionsByType(type)) {
                    String n = opt.getName() != null ? opt.getName().trim() : "";
                    if (!n.isEmpty() && !"不限".equals(n)) {
                        names.add(n);
                    }
                }
            } catch (Exception e) {
                log.debug("读取选项字典失败 (type={}): {}", type, e.getMessage());
            }
        }
        return new ArrayList<>(names);
    }

    /**
     * 返回城市列表（来自 boss_option 字典）及指定城市的商圈/行政区候选项（内置 + 从已抓 Boss 岗位地址动态提取）。
     */
    public Map<String, Object> getLocationOptions(String selectedCity) {
        LinkedHashSet<String> cities = new LinkedHashSet<>();
        cities.add("全国");
        if (bossService != null) {
            try {
                for (BossOptionEntity opt : bossService.getOptionsByType("city")) {
                    String name = opt.getName() != null ? opt.getName().trim() : "";
                    if (!name.isEmpty() && !"不限".equals(name)) {
                        cities.add(name);
                    }
                }
            } catch (Exception e) {
                log.debug("读取 boss_option 城市列表失败: {}", e.getMessage());
            }
        }
        cities.addAll(BUILTIN_CITY_DISTRICTS.keySet());

        String normalizedCity = selectedCity != null ? selectedCity.trim() : "";
        LinkedHashSet<String> districts = new LinkedHashSet<>();
        if (!normalizedCity.isEmpty() && !isNationwideCity(normalizedCity)) {
            // 1. 先加内置核心行政区与热门商圈
            for (Map.Entry<String, List<String>> entry : BUILTIN_CITY_DISTRICTS.entrySet()) {
                if (normalizedCity.contains(entry.getKey()) || entry.getKey().contains(normalizedCity)) {
                    districts.addAll(entry.getValue());
                }
            }
            // 2. 再从本地已抓 Boss 岗位里动态提取该城市真实出现过的区/商圈/园区
            if (bossService != null) {
                try {
                    for (BossJobDataEntity job : bossService.listAllBossJobs()) {
                        String loc = job.getLocation() != null ? job.getLocation() : "";
                        String addr = job.getCompanyAddress() != null ? job.getCompanyAddress() : "";
                        if (!loc.contains(normalizedCity) && !addr.contains(normalizedCity)) {
                            continue;
                        }
                        // Boss location 常见格式："南宁·青秀区·东盟商务区"
                        String[] parts = loc.split("[·\\-\\s/]+");
                        for (String p : parts) {
                            String t = p.trim();
                            if (t.length() >= 2 && !t.equals(normalizedCity) && !t.equals(normalizedCity + "市")) {
                                districts.add(t);
                            }
                        }
                        Matcher m = DISTRICT_EXTRACT_PATTERN.matcher(addr);
                        while (m.find()) {
                            String token = m.group(1).trim();
                            if (token.length() >= 2 && !token.equals(normalizedCity + "市")) {
                                districts.add(token);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.debug("动态提取商圈候选异常: {}", e.getMessage());
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cities", new ArrayList<>(cities));
        result.put("city", normalizedCity);
        result.put("districts", new ArrayList<>(districts));
        return result;
    }

    /**
     * 当用户在「AI配置」页更新了 ai.introduce 时，按 R2 双粒度边界同步至打招呼精炼简介 greeting_introduce，
     * 严禁反向覆盖完整履历 resume_text（当历史用户尚无 resume_text 时才兼容补齐 resume_text）。
     */
    public boolean syncResumeFromAiIntroduce(String newIntroduce) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockProfileWrites,
                () -> {
                    UserPreferenceProfileEntity entity = findActiveEntity();
                    if (entity == null) {
                        return false;
                    }
                    String normalizedIntro = newIntroduce == null ? "" : newIntroduce.trim();
                    String currentGreeting = entity.getGreetingIntroduce() == null ? "" : entity.getGreetingIntroduce().trim();
                    String currentResume = entity.getResumeText() == null ? "" : entity.getResumeText().trim();

                    boolean resumeWasEmpty = currentResume.isEmpty() && entity.getActiveResumeId() == null;
                    if (Objects.equals(normalizedIntro, currentGreeting) && (!resumeWasEmpty || normalizedIntro.isEmpty())) {
                        return false;
                    }

                    entity.setGreetingIntroduce(normalizedIntro);
                    boolean inputHashChanged = false;
                    if (resumeWasEmpty && !normalizedIntro.isEmpty()) {
                        // 仅对从未填写过完整履历且未关联本地简历的纯老用户提供冷启动补齐
                        entity.setResumeText(normalizedIntro);
                        PreferenceProfileDto dto = toDto(entity);
                        String newHash = computeInputHash(dto);
                        inputHashChanged = !Objects.equals(newHash, entity.getProfileInputHash());
                        entity.setProfileInputHash(newHash);
                        entity.setScoringRevision(entity.getScoringRevision() != null ? entity.getScoringRevision() + 1 : 1L);
                    }
                    entity.setUpdatedAt(LocalDateTime.now());
                    profileMapper.updateById(entity);
                    log.info("已将 ai.introduce 同步至求职偏好打招呼精炼简介（id={}，完整履历保持保护状态）", entity.getId());
                    return inputHashChanged;
                }
        );
    }

    private void syncResumeToAiIntroduce(String greetingIntroduce, String resumeText) {
        if (aiService == null) return;
        String effective = (greetingIntroduce != null && !greetingIntroduce.isBlank())
                ? greetingIntroduce.trim()
                : (resumeText != null ? resumeText.trim() : "");
        try {
            AiEntity aiConfig = aiService.getAiConfig();
            String currentIntroduce = aiConfig != null && aiConfig.getIntroduce() != null ? aiConfig.getIntroduce().trim() : "";
            if (!Objects.equals(currentIntroduce, effective)) {
                aiService.saveOrUpdateAiConfig(effective, null);
                log.info("已将求职偏好打招呼简介同步至 ai.introduce（{}）",
                        effective.isEmpty() ? "已清空" : ((greetingIntroduce != null && !greetingIntroduce.isBlank()) ? "使用精炼简介" : "回退完整履历"));
            }
        } catch (Exception e) {
            log.warn("同步 ai.introduce 失败（不影响偏好保存）: {}", e.getMessage());
        }
    }

    private UserPreferenceProfileEntity findActiveEntity() {
        QueryWrapper<UserPreferenceProfileEntity> qw = new QueryWrapper<>();
        qw.eq("is_active", 1).orderByDesc("id").last("LIMIT 1");
        UserPreferenceProfileEntity entity = profileMapper.selectOne(qw);
        if (entity == null) {
            QueryWrapper<UserPreferenceProfileEntity> fallback = new QueryWrapper<>();
            fallback.orderByDesc("id").last("LIMIT 1");
            entity = profileMapper.selectOne(fallback);
        }
        return entity;
    }

    static boolean isBootstrapResumePlaceholder(String text) {
        return text == null || text.isBlank() || text.trim().equals(
                "请在「求职偏好」或此处填写你的真实技术栈、项目经验与核心优势，AI 将基于该背景生成定制打招呼语与岗位深度研判。");
    }

    private UserPreferenceProfileEntity createBootstrapProfile() {
        String introduce = "";
        try {
            AiEntity ai = aiService != null ? aiService.getAiConfig() : null;
            if (ai != null && !isBootstrapResumePlaceholder(ai.getIntroduce())
                    && !ai.getIntroduce().contains("请在此填写")) {
                introduce = ai.getIntroduce().trim();
            }
        } catch (Exception ignore) {}

        List<String> targetRoles = new ArrayList<>();
        String homeCity = "";
        Integer minK = null;
        Integer maxK = null;
        List<String> targetLevels = new ArrayList<>();
        List<String> industries = new ArrayList<>();
        List<String> scales = new ArrayList<>();
        List<String> stages = new ArrayList<>();
        List<String> degrees = new ArrayList<>();
        List<String> experiences = new ArrayList<>();
        String jobType = "全职";
        boolean filterDeadHr = true;

        try {
            BossConfigEntity bossCfg = bossService != null ? bossService.getFirstConfig() : null;
            if (bossCfg != null) {
                targetRoles = parseFlexibleList(bossCfg.getKeywords());
                homeCity = bossService.normalizeCityToName(bossCfg.getCityCode());
                if ("不限".equals(homeCity) || "全国".equals(homeCity)) {
                    homeCity = "";
                }
                SalaryBand band = resolveBossSalaryBand(bossCfg, getOptionNames("salary"));
                if (band != null) {
                    minK = band.minK();
                    maxK = band.maxK();
                }
                List<String> inferred = inferTargetLevels(bossCfg.getExperience());
                if (!inferred.isEmpty()) {
                    targetLevels = inferred;
                }
                experiences = filterUnlimited(parseFlexibleList(bossCfg.getExperience()));
                if (bossCfg.getJobType() != null && !bossCfg.getJobType().isBlank()) {
                    jobType = bossCfg.getJobType().trim();
                }
                if (bossCfg.getFilterDeadHr() != null) {
                    filterDeadHr = bossCfg.getFilterDeadHr() == 1;
                }
                industries = filterUnlimited(parseFlexibleList(bossCfg.getIndustry()));
                scales = filterUnlimited(parseFlexibleList(bossCfg.getScale()));
                stages = filterUnlimited(parseFlexibleList(bossCfg.getStage()));
                degrees = filterUnlimited(parseFlexibleList(bossCfg.getDegree()));
            }
        } catch (Exception e) {
            log.debug("引导偏好配置时读取 Boss 配置异常: {}", e.getMessage());
        }

        List<String> coreSkills = extractSkillsFromText(introduce, targetRoles);
        Map<String, Integer> defaultStars = ScoringModels.defaultPresets().get(0).getStars();
        Map<String, Double> defaultWeights = ScoringModels.starsToWeights(defaultStars);
        Integer floorK = minK != null && minK > 0 ? Math.max(1, (int) Math.floor(minK * 0.85)) : null;

        PreferenceProfileDto dto = PreferenceProfileDto.builder()
                .presetMode("BALANCED")
                .targetRoles(targetRoles)
                .targetLevel(targetLevels.isEmpty() ? "" : targetLevels.get(0))
                .targetLevels(targetLevels)
                .coreSkills(coreSkills)
                .bonusSkills(new ArrayList<>())
                .resumeText(introduce)
                .expectedSalaryMinK(minK)
                .expectedSalaryMaxK(maxK)
                .hardFloorSalaryK(floorK)
                .homeCity(homeCity)
                .preferredDistricts(new ArrayList<>())
                .remotePreference("ANY")
                .subjectiveRatio(ScoringAggregator.computeSubjectiveRatio(defaultWeights))
                .dimensionStars(defaultStars)
                .weights(defaultWeights)
                .hardVetoRules(new HardVetoRules())
                .unseenWarnDays(7)
                .unseenDemoteDays(14)
                .syncWithBossConfig(true)
                .preferredIndustries(industries)
                .preferredScales(scales)
                .preferredStages(stages)
                .preferredDegrees(degrees)
                .preferredExperiences(experiences)
                .jobType(jobType)
                .filterDeadHr(filterDeadHr)
                .userDegree("")
                .excludeKeywords(new ArrayList<>())
                .build();
        dto.setProfileInputHash(computeInputHash(dto));

        UserPreferenceProfileEntity entity = new UserPreferenceProfileEntity();
        applyDtoToEntity(dto, entity);
        entity.setScoringRevision(1L);
        LocalDateTime now = LocalDateTime.now();
        entity.setIsActive(1);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        profileMapper.insert(entity);
        log.info("已基于 Boss 配置与 AI 简历初始化默认求职偏好档案（id={}）", entity.getId());
        return entity;
    }

    /**
     * 保留与下发档位匹配的精确薪资边界。独立选择的档位按其实际范围导入。
     */
    public static SalaryBand resolveBossSalaryBand(BossConfigEntity bossCfg) {
        return resolveBossSalaryBand(bossCfg, null);
    }

    private static SalaryBand resolveBossSalaryBand(BossConfigEntity bossCfg, List<String> availableLabels) {
        if (bossCfg == null) return null;
        List<String> salaryLabels = filterUnlimited(parseFlexibleList(bossCfg.getSalary()));
        Integer exactMin = normalizeToK(bossCfg.getExpectedSalaryMin());
        Integer exactMax = normalizeToK(bossCfg.getExpectedSalaryMax());
        if (exactMin != null && exactMax != null && exactMax < exactMin) exactMax = exactMin;
        SalaryBand exactBand = PlatformSalaryFilters.hasBounds(exactMin, exactMax)
                ? new SalaryBand(exactMin, exactMax) : null;
        if (salaryLabels.isEmpty()) return exactBand;
        if (exactBand != null && toLowerSet(salaryLabels).equals(toLowerSet(
                mapSalaryRangeToBossLabels(exactBand.minK(), exactBand.maxK(), availableLabels)))) {
            return exactBand;
        }

        double lower = Double.POSITIVE_INFINITY;
        double upper = 0;
        for (String label : salaryLabels) {
            PlatformSalaryFilters.SalaryBucket bucket = PlatformSalaryFilters.parseBucket(label);
            if (bucket != null) {
                lower = Math.min(lower, bucket.lower());
                upper = Math.max(upper, bucket.upper());
            }
        }
        if (!Double.isFinite(lower)) return exactBand;
        return new SalaryBand(
                lower > 0 ? Math.max(1, (int) Math.round(lower)) : null,
                Double.isFinite(upper) ? Math.max(1, (int) Math.round(upper)) : null);
    }

    /**
     * 将 Boss 多选经验字典（如 [1年以下, 1-3年, 3-5年, 5-10年]）完整映射为多选期望职级列表
     */
    public static List<String> inferTargetLevels(String expRaw) {
        if (expRaw == null || expRaw.isBlank()) return new ArrayList<>();
        List<String> items = filterUnlimited(parseFlexibleList(expRaw));
        LinkedHashSet<String> levels = new LinkedHashSet<>();
        for (String item : items) {
            if (item.contains("在校") || item.contains("应届") || item.contains("1年以下") || item.contains("1年以内") || item.contains("1-3")) {
                levels.add("JUNIOR");
            } else if (item.contains("3-5")) {
                levels.add("MID");
            } else if (item.contains("5-10")) {
                levels.add("SENIOR");
            } else if (item.contains("10年以上")) {
                levels.add("STAFF_EXPERT");
            }
        }
        return new ArrayList<>(levels);
    }

    private PreferenceProfileDto sanitizeRequest(PreferenceProfileDto req, PreferenceProfileDto fallback) {
        PreferenceProfileDto base = fallback != null ? fallback : PreferenceProfileDto.builder()
                .presetMode("BALANCED")
                .targetLevel("")
                .targetLevels(new ArrayList<>())
                .remotePreference("ANY")
                .dimensionStars(ScoringModels.defaultPresets().get(0).getStars())
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .expectedSalaryMinK(null)
                .expectedSalaryMaxK(null)
                .hardFloorSalaryK(null)
                .unseenWarnDays(7)
                .unseenDemoteDays(14)
                .syncWithBossConfig(true)
                .build();

        // 优先使用 0-10 打星制（若传入了 dimensionStars），并自动折算为总和 100% 的 weights
        Map<String, Integer> sanitizedStars;
        Map<String, Double> normalizedWeights;
        if (req != null && req.getDimensionStars() != null && !req.getDimensionStars().isEmpty()) {
            sanitizedStars = sanitizeStars(req.getDimensionStars(), base.getDimensionStars());
            normalizedWeights = ScoringModels.starsToWeights(sanitizedStars);
        } else if (req != null && req.getWeights() != null && !req.getWeights().isEmpty()) {
            normalizedWeights = ScoringAggregator.normalizeWeights(req.getWeights());
            sanitizedStars = ScoringModels.weightsToStars(normalizedWeights);
        } else {
            sanitizedStars = sanitizeStars(base.getDimensionStars(), ScoringModels.defaultPresets().get(0).getStars());
            normalizedWeights = ScoringModels.starsToWeights(sanitizedStars);
        }
        double subRatio = ScoringAggregator.computeSubjectiveRatio(normalizedWeights);

        // 兼容处理多选 targetLevels 与旧单选 targetLevel；空列表表示「不限职级」，不再静默回退 SENIOR
        List<String> targetLevels = new ArrayList<>();
        boolean explicitClearLevels = req != null
                && req.getTargetLevel() != null
                && req.getTargetLevel().isEmpty()
                && (req.getTargetLevels() == null || req.getTargetLevels().isEmpty());
        if (req != null && req.getTargetLevels() != null && !req.getTargetLevels().isEmpty()) {
            targetLevels = cleanStringList(req.getTargetLevels());
        } else if (req != null && req.getTargetLevel() != null && !req.getTargetLevel().isBlank()) {
            targetLevels = parseTargetLevelsField(req.getTargetLevel());
        } else if (!explicitClearLevels && base.getTargetLevels() != null && !base.getTargetLevels().isEmpty()) {
            targetLevels = cleanStringList(base.getTargetLevels());
        }

        Integer minK;
        if (req != null && req.getExpectedSalaryMinK() != null) {
            minK = req.getExpectedSalaryMinK() > 0 ? req.getExpectedSalaryMinK() : null;
        } else {
            minK = (base.getExpectedSalaryMinK() != null && base.getExpectedSalaryMinK() > 0) ? base.getExpectedSalaryMinK() : null;
        }
        Integer maxK;
        if (req != null && req.getExpectedSalaryMaxK() != null) {
            maxK = req.getExpectedSalaryMaxK() > 0 ? req.getExpectedSalaryMaxK() : null;
        } else {
            maxK = (base.getExpectedSalaryMaxK() != null && base.getExpectedSalaryMaxK() > 0) ? base.getExpectedSalaryMaxK() : null;
        }
        if (minK != null && maxK != null && maxK < minK) {
            Integer tmp = minK;
            minK = maxK;
            maxK = tmp;
        }
        Integer floorK;
        if (req != null && req.getHardFloorSalaryK() != null) {
            floorK = req.getHardFloorSalaryK() > 0 ? req.getHardFloorSalaryK() : null;
        } else {
            floorK = (base.getHardFloorSalaryK() != null && base.getHardFloorSalaryK() > 0) ? base.getHardFloorSalaryK() : null;
        }

        int warnDays = req != null && req.getUnseenWarnDays() != null && req.getUnseenWarnDays() >= 1
                ? Math.min(90, req.getUnseenWarnDays()) : (base.getUnseenWarnDays() != null ? base.getUnseenWarnDays() : 7);
        int demoteDays = req != null && req.getUnseenDemoteDays() != null && req.getUnseenDemoteDays() >= warnDays
                ? Math.min(180, req.getUnseenDemoteDays()) : Math.max(warnDays, base.getUnseenDemoteDays() != null ? base.getUnseenDemoteDays() : 14);

        boolean syncFlag = req != null ? req.isSyncWithBossConfig() : base.isSyncWithBossConfig();
        Long resolvedActiveResumeId = resolveActiveResumeId(
                req != null ? req.getActiveResumeId() : null,
                base.getActiveResumeId()
        );

        String normalizedHomeCity = normalizeHomeCity(
                req != null && req.getHomeCity() != null ? req.getHomeCity() : base.getHomeCity());
        List<String> sanitizedDistricts = isNationwideCity(normalizedHomeCity)
                ? new ArrayList<>()
                : splitAndCleanTagList(req != null && req.getPreferredDistricts() != null
                        ? req.getPreferredDistricts() : base.getPreferredDistricts());

        return PreferenceProfileDto.builder()
                .id(base.getId())
                .presetMode(nonBlankOr(req != null ? req.getPresetMode() : null, base.getPresetMode(), "BALANCED"))
                .targetRoles(splitAndCleanTagList(req != null && req.getTargetRoles() != null ? req.getTargetRoles() : base.getTargetRoles()))
                .targetLevel(targetLevels.isEmpty() ? "" : targetLevels.get(0))
                .targetLevels(targetLevels)
                .coreSkills(splitAndCleanTagList(req != null && req.getCoreSkills() != null ? req.getCoreSkills() : base.getCoreSkills()))
                .bonusSkills(splitAndCleanTagList(req != null && req.getBonusSkills() != null ? req.getBonusSkills() : base.getBonusSkills()))
                .resumeText(req != null && req.getResumeText() != null ? req.getResumeText().trim() : (base.getResumeText() != null ? base.getResumeText() : ""))
                .expectedSalaryMinK(minK)
                .expectedSalaryMaxK(maxK)
                .hardFloorSalaryK(floorK)
                .homeCity(normalizedHomeCity)
                .preferredDistricts(sanitizedDistricts)
                .remotePreference(nonBlankOr(req != null ? req.getRemotePreference() : null, base.getRemotePreference(), "ANY"))
                .subjectiveRatio(subRatio)
                .dimensionStars(sanitizedStars)
                .weights(normalizedWeights)
                .hardVetoRules(req != null && req.getHardVetoRules() != null ? req.getHardVetoRules() : (base.getHardVetoRules() != null ? base.getHardVetoRules() : new HardVetoRules()))
                .unseenWarnDays(warnDays)
                .unseenDemoteDays(demoteDays)
                .syncWithBossConfig(syncFlag)
                .preferredIndustries(filterUnlimited(cleanStringList(req != null && req.getPreferredIndustries() != null ? req.getPreferredIndustries() : base.getPreferredIndustries())))
                .preferredScales(filterUnlimited(cleanStringList(req != null && req.getPreferredScales() != null ? req.getPreferredScales() : base.getPreferredScales())))
                .preferredStages(filterUnlimited(cleanStringList(req != null && req.getPreferredStages() != null ? req.getPreferredStages() : base.getPreferredStages())))
                .preferredDegrees(filterUnlimited(cleanStringList(req != null && req.getPreferredDegrees() != null ? req.getPreferredDegrees() : base.getPreferredDegrees())))
                .preferredExperiences(filterUnlimited(cleanStringList(req != null && req.getPreferredExperiences() != null ? req.getPreferredExperiences() : base.getPreferredExperiences())))
                .jobType(nonBlankOr(req != null ? req.getJobType() : null, base.getJobType(), "全职"))
                .filterDeadHr(req != null ? req.isFilterDeadHr() : base.isFilterDeadHr())
                .userDegree(req != null && req.getUserDegree() != null ? req.getUserDegree().trim() : (base.getUserDegree() != null ? base.getUserDegree() : ""))
                .excludeKeywords(splitAndCleanTagList(req != null && req.getExcludeKeywords() != null ? req.getExcludeKeywords() : base.getExcludeKeywords()))
                .activeResumeId(resolvedActiveResumeId)
                .greetingIntroduce(req != null && req.getGreetingIntroduce() != null ? req.getGreetingIntroduce().trim() : (base.getGreetingIntroduce() != null ? base.getGreetingIntroduce() : ""))
                .build();
    }

    private Map<String, Integer> sanitizeStars(Map<String, Integer> raw, Map<String, Integer> fallback) {
        Map<String, Integer> def = fallback != null && !fallback.isEmpty()
                ? fallback : ScoringModels.defaultPresets().get(0).getStars();
        Map<String, Integer> res = new LinkedHashMap<>();
        int sum = 0;
        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            Integer v = raw != null ? raw.get(key) : null;
            int safe = v != null ? Math.max(0, Math.min(10, v)) : def.getOrDefault(key, 6);
            res.put(key, safe);
            sum += safe;
        }
        if (sum == 0) {
            return new LinkedHashMap<>(ScoringModels.defaultPresets().get(0).getStars());
        }
        return res;
    }

    /**
     * 计算偏好非权重输入项的 SHA-256 哈希。
     * 故意不包含 dimensionStars / weights / subjectiveRatio / presetMode / unseenDays。
     */
    public static String computeInputHash(PreferenceProfileDto dto) {
        try {
            Map<String, Object> canonical = new LinkedHashMap<>();
            canonical.put("targetRoles", splitAndCleanTagList(dto.getTargetRoles()));
            List<String> levels = dto.getTargetLevels() != null && !dto.getTargetLevels().isEmpty()
                    ? cleanStringList(dto.getTargetLevels())
                    : (dto.getTargetLevel() != null && !dto.getTargetLevel().isBlank()
                            ? parseTargetLevelsField(dto.getTargetLevel())
                            : Collections.emptyList());
            canonical.put("targetLevels", levels);
            canonical.put("coreSkills", splitAndCleanTagList(dto.getCoreSkills()));
            canonical.put("bonusSkills", splitAndCleanTagList(dto.getBonusSkills()));
            canonical.put("resumeText", dto.getResumeText() != null ? dto.getResumeText().trim() : "");
            canonical.put("expectedSalaryMinK", dto.getExpectedSalaryMinK());
            canonical.put("expectedSalaryMaxK", dto.getExpectedSalaryMaxK());
            canonical.put("hardFloorSalaryK", dto.getHardFloorSalaryK());
            canonical.put("homeCity", dto.getHomeCity() != null ? dto.getHomeCity().trim() : "");
            canonical.put("preferredDistricts", splitAndCleanTagList(dto.getPreferredDistricts()));
            canonical.put("remotePreference", dto.getRemotePreference() != null ? dto.getRemotePreference() : "ANY");
            canonical.put("preferredIndustries", filterUnlimited(cleanStringList(dto.getPreferredIndustries())));
            canonical.put("preferredScales", filterUnlimited(cleanStringList(dto.getPreferredScales())));
            canonical.put("preferredStages", filterUnlimited(cleanStringList(dto.getPreferredStages())));
            canonical.put("preferredDegrees", filterUnlimited(cleanStringList(dto.getPreferredDegrees())));
            canonical.put("preferredExperiences", filterUnlimited(cleanStringList(dto.getPreferredExperiences())));
            canonical.put("jobType", dto.getJobType() != null ? dto.getJobType().trim() : "全职");
            canonical.put("filterDeadHr", dto.isFilterDeadHr());
            canonical.put("userDegree", dto.getUserDegree() != null ? dto.getUserDegree().trim() : "");
            canonical.put("excludeKeywords", splitAndCleanTagList(dto.getExcludeKeywords()));
            HardVetoRules v = dto.getHardVetoRules() != null ? dto.getHardVetoRules() : new HardVetoRules();
            canonical.put("vetoBlacklist", v.isVetoBlacklist());
            canonical.put("vetoOutsource", v.isVetoOutsource());
            canonical.put("vetoHeadhunter", v.isVetoHeadhunter());
            canonical.put("vetoBelowFloorSalary", v.isVetoBelowFloorSalary());
            canonical.put("vetoSingleRest", v.isVetoSingleRest());
            canonical.put("vetoDegreeMismatch", v.isVetoDegreeMismatch());
            canonical.put("unseenDemoteDays", dto.getUnseenDemoteDays() != null ? dto.getUnseenDemoteDays() : 14);

            String json = MAPPER.writeValueAsString(canonical);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(json.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return String.valueOf(Objects.hash(dto.getTargetRoles(), dto.getCoreSkills(), dto.getExpectedSalaryMinK(), dto.getExpectedSalaryMaxK(), dto.getHomeCity()));
        }
    }

    private void applyDtoToEntity(PreferenceProfileDto dto, UserPreferenceProfileEntity entity) {
        entity.setPresetMode(dto.getPresetMode());
        entity.setProfileInputHash(dto.getProfileInputHash());
        entity.setTargetRolesJson(toJson(dto.getTargetRoles()));
        entity.setTargetLevel(toJson(dto.getTargetLevels()));
        entity.setCoreSkillsJson(toJson(dto.getCoreSkills()));
        entity.setBonusSkillsJson(toJson(dto.getBonusSkills()));
        entity.setResumeText(dto.getResumeText());
        entity.setExpectedSalaryMinK(dto.getExpectedSalaryMinK());
        entity.setExpectedSalaryMaxK(dto.getExpectedSalaryMaxK());
        entity.setHardFloorSalaryK(dto.getHardFloorSalaryK());
        entity.setHomeCity(dto.getHomeCity());
        entity.setPreferredDistrictsJson(toJson(dto.getPreferredDistricts()));
        entity.setRemotePreference(dto.getRemotePreference());
        entity.setSubjectiveRatio(dto.getSubjectiveRatio());
        entity.setDimensionStarsJson(toJson(dto.getDimensionStars()));
        entity.setWeightsJson(toJson(dto.getWeights()));
        entity.setHardVetoRulesJson(toJson(dto.getHardVetoRules()));
        entity.setUnseenWarnDays(dto.getUnseenWarnDays());
        entity.setUnseenDemoteDays(dto.getUnseenDemoteDays());
        entity.setSyncWithBossConfig(dto.isSyncWithBossConfig() ? 1 : 0);
        entity.setPreferredIndustriesJson(toJson(dto.getPreferredIndustries()));
        entity.setPreferredScalesJson(toJson(dto.getPreferredScales()));
        entity.setPreferredStagesJson(toJson(dto.getPreferredStages()));
        entity.setPreferredDegreesJson(toJson(dto.getPreferredDegrees()));
        entity.setPreferredExperiencesJson(toJson(dto.getPreferredExperiences()));
        entity.setJobType(dto.getJobType());
        entity.setFilterDeadHr(dto.isFilterDeadHr() ? 1 : 0);
        entity.setUserDegree(dto.getUserDegree());
        entity.setExcludeKeywordsJson(toJson(dto.getExcludeKeywords()));
        entity.setActiveResumeId(dto.getActiveResumeId());
        entity.setGreetingIntroduce(dto.getGreetingIntroduce());
    }

    public PreferenceProfileDto toDto(UserPreferenceProfileEntity entity) {
        Map<String, Integer> stars = fromJsonIntMap(entity.getDimensionStarsJson());
        Map<String, Double> weights;
        if (!stars.isEmpty()) {
            stars = sanitizeStars(stars, ScoringModels.defaultPresets().get(0).getStars());
            weights = ScoringModels.starsToWeights(stars);
        } else {
            weights = ScoringAggregator.normalizeWeights(fromJsonMap(entity.getWeightsJson()));
            stars = ScoringModels.weightsToStars(weights);
        }

        List<String> targetLevels = parseTargetLevelsField(entity.getTargetLevel());
        HardVetoRules veto = fromJsonVeto(entity.getHardVetoRulesJson());

        return PreferenceProfileDto.builder()
                .id(entity.getId())
                .presetMode(nonBlankOr(entity.getPresetMode(), "BALANCED", "BALANCED"))
                .profileInputHash(entity.getProfileInputHash())
                .scoringRevision(entity.getScoringRevision())
                .targetRoles(fromJsonList(entity.getTargetRolesJson()))
                .targetLevel(targetLevels.isEmpty() ? "" : targetLevels.get(0))
                .targetLevels(targetLevels)
                .coreSkills(fromJsonList(entity.getCoreSkillsJson()))
                .bonusSkills(fromJsonList(entity.getBonusSkillsJson()))
                .resumeText(entity.getResumeText() != null ? entity.getResumeText() : "")
                .expectedSalaryMinK(entity.getExpectedSalaryMinK() != null && entity.getExpectedSalaryMinK() > 0 ? entity.getExpectedSalaryMinK() : null)
                .expectedSalaryMaxK(entity.getExpectedSalaryMaxK() != null && entity.getExpectedSalaryMaxK() > 0 ? entity.getExpectedSalaryMaxK() : null)
                .hardFloorSalaryK(entity.getHardFloorSalaryK() != null && entity.getHardFloorSalaryK() > 0 ? entity.getHardFloorSalaryK() : null)
                .homeCity(entity.getHomeCity() != null ? entity.getHomeCity() : "")
                .preferredDistricts(fromJsonList(entity.getPreferredDistrictsJson()))
                .remotePreference(nonBlankOr(entity.getRemotePreference(), "ANY", "ANY"))
                .subjectiveRatio(ScoringAggregator.computeSubjectiveRatio(weights))
                .dimensionStars(stars)
                .weights(weights)
                .hardVetoRules(veto)
                .unseenWarnDays(entity.getUnseenWarnDays() != null ? entity.getUnseenWarnDays() : 7)
                .unseenDemoteDays(entity.getUnseenDemoteDays() != null ? entity.getUnseenDemoteDays() : 14)
                .syncWithBossConfig(entity.getSyncWithBossConfig() == null || entity.getSyncWithBossConfig() == 1)
                .preferredIndustries(fromJsonList(entity.getPreferredIndustriesJson()))
                .preferredScales(fromJsonList(entity.getPreferredScalesJson()))
                .preferredStages(fromJsonList(entity.getPreferredStagesJson()))
                .preferredDegrees(fromJsonList(entity.getPreferredDegreesJson()))
                .preferredExperiences(fromJsonList(entity.getPreferredExperiencesJson()))
                .jobType(nonBlankOr(entity.getJobType(), "全职", "全职"))
                .filterDeadHr(entity.getFilterDeadHr() == null || entity.getFilterDeadHr() == 1)
                .userDegree(entity.getUserDegree() != null ? entity.getUserDegree() : "")
                .excludeKeywords(fromJsonList(entity.getExcludeKeywordsJson()))
                .activeResumeId(entity.getActiveResumeId())
                .greetingIntroduce(entity.getGreetingIntroduce() != null ? entity.getGreetingIntroduce() : "")
                .updatedAt(entity.getUpdatedAt())
                .build();
    }

    private Long resolveActiveResumeId(Long requestedId, Long existingId) {
        Long candidate = requestedId != null ? requestedId : existingId;
        if (candidate == null || candidate <= 0) {
            return null;
        }
        if (userResumeMapper != null && userResumeMapper.selectById(candidate) == null) {
            return null;
        }
        return candidate;
    }

    private void syncActiveResumeSelection(Long activeResumeId) {
        if (userResumeMapper == null || activeResumeId == null) {
            return;
        }
        try {
            userResumeMapper.update(null, new UpdateWrapper<UserResumeEntity>()
                    .ne("id", activeResumeId)
                    .eq("is_active", 1)
                    .set("is_active", 0));
            userResumeMapper.update(null, new UpdateWrapper<UserResumeEntity>()
                    .eq("id", activeResumeId)
                    .set("is_active", 1));
        } catch (Exception e) {
            log.debug("同步激活简历状态失败: {}", e.getMessage());
        }
    }

    private static List<String> parseTargetLevelsField(String raw) {
        if (raw == null || raw.isBlank()) return new ArrayList<>();
        String s = raw.trim();
        if (s.startsWith("[")) {
            return cleanStringList(fromJsonList(s));
        }
        return cleanStringList(Arrays.asList(s.split("[,，]")));
    }

    private static List<String> extractSkillsFromText(String introduce, List<String> keywords) {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        if (keywords != null) {
            for (String kw : keywords) {
                if (kw != null && !kw.isBlank()) found.add(kw.trim());
            }
        }
        if (introduce != null && !introduce.isBlank()) {
            // T-20：统一复用当前生效的跨行业技能词库（含用户自定义、别名微调与停用状态）
            for (String skill : CrossIndustrySkillCatalog.extractSkillsFromText(introduce, 24)) {
                found.add(skill);
            }
        }
        return new ArrayList<>(found).subList(0, Math.min(found.size(), 12));
    }

    private static List<String> parseFlexibleList(String raw) {
        if (raw == null || raw.isBlank()) return new ArrayList<>();
        String s = raw.trim();
        try {
            if (s.startsWith("[") && s.contains("\"")) {
                List<String> parsed = MAPPER.readValue(s, new TypeReference<>() {});
                return cleanStringList(parsed);
            }
        } catch (Exception ignore) {}
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        s = s.replace('，', ',');
        List<String> res = new ArrayList<>();
        for (String part : s.split(",")) {
            String t = part.replace("\"", "").trim();
            if (!t.isEmpty()) res.add(t);
        }
        return cleanStringList(res);
    }

    private static List<String> filterUnlimited(List<String> list) {
        if (list == null) return new ArrayList<>();
        List<String> res = new ArrayList<>();
        for (String item : list) {
            if (item != null && !item.isBlank() && !"不限".equals(item.trim()) && !"0".equals(item.trim())) {
                res.add(item.trim());
            }
        }
        return res;
    }

    private static Integer normalizeToK(Integer val) {
        if (val == null || val <= 0) return null;
        return val >= 1000 ? val / 1000 : val;
    }

    /**
     * 自由文本标签 / 关键词统一清洗：
     * 1. 按安全分隔符（中英文逗号、顿号、中英文分号、换行）拆分，保留词内空格与 / + # . - 等语义符号；
     * 2. 清理控制字符与首尾空白；
     * 3. 忽略英文大小写去重并保留首次出现的写法，避免重复计分或重复扣分。
     */
    public static List<String> splitAndCleanTagList(List<String> list) {
        if (list == null || list.isEmpty()) return new ArrayList<>();
        Map<String, String> dedup = new LinkedHashMap<>();
        for (String item : list) {
            if (item == null || item.isBlank()) continue;
            for (String part : TAG_SPLIT_PATTERN.split(item)) {
                String clean = TAG_CONTROL_CHARS.matcher(part).replaceAll("").trim();
                if (clean.isEmpty()) continue;
                dedup.putIfAbsent(clean.toLowerCase(Locale.ROOT), clean);
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private static List<String> cleanStringList(List<String> list) {
        if (list == null) return new ArrayList<>();
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String item : list) {
            if (item != null && !item.trim().isEmpty()) {
                set.add(item.trim());
            }
        }
        return new ArrayList<>(set);
    }

    private static String nonBlankOr(String primary, String secondary, String fallback) {
        if (primary != null && !primary.isBlank()) return primary.trim();
        if (secondary != null && !secondary.isBlank()) return secondary.trim();
        return fallback;
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> fromJsonList(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private static Map<String, Double> fromJsonMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static Map<String, Integer> fromJsonIntMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static HardVetoRules fromJsonVeto(String json) {
        if (json == null || json.isBlank()) return new HardVetoRules();
        try {
            return MAPPER.readValue(json, HardVetoRules.class);
        } catch (Exception e) {
            return new HardVetoRules();
        }
    }
}
