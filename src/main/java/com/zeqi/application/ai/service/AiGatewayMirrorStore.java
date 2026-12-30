package com.zeqi.application.ai.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.ai.AiRoutingModels.AiProtocol;
import com.zeqi.application.ai.AiRoutingModels.ProxyMode;
import com.zeqi.application.ai.entity.AiProviderProfileEntity;
import com.zeqi.application.ai.entity.AiSceneRouteEntity;
import com.zeqi.application.ai.mapper.AiProviderProfileMapper;
import com.zeqi.application.ai.mapper.AiSceneRouteMapper;
import com.zeqi.application.entity.ConfigEntity;
import com.zeqi.application.mapper.ConfigMapper;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.net.URI;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * T-31 底层单向镜像与原子事务存储层。
 * <p>
 * 架构红线：本类仅依赖 Mapper 与 {@link PlatformTransactionManager}，严禁依赖任何上层 Service
 * （如 {@code ConfigService} / {@code AiService} / {@code AiRouteResolverService}），
 * 从根上杜绝双向同步引入的 Spring 循环依赖与递归写入。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
@RequiredArgsConstructor
public class AiGatewayMirrorStore {

    public static final String KEY_BASE_URL = "BASE_URL";
    public static final String KEY_API_KEY = "API_KEY";
    public static final String KEY_MODEL = "MODEL";
    public static final String KEY_AI_PROXY = "AI_PROXY";
    public static final String KEY_AI_REASONING_EFFORT = "AI_REASONING_EFFORT";
    public static final String KEY_MIGRATED_V1 = "AI_POOL_MIGRATED_V1";
    public static final String PRIMARY_MIGRATED_ID = "primary";

    private static final DateTimeFormatter ISO_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ConfigMapper configMapper;
    private final AiProviderProfileMapper providerMapper;
    private final AiSceneRouteMapper routeMapper;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public record DeleteProviderOutcome(
            String deletedId,
            String newPrimaryId,
            List<String> resetSceneKeys
    ) {}

    public void setTransactionManagerForTesting(PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    @PostConstruct
    public void ensureLegacyMigratedIfNeeded() {
        try {
            if ("1".equals(safeTrim(readConfigValue(KEY_MIGRATED_V1)))) {
                return;
            }
            ScoringWriteLock.executeInWriteTransaction(
                    transactionManager,
                    this::lockMirrorWrites,
                    () -> {
                        if ("1".equals(safeTrim(readConfigValue(KEY_MIGRATED_V1)))) {
                            return null;
                        }
                        List<AiProviderProfileEntity> existing = providerMapper.selectList(null);
                        if (existing == null || existing.isEmpty()) {
                            String baseUrl = safeTrim(readConfigValue(KEY_BASE_URL));
                            String apiKey = safeTrim(readConfigValue(KEY_API_KEY));
                            String model = safeTrim(readConfigValue(KEY_MODEL));
                            String effort = normalizeEffortValue(readConfigValue(KEY_AI_REASONING_EFFORT));
                            if (!baseUrl.isEmpty() || !apiKey.isEmpty() || !model.isEmpty()) {
                                AiProviderProfileEntity migrated = buildMigratedPrimary(baseUrl, apiKey, model, effort);
                                providerMapper.insert(migrated);
                                log.info("T-31 存量 AI 配置已无损迁移为模型池默认主力: id={}, name={}, protocol={}",
                                        migrated.getId(), migrated.getName(), migrated.getProtocol());
                            }
                        }
                        upsertConfigInTx(KEY_MIGRATED_V1, "1", "T-31 模型池一次性迁移标记");
                        return null;
                    }
            );
        } catch (Exception e) {
            log.warn("T-31 首次存量 AI 配置迁移跳过（不影响启动）: {}", e.getMessage());
        }
    }

    /**
     * 供 ConfigService 在已开启的 ScoringWriteLock 写事务内单向调用，
     * 将旧接口写入的 BASE_URL / API_KEY / MODEL / AI_REASONING_EFFORT 反向同步至模型池当前主力行。
     * 严禁在此处开启 REQUIRES_NEW 事务，以免与外层 SQLite 写事务互锁。
     */
    public void syncPrimaryFromLegacyConfigInCurrentTx(Map<String, String> changedKeys) {
        if (changedKeys == null || changedKeys.isEmpty()) return;
        boolean touchesGateway = changedKeys.containsKey(KEY_BASE_URL)
                || changedKeys.containsKey(KEY_API_KEY)
                || changedKeys.containsKey(KEY_MODEL)
                || changedKeys.containsKey(KEY_AI_REASONING_EFFORT);
        if (!touchesGateway) return;

        String baseUrl = safeTrim(readConfigValue(KEY_BASE_URL));
        String apiKey = safeTrim(readConfigValue(KEY_API_KEY));
        String model = safeTrim(readConfigValue(KEY_MODEL));
        String effort = normalizeEffortValue(readConfigValue(KEY_AI_REASONING_EFFORT));

        AiProviderProfileEntity primary = findPrimaryProvider();
        String now = nowIso();
        if (primary != null) {
            if (changedKeys.containsKey(KEY_BASE_URL)) {
                if (!sameGatewayOrigin(primary.getBaseUrl(), baseUrl)) {
                    primary.setExtraParamsJson(stripCustomHeadersFromExtraJson(primary.getExtraParamsJson()));
                }
                primary.setBaseUrl(baseUrl);
            }
            if (changedKeys.containsKey(KEY_API_KEY)) {
                primary.setApiKey(apiKey);
            }
            if (changedKeys.containsKey(KEY_MODEL)) {
                primary.setDefaultModel(model);
            }
            if (changedKeys.containsKey(KEY_AI_REASONING_EFFORT)) {
                primary.setReasoningEffort(effort);
            }
            primary.setVersion((primary.getVersion() != null ? primary.getVersion() : 1) + 1);
            primary.setUpdatedAt(now);
            providerMapper.updateById(primary);
            upsertConfigInTx(KEY_MIGRATED_V1, "1", "T-31 模型池一次性迁移标记");
            return;
        }

        // 池为空且外部通过旧接口首次配置网关时，自动创建默认主力行
        if (!baseUrl.isEmpty() || !apiKey.isEmpty() || !model.isEmpty()) {
            List<AiProviderProfileEntity> all = providerMapper.selectList(null);
            if (all == null || all.isEmpty()) {
                AiProviderProfileEntity created = buildMigratedPrimary(baseUrl, apiKey, model, effort);
                providerMapper.insert(created);
                upsertConfigInTx(KEY_MIGRATED_V1, "1", "T-31 模型池一次性迁移标记");
            }
        }
    }

    public List<AiProviderProfileEntity> listAllProviders() {
        List<AiProviderProfileEntity> list = providerMapper.selectList(
                new LambdaQueryWrapper<AiProviderProfileEntity>()
                        .orderByDesc(AiProviderProfileEntity::getIsPrimary)
                        .orderByAsc(AiProviderProfileEntity::getSortOrder)
                        .orderByAsc(AiProviderProfileEntity::getCreatedAt)
        );
        return list != null ? list : List.of();
    }

    public AiProviderProfileEntity findProviderById(String id) {
        if (id == null || id.isBlank()) return null;
        return providerMapper.selectById(id.trim());
    }

    public AiProviderProfileEntity findPrimaryProvider() {
        return providerMapper.selectOne(
                new LambdaQueryWrapper<AiProviderProfileEntity>()
                        .eq(AiProviderProfileEntity::getIsPrimary, 1)
                        .last("LIMIT 1")
        );
    }

    public List<AiSceneRouteEntity> listAllRoutes() {
        List<AiSceneRouteEntity> list = routeMapper.selectList(null);
        return list != null ? list : List.of();
    }

    public AiSceneRouteEntity findRouteBySceneKey(String sceneKey) {
        if (sceneKey == null || sceneKey.isBlank()) return null;
        return routeMapper.selectById(sceneKey.trim());
    }

    public AiProviderProfileEntity saveProviderAndMirror(
            AiProviderProfileEntity entity,
            boolean isNew,
            boolean makePrimary,
            Integer expectedVersion
    ) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockMirrorWrites,
                () -> {
                    String now = nowIso();
                    List<AiProviderProfileEntity> all = providerMapper.selectList(null);
                    boolean poolEmpty = (all == null || all.isEmpty());
                    if (isNew) {
                        boolean effectivePrimary = makePrimary || poolEmpty;
                        if (effectivePrimary) {
                            clearOtherPrimaryFlags(entity.getId(), now);
                        }
                        entity.setIsPrimary(effectivePrimary ? 1 : 0);
                        entity.setVersion(1);
                        entity.setCreatedAt(now);
                        entity.setUpdatedAt(now);
                        if (entity.getSortOrder() == null) {
                            entity.setSortOrder(all != null ? all.size() : 0);
                        }
                        providerMapper.insert(entity);
                        upsertConfigInTx(KEY_MIGRATED_V1, "1", "T-31 模型池一次性迁移标记");
                        if (effectivePrimary) {
                            if (Integer.valueOf(1).equals(entity.getEnabled())) {
                                mirrorPrimaryToLegacyConfigInTx(entity);
                            } else {
                                clearLegacyGatewayConfigInTx("主力模型已停用");
                            }
                        }
                        return providerMapper.selectById(entity.getId());
                    }

                    AiProviderProfileEntity current = providerMapper.selectById(entity.getId());
                    if (current == null) {
                        throw new IllegalArgumentException("未找到指定的模型渠道凭证: " + entity.getId());
                    }
                    int currentVer = current.getVersion() != null ? current.getVersion() : 1;
                    if (expectedVersion != null && expectedVersion != currentVer) {
                        throw new IllegalStateException("该模型渠道配置已被其他窗口修改，请刷新页面后重试");
                    }
                    boolean wasPrimary = Integer.valueOf(1).equals(current.getIsPrimary());
                    boolean effectivePrimary = makePrimary || wasPrimary;
                    if (effectivePrimary && !wasPrimary) {
                        clearOtherPrimaryFlags(entity.getId(), now);
                    }
                    entity.setIsPrimary(effectivePrimary ? 1 : 0);
                    int nextVer = currentVer + 1;
                    entity.setVersion(nextVer);
                    entity.setCreatedAt(current.getCreatedAt() != null ? current.getCreatedAt() : now);
                    entity.setUpdatedAt(now);
                    if (expectedVersion != null) {
                        int updated = providerMapper.update(null, buildProviderUpdateWrapper(entity)
                                .eq("id", entity.getId())
                                .eq("version", expectedVersion));
                        if (updated <= 0) {
                            throw new IllegalStateException("该模型渠道配置已被其他窗口修改，请刷新页面后重试");
                        }
                    } else {
                        providerMapper.update(null, buildProviderUpdateWrapper(entity)
                                .eq("id", entity.getId()));
                    }

                    upsertConfigInTx(KEY_MIGRATED_V1, "1", "T-31 模型池一次性迁移标记");
                    if (effectivePrimary) {
                        if (Integer.valueOf(1).equals(entity.getEnabled())) {
                            mirrorPrimaryToLegacyConfigInTx(entity);
                        } else {
                            clearLegacyGatewayConfigInTx("主力模型已停用");
                        }
                    }
                    return providerMapper.selectById(entity.getId());
                }
        );
    }

    public AiProviderProfileEntity setPrimaryAndMirror(String providerId) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockMirrorWrites,
                () -> {
                    AiProviderProfileEntity target = providerMapper.selectById(providerId);
                    if (target == null) {
                        throw new IllegalArgumentException("未找到指定的模型渠道凭证");
                    }
                    String now = nowIso();
                    clearOtherPrimaryFlags(providerId, now);
                    target.setIsPrimary(1);
                    target.setEnabled(1);
                    target.setVersion((target.getVersion() != null ? target.getVersion() : 1) + 1);
                    target.setUpdatedAt(now);
                    providerMapper.updateById(target);
                    upsertConfigInTx(KEY_MIGRATED_V1, "1", "T-31 模型池一次性迁移标记");
                    mirrorPrimaryToLegacyConfigInTx(target);
                    return target;
                }
        );
    }

    public AiProviderProfileEntity toggleProvider(
            String providerId,
            Boolean enabled,
            Boolean allowAsFallback,
            Integer expectedVersion
    ) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockMirrorWrites,
                () -> {
                    AiProviderProfileEntity current = providerMapper.selectById(providerId);
                    if (current == null) {
                        throw new IllegalArgumentException("未找到指定的模型渠道凭证");
                    }
                    int curVer = current.getVersion() != null ? current.getVersion() : 1;
                    if (expectedVersion != null && expectedVersion != curVer) {
                        throw new IllegalStateException("该模型渠道配置已被其他窗口修改，请刷新页面后重试");
                    }
                    if (enabled != null) {
                        current.setEnabled(enabled ? 1 : 0);
                    }
                    if (allowAsFallback != null) {
                        current.setAllowAsFallback(allowAsFallback ? 1 : 0);
                    }
                    current.setVersion(curVer + 1);
                    current.setUpdatedAt(nowIso());
                    if (expectedVersion != null) {
                        int updated = providerMapper.update(current, new UpdateWrapper<AiProviderProfileEntity>()
                                .eq("id", providerId)
                                .eq("version", expectedVersion));
                        if (updated <= 0) {
                            throw new IllegalStateException("该模型渠道配置已被其他窗口修改，请刷新页面后重试");
                        }
                    } else {
                        providerMapper.updateById(current);
                    }
                    AiProviderProfileEntity updatedEntity = providerMapper.selectById(providerId);
                    if (updatedEntity != null && enabled != null && Integer.valueOf(1).equals(updatedEntity.getIsPrimary())) {
                        if (Integer.valueOf(1).equals(updatedEntity.getEnabled())) {
                            mirrorPrimaryToLegacyConfigInTx(updatedEntity);
                        } else {
                            clearLegacyGatewayConfigInTx("主力模型已停用");
                        }
                    }
                    return updatedEntity;
                }
        );
    }

    public DeleteProviderOutcome deleteProviderAndCleanup(String providerId) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockMirrorWrites,
                () -> {
                    AiProviderProfileEntity target = providerMapper.selectById(providerId);
                    if (target == null) {
                        throw new IllegalArgumentException("未找到指定的模型渠道凭证");
                    }
                    boolean wasPrimary = Integer.valueOf(1).equals(target.getIsPrimary());
                    String now = nowIso();

                    // 1. 删除凭证行
                    providerMapper.deleteById(providerId);

                    // 2. 同事务清理所有场景引用，防止悬空外键
                    List<String> resetScenes = new ArrayList<>();
                    List<AiSceneRouteEntity> routes = routeMapper.selectList(null);
                    if (routes != null) {
                        for (AiSceneRouteEntity route : routes) {
                            boolean dirty = false;
                            if (providerId.equals(route.getProviderId())) {
                                route.setProviderId(null);
                                route.setModelOverride(null);
                                dirty = true;
                            }
                            if (providerId.equals(route.getFallbackProviderId())) {
                                route.setFallbackMode("OFF");
                                route.setFallbackProviderId(null);
                                route.setFallbackModelOverride(null);
                                dirty = true;
                            }
                            if (dirty) {
                                route.setUpdatedAt(now);
                                routeMapper.update(null, buildRouteUpdateWrapper(route)
                                        .eq("scene_key", route.getSceneKey()));
                                resetScenes.add(route.getSceneKey());
                            }
                        }
                    }

                    // 3. 若删除的是主力凭证：有剩余则自动接任，彻底清空则置空旧 config 且保留迁移标记防重启回迁
                    String newPrimaryId = null;
                    if (wasPrimary) {
                        List<AiProviderProfileEntity> remaining = providerMapper.selectList(
                                new LambdaQueryWrapper<AiProviderProfileEntity>()
                                        .orderByDesc(AiProviderProfileEntity::getEnabled)
                                        .orderByAsc(AiProviderProfileEntity::getSortOrder)
                                        .orderByAsc(AiProviderProfileEntity::getCreatedAt)
                        );
                        if (remaining != null && !remaining.isEmpty()) {
                            AiProviderProfileEntity next = remaining.get(0);
                            next.setIsPrimary(1);
                            next.setVersion((next.getVersion() != null ? next.getVersion() : 1) + 1);
                            next.setUpdatedAt(now);
                            providerMapper.updateById(next);
                            newPrimaryId = next.getId();
                            if (Integer.valueOf(1).equals(next.getEnabled())) {
                                mirrorPrimaryToLegacyConfigInTx(next);
                            } else {
                                clearLegacyGatewayConfigInTx("剩余接任主力模型处于停用状态");
                            }
                        } else {
                            clearLegacyGatewayConfigInTx("模型池已清空");
                        }
                    }
                    upsertConfigInTx(KEY_MIGRATED_V1, "1", "T-31 模型池一次性迁移标记");
                    return new DeleteProviderOutcome(providerId, newPrimaryId, resetScenes);
                }
        );
    }

    public void updateProbeMetadata(
            String providerId,
            String testStatus,
            String testMessage,
            Integer latencyMs,
            List<String> cachedModels,
            String mergedCapabilitiesJson
    ) {
        if (providerId == null || providerId.isBlank()) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockMirrorWrites,
                () -> {
                    AiProviderProfileEntity current = providerMapper.selectById(providerId);
                    if (current == null) return null;
                    String now = nowIso();
                    if (testStatus != null) {
                        current.setLastTestStatus(testStatus);
                        current.setLastTestMessage(testMessage != null ? truncate(testMessage, 240) : "");
                        current.setLastTestLatencyMs(latencyMs);
                        current.setLastTestedAt(now);
                    }
                    if (cachedModels != null) {
                        current.setCachedModelsJson(writeJsonQuietly(cachedModels, "[]"));
                    }
                    if (mergedCapabilitiesJson != null && !mergedCapabilitiesJson.isBlank()) {
                        current.setCapabilitiesJson(mergedCapabilitiesJson);
                    }
                    current.setUpdatedAt(now);
                    providerMapper.updateById(current);
                    return null;
                }
        );
    }

    public int saveSceneRoutes(List<AiSceneRouteEntity> entities) {
        if (entities == null || entities.isEmpty()) return 0;
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockMirrorWrites,
                () -> {
                    String now = nowIso();
                    int saved = 0;
                    for (AiSceneRouteEntity entity : entities) {
                        entity.setUpdatedAt(now);
                        AiSceneRouteEntity existing = routeMapper.selectById(entity.getSceneKey());
                        if (existing == null) {
                            routeMapper.insert(entity);
                        } else {
                            routeMapper.update(null, buildRouteUpdateWrapper(entity)
                                    .eq("scene_key", entity.getSceneKey()));
                        }
                        saved++;
                    }
                    return saved;
                }
        );
    }

    private static UpdateWrapper<AiProviderProfileEntity> buildProviderUpdateWrapper(AiProviderProfileEntity e) {
        return new UpdateWrapper<AiProviderProfileEntity>()
                .set("name", e.getName())
                .set("protocol", e.getProtocol())
                .set("base_url", e.getBaseUrl())
                .set("api_key", e.getApiKey())
                .set("default_model", e.getDefaultModel())
                .set("cached_models_json", e.getCachedModelsJson())
                .set("proxy_mode", e.getProxyMode())
                .set("proxy_url", e.getProxyUrl())
                .set("reasoning_effort", e.getReasoningEffort())
                .set("capabilities_json", e.getCapabilitiesJson())
                .set("extra_params_json", e.getExtraParamsJson())
                .set("input_price_per_1m", e.getInputPricePer1m())
                .set("output_price_per_1m", e.getOutputPricePer1m())
                .set("currency", e.getCurrency())
                .set("is_primary", e.getIsPrimary())
                .set("allow_as_fallback", e.getAllowAsFallback())
                .set("enabled", e.getEnabled())
                .set("sort_order", e.getSortOrder())
                .set("version", e.getVersion())
                .set("last_test_status", e.getLastTestStatus())
                .set("last_test_message", e.getLastTestMessage())
                .set("last_test_latency_ms", e.getLastTestLatencyMs())
                .set("last_tested_at", e.getLastTestedAt())
                .set("updated_at", e.getUpdatedAt());
    }

    private static UpdateWrapper<AiSceneRouteEntity> buildRouteUpdateWrapper(AiSceneRouteEntity r) {
        return new UpdateWrapper<AiSceneRouteEntity>()
                .set("provider_id", r.getProviderId())
                .set("model_override", r.getModelOverride())
                .set("reasoning_effort_override", r.getReasoningEffortOverride())
                .set("fallback_mode", r.getFallbackMode())
                .set("fallback_provider_id", r.getFallbackProviderId())
                .set("fallback_model_override", r.getFallbackModelOverride())
                .set("max_tokens_budget", r.getMaxTokensBudget())
                .set("updated_at", r.getUpdatedAt());
    }

    private void lockMirrorWrites() {
        configMapper.update(null, new UpdateWrapper<ConfigEntity>().setSql("id = id").apply("1 = 0"));
    }

    private void clearOtherPrimaryFlags(String keepId, String now) {
        UpdateWrapper<AiProviderProfileEntity> uw = new UpdateWrapper<AiProviderProfileEntity>()
                .eq("is_primary", 1)
                .set("is_primary", 0)
                .set("updated_at", now);
        if (keepId != null && !keepId.isBlank()) {
            uw.ne("id", keepId);
        }
        providerMapper.update(null, uw);
    }

    private void mirrorPrimaryToLegacyConfigInTx(AiProviderProfileEntity primary) {
        if (primary == null) return;
        upsertConfigInTx(KEY_BASE_URL, safeTrim(primary.getBaseUrl()), "由 T-31 主力模型同步");
        upsertConfigInTx(KEY_API_KEY, safeTrim(primary.getApiKey()), "由 T-31 主力模型同步");
        upsertConfigInTx(KEY_MODEL, safeTrim(primary.getDefaultModel()), "由 T-31 主力模型同步");
        upsertConfigInTx(KEY_AI_REASONING_EFFORT, normalizeEffortValue(primary.getReasoningEffort()), "由 T-31 主力模型同步");
    }

    private void clearLegacyGatewayConfigInTx(String reason) {
        upsertConfigInTx(KEY_BASE_URL, "", reason);
        upsertConfigInTx(KEY_API_KEY, "", reason);
        upsertConfigInTx(KEY_MODEL, "", reason);
    }

    private String readConfigValue(String key) {
        ConfigEntity entity = configMapper.selectOne(
                new LambdaQueryWrapper<ConfigEntity>().eq(ConfigEntity::getConfigKey, key)
        );
        return entity != null ? entity.getConfigValue() : null;
    }

    private void upsertConfigInTx(String key, String value, String description) {
        ConfigEntity existing = configMapper.selectOne(
                new LambdaQueryWrapper<ConfigEntity>().eq(ConfigEntity::getConfigKey, key)
        );
        LocalDateTime now = LocalDateTime.now();
        if (existing != null) {
            existing.setConfigValue(value);
            existing.setUpdatedAt(now);
            configMapper.updateById(existing);
            return;
        }
        ConfigEntity created = new ConfigEntity();
        created.setConfigKey(key);
        created.setConfigValue(value);
        created.setConfigType("string");
        created.setCategory("ai");
        created.setDescription(description);
        created.setCreatedAt(now);
        created.setUpdatedAt(now);
        configMapper.insert(created);
    }

    private static AiProviderProfileEntity buildMigratedPrimary(
            String baseUrl,
            String apiKey,
            String model,
            String reasoningEffort
    ) {
        String now = nowIso();
        boolean ollama = looksLikeOllama(baseUrl, apiKey);
        AiProviderProfileEntity entity = new AiProviderProfileEntity();
        entity.setId(PRIMARY_MIGRATED_ID);
        entity.setName(inferProviderName(baseUrl, ollama));
        entity.setProtocol(ollama ? AiProtocol.OLLAMA.name() : AiProtocol.OPENAI_COMPAT.name());
        entity.setBaseUrl(baseUrl);
        entity.setApiKey(apiKey);
        entity.setDefaultModel(model);
        entity.setCachedModelsJson(model.isEmpty() ? "[]" : writeJsonQuietly(List.of(model), "[]"));
        entity.setProxyMode(ollama ? ProxyMode.DIRECT.name() : ProxyMode.FOLLOW_GLOBAL.name());
        entity.setProxyUrl("");
        entity.setReasoningEffort(reasoningEffort);
        entity.setCapabilitiesJson(inferDefaultCapabilitiesJson(baseUrl, ollama));
        entity.setExtraParamsJson("{}");
        entity.setCurrency("CNY");
        entity.setIsPrimary(1);
        entity.setAllowAsFallback(0);
        entity.setEnabled(1);
        entity.setSortOrder(0);
        entity.setVersion(1);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }

    public static boolean looksLikeOllama(String baseUrl, String apiKey) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        String lower = baseUrl.trim().toLowerCase(Locale.ROOT);
        if (lower.contains(":11434")) return true;
        if (apiKey != null && "ollama".equalsIgnoreCase(apiKey.trim())) return true;
        return false;
    }

    public static String inferProviderName(String baseUrl, boolean ollama) {
        if (ollama) return "本地 Ollama";
        String host = extractHostLower(baseUrl);
        if (host.contains("deepseek.com")) return "DeepSeek";
        if (host.contains("aliyuncs.com")) return "阿里云百炼";
        if (host.contains("bigmodel.cn") || host.equals("api.z.ai") || host.endsWith(".z.ai")) return "智谱 GLM";
        if (host.contains("volces.com")) return "火山方舟豆包";
        if (host.contains("siliconflow.")) return "硅基流动";
        if (host.contains("openrouter.ai")) return "OpenRouter";
        if (host.equals("api.aimlapi.com")) return "AI/ML API";
        if (host.contains("generativelanguage.googleapis.com")) return "Gemini";
        if (host.contains("openai.com")) return "OpenAI";
        if (host.contains("hunyuan.cloud.tencent.com")) return "腾讯混元";
        if (host.contains("baidubce.com")) return "百度千帆";
        if (host.contains("moonshot.cn")) return "Kimi / Moonshot";
        return "默认主力模型";
    }

    public static String inferDefaultCapabilitiesJson(String baseUrl, boolean ollama) {
        Map<String, Object> caps = new LinkedHashMap<>();
        String host = extractHostLower(baseUrl);
        if (ollama) {
            caps.put("isFreeOrLocal", true);
            caps.put("supportsNativeSearch", false);
        } else if (host.contains("aliyuncs.com") || host.contains("bigmodel.cn") || host.contains("volces.com")
                || host.contains("hunyuan.cloud.tencent.com") || host.contains("baidubce.com")
                || host.contains("openrouter.ai")) {
            caps.put("supportsNativeSearch", true);
        } else if (host.contains("deepseek.com")) {
            caps.put("supportsNativeSearch", false);
        }
        return writeJsonQuietly(caps, "{}");
    }

    private static String extractHostLower(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "";
        try {
            String host = URI.create(rawUrl.trim()).getHost();
            return host != null ? host.toLowerCase(Locale.ROOT) : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean sameGatewayOrigin(String a, String b) {
        String oa = extractGatewayOrigin(a);
        String ob = extractGatewayOrigin(b);
        return !oa.isEmpty() && oa.equals(ob);
    }

    private static String extractGatewayOrigin(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "";
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isBlank()) return "";
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            int effectivePort = port >= 0 ? port : ("https".equals(lowerScheme) ? 443 : ("http".equals(lowerScheme) ? 80 : -1));
            return lowerScheme + "://" + host.toLowerCase(Locale.ROOT) + ":" + effectivePort;
        } catch (Exception ignored) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private static String stripCustomHeadersFromExtraJson(String rawExtraJson) {
        if (rawExtraJson == null || rawExtraJson.isBlank()) return "{}";
        try {
            Map<String, Object> extra = MAPPER.readValue(rawExtraJson, Map.class);
            if (extra == null || !extra.containsKey("customHeaders")) {
                return rawExtraJson;
            }
            Map<String, Object> copy = new LinkedHashMap<>(extra);
            copy.remove("customHeaders");
            return writeJsonQuietly(copy, "{}");
        } catch (Exception ignored) {
            return "{}";
        }
    }

    private static String normalizeEffortValue(String raw) {
        if (raw == null || raw.isBlank()) return "auto";
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String safeTrim(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String nowIso() {
        return LocalDateTime.now().format(ISO_FMT);
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) return s;
        return s.substring(0, maxLen) + "...";
    }

    private static String writeJsonQuietly(Object obj, String fallback) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
