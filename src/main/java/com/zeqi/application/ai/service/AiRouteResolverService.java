package com.zeqi.application.ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.ai.AiRoutingModels.*;
import com.zeqi.application.ai.entity.AiProviderProfileEntity;
import com.zeqi.application.ai.entity.AiSceneRouteEntity;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

/**
 * T-31 AI 模型池路由解析、三态密钥安全校验与全站判空统一入口。
 * <p>
 * 供现网 {@link AiService} 与未来 {@code v1.3.0} {@code LangChain4j} 运行时共同复用。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiRouteResolverService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final int MAX_CUSTOM_HEADERS = 20;
    private static final int MAX_CUSTOM_HEADER_NAME_LEN = 128;
    private static final int MAX_CUSTOM_HEADER_VALUE_LEN = 2048;
    /** RFC 7230 field-name (tchar+)，彻底禁止空格、冒号、中文与任何控制/CRLF 字符 */
    private static final Pattern HTTP_HEADER_NAME_PATTERN = Pattern.compile("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$");
    /** 协议保留头与鉴权头黑名单：禁止经自定义头覆盖，避免破坏 HTTP 协议帧或绕过三态密钥管理 */
    private static final Set<String> FORBIDDEN_CUSTOM_HEADERS = Set.of(
            "host",
            "content-length",
            "transfer-encoding",
            "connection",
            "upgrade",
            "expect",
            "te",
            "trailer",
            "keep-alive",
            "proxy-authorization",
            "proxy-connection",
            "content-type",
            "accept",
            "accept-encoding",
            "cookie",
            "authorization",
            "api-key"
    );

    private final AiGatewayMirrorStore mirrorStore;
    private final AiProviderHealthTracker healthTracker;

    /**
     * 供全站 14 处业务 Service 统一判空：优先使用模型池路由，单测未注入时兼容回退 ConfigService。
     */
    public static boolean isConfiguredOrLegacyFallback(
            AiRouteResolverService routeResolver,
            ConfigService configService,
            AiScene scene
    ) {
        if (routeResolver != null) {
            return routeResolver.isSceneConfigured(scene);
        }
        if (configService == null) return false;
        Map<String, String> gw = configService.getAiGatewaySettings();
        if (gw != null && !gw.isEmpty()) {
            return isConfiguredFromConfigMap(gw);
        }
        Map<String, String> fallback = new HashMap<>();
        fallback.put(AiGatewayMirrorStore.KEY_BASE_URL, configService.getConfigValue(AiGatewayMirrorStore.KEY_BASE_URL));
        fallback.put(AiGatewayMirrorStore.KEY_API_KEY, configService.getConfigValue(AiGatewayMirrorStore.KEY_API_KEY));
        fallback.put(AiGatewayMirrorStore.KEY_MODEL, configService.getConfigValue(AiGatewayMirrorStore.KEY_MODEL));
        return isConfiguredFromConfigMap(fallback);
    }

    public static boolean isAnyConfiguredOrLegacyFallback(
            AiRouteResolverService routeResolver,
            Map<String, String> allConfigs
    ) {
        if (routeResolver != null) {
            return routeResolver.isAnyConfigured();
        }
        return isConfiguredFromConfigMap(allConfigs);
    }

    private static boolean isConfiguredFromConfigMap(Map<String, String> cfg) {
        if (cfg == null || cfg.isEmpty()) return false;
        String baseUrl = safeTrim(cfg.get(AiGatewayMirrorStore.KEY_BASE_URL));
        String apiKey = safeTrim(cfg.get(AiGatewayMirrorStore.KEY_API_KEY));
        String model = safeTrim(cfg.get(AiGatewayMirrorStore.KEY_MODEL));
        if (baseUrl.isEmpty() || model.isEmpty()) return false;
        if (!apiKey.isEmpty()) return true;
        return isBlankKeyAllowedByUrl(baseUrl);
    }

    public boolean isSceneConfigured(AiScene scene) {
        return resolve(scene != null ? scene : AiScene.QUICK_ASSIST).isPresent();
    }

    public boolean isAnyConfigured() {
        List<AiProviderProfileEntity> all = mirrorStore.listAllProviders();
        for (AiProviderProfileEntity p : all) {
            if (isExecutable(p, p.getDefaultModel())) {
                return true;
            }
        }
        return false;
    }

    public Optional<ResolvedAiTarget> resolvePrimary() {
        AiProviderProfileEntity primary = mirrorStore.findPrimaryProvider();
        if (primary == null) return Optional.empty();
        return toTargetIfExecutable(primary, null, null);
    }

    public Optional<ResolvedAiRoute> resolve(AiScene scene) {
        AiScene effectiveScene = scene != null ? scene : AiScene.QUICK_ASSIST;
        List<AiProviderProfileEntity> providers = mirrorStore.listAllProviders();
        if (providers.isEmpty()) return Optional.empty();

        Map<String, AiProviderProfileEntity> byId = new LinkedHashMap<>();
        AiProviderProfileEntity primaryEntity = null;
        for (AiProviderProfileEntity p : providers) {
            byId.put(p.getId(), p);
            if (Integer.valueOf(1).equals(p.getIsPrimary())) {
                primaryEntity = p;
            }
        }

        AiSceneRouteEntity route = mirrorStore.findRouteBySceneKey(effectiveScene.name());
        AiProviderProfileEntity chosenEntity;
        String modelOverride = null;
        String effortOverride = null;
        if (route != null && !safeTrim(route.getProviderId()).isEmpty()) {
            AiProviderProfileEntity explicit = byId.get(route.getProviderId().trim());
            if (explicit != null) {
                chosenEntity = explicit;
                modelOverride = route.getModelOverride();
                effortOverride = route.getReasoningEffortOverride();
            } else {
                // 悬空引用安全回退默认主力
                chosenEntity = primaryEntity;
            }
        } else {
            chosenEntity = primaryEntity;
            if (route != null) {
                modelOverride = route.getModelOverride();
                effortOverride = route.getReasoningEffortOverride();
            }
        }

        Optional<ResolvedAiTarget> primaryTargetOpt = toTargetIfExecutable(chosenEntity, modelOverride, effortOverride);
        if (primaryTargetOpt.isEmpty()) {
            return Optional.empty();
        }
        ResolvedAiTarget primaryTarget = primaryTargetOpt.get();

        ResolvedAiTarget fallbackTarget = resolveFallbackTarget(
                effectiveScene, route, primaryTarget, providers, byId);

        boolean primaryCooling = healthTracker.isInCooldown(primaryTarget.providerId());
        boolean fallbackHealthy = fallbackTarget != null && !healthTracker.isInCooldown(fallbackTarget.providerId());
        boolean skipPrimary = primaryCooling && fallbackHealthy;

        return Optional.of(new ResolvedAiRoute(
                effectiveScene,
                primaryTarget,
                fallbackTarget,
                primaryCooling,
                skipPrimary
        ));
    }

    public List<ProviderSummaryDto> listProviderSummaries() {
        return mirrorStore.listAllProviders().stream()
                .map(this::toSummaryDto)
                .toList();
    }

    public List<SceneRouteDto> listVisibleSceneRoutes() {
        List<AiProviderProfileEntity> providers = mirrorStore.listAllProviders();
        Map<String, AiProviderProfileEntity> byId = new LinkedHashMap<>();
        AiProviderProfileEntity primaryEntity = null;
        for (AiProviderProfileEntity p : providers) {
            byId.put(p.getId(), p);
            if (Integer.valueOf(1).equals(p.getIsPrimary())) {
                primaryEntity = p;
            }
        }
        Map<String, AiSceneRouteEntity> routeByKey = new HashMap<>();
        for (AiSceneRouteEntity r : mirrorStore.listAllRoutes()) {
            routeByKey.put(r.getSceneKey(), r);
        }

        List<SceneRouteDto> out = new ArrayList<>();
        for (AiScene scene : AiScene.values()) {
            if (!scene.visibleInT31()) continue;
            AiSceneRouteEntity r = routeByKey.get(scene.name());
            String configuredPid = r != null && !safeTrim(r.getProviderId()).isEmpty() ? r.getProviderId().trim() : null;
            AiProviderProfileEntity effectiveEntity = configuredPid != null ? byId.get(configuredPid) : primaryEntity;
            if (configuredPid != null && effectiveEntity == null) {
                effectiveEntity = primaryEntity;
            }
            String effectiveModel = effectiveEntity != null
                    ? firstNonBlank(r != null ? r.getModelOverride() : null, effectiveEntity.getDefaultModel())
                    : "";
            boolean configured = toTargetIfExecutable(
                    effectiveEntity,
                    r != null ? r.getModelOverride() : null,
                    r != null ? r.getReasoningEffortOverride() : null
            ).isPresent();
            out.add(SceneRouteDto.builder()
                    .sceneKey(scene.name())
                    .displayName(scene.displayName())
                    .description(scene.description())
                    .providerId(configuredPid)
                    .modelOverride(r != null ? emptyToNull(r.getModelOverride()) : null)
                    .reasoningEffortOverride(r != null ? emptyToNull(r.getReasoningEffortOverride()) : null)
                    .fallbackMode(r != null ? FallbackMode.parseOrDefault(r.getFallbackMode()).name() : FallbackMode.OFF.name())
                    .fallbackProviderId(r != null ? emptyToNull(r.getFallbackProviderId()) : null)
                    .fallbackModelOverride(r != null ? emptyToNull(r.getFallbackModelOverride()) : null)
                    .maxTokensBudget(r != null ? r.getMaxTokensBudget() : null)
                    .effectiveProviderId(effectiveEntity != null ? effectiveEntity.getId() : null)
                    .effectiveProviderName(effectiveEntity != null ? effectiveEntity.getName() : null)
                    .effectiveModel(effectiveModel)
                    .configured(configured)
                    .build());
        }
        return out;
    }

    public ProviderSummaryDto saveProvider(SaveProviderRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("请求参数不能为空");
        }
        String rawId = safeTrim(req.getId());
        AiProviderProfileEntity existing = rawId.isEmpty() ? null : mirrorStore.findProviderById(rawId);
        boolean isNew = (existing == null);
        if (!rawId.isEmpty() && isNew) {
            throw new IllegalArgumentException("未找到指定的模型渠道凭证: " + rawId);
        }

        AiProtocol protocol = AiProtocol.parseStrict(req.getProtocol());
        if (!protocol.supportedInT31()) {
            throw new IllegalArgumentException("当前版本仅开放 OPENAI_COMPAT 与 OLLAMA 接入，原生 " + protocol.name() + " 将在后续版本统一支持");
        }

        String baseUrl = normalizeBaseUrl(req.getBaseUrl());
        if (baseUrl.isEmpty()) {
            throw new IllegalArgumentException("请填写 API Base URL");
        }
        AiService.validateGatewayBaseUrl(baseUrl);

        String defaultModel = safeTrim(req.getDefaultModel());
        if (defaultModel.isEmpty()) {
            throw new IllegalArgumentException("请填写默认模型名称");
        }

        ApiKeyAction keyAction = ApiKeyAction.parseStrict(req.getApiKeyAction(), !isNew);
        String resolvedApiKey = resolveNextApiKey(existing, baseUrl, protocol, keyAction, req.getApiKey());

        boolean sameOriginAndProtocol = existing != null
                && AiService.sameGatewayOrigin(baseUrl, existing.getBaseUrl())
                && AiProtocol.parseOrDefault(existing.getProtocol()) == protocol;

        ProxyMode proxyMode = (req.getProxyMode() != null && !req.getProxyMode().isBlank())
                ? ProxyMode.parseStrict(req.getProxyMode())
                : (sameOriginAndProtocol ? ProxyMode.parseOrDefault(existing.getProxyMode()) : ProxyMode.FOLLOW_GLOBAL);
        String proxyUrl = req.getProxyUrl() != null
                ? safeTrim(req.getProxyUrl())
                : (sameOriginAndProtocol ? safeTrim(existing.getProxyUrl()) : "");
        if (protocol == AiProtocol.OLLAMA) {
            proxyMode = ProxyMode.DIRECT;
            proxyUrl = "";
        } else if (proxyMode == ProxyMode.CUSTOM) {
            proxyUrl = validateCustomProxyUrl(proxyUrl);
        } else {
            proxyUrl = "";
        }

        String currency = (req.getCurrency() != null && !req.getCurrency().isBlank())
                ? normalizeCurrencyStrict(req.getCurrency())
                : (sameOriginAndProtocol ? normalizeCurrencyStrict(existing.getCurrency()) : "CNY");
        validatePrice(req.getInputPricePer1m(), "输入单价");
        validatePrice(req.getOutputPricePer1m(), "输出单价");

        String name = safeTrim(req.getName());
        if (name.isEmpty()) {
            name = (sameOriginAndProtocol && existing.getName() != null && !existing.getName().isBlank())
                    ? existing.getName().trim()
                    : AiGatewayMirrorStore.inferProviderName(baseUrl, protocol == AiProtocol.OLLAMA);
        }

        AiProviderProfileEntity entity = new AiProviderProfileEntity();
        entity.setId(isNew ? "p_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10) : existing.getId());
        entity.setName(name);
        entity.setProtocol(protocol.name());
        entity.setBaseUrl(baseUrl);
        entity.setApiKey(resolvedApiKey);
        entity.setDefaultModel(defaultModel);

        List<String> cachedModels = req.getCachedModels() != null
                ? sanitizeModelList(req.getCachedModels())
                : (sameOriginAndProtocol ? parseStringList(existing.getCachedModelsJson()) : new ArrayList<>());
        if (!cachedModels.contains(defaultModel)) {
            cachedModels = new ArrayList<>(cachedModels);
            cachedModels.add(0, defaultModel);
        }
        entity.setCachedModelsJson(writeJson(cachedModels, "[]"));

        entity.setProxyMode(proxyMode.name());
        entity.setProxyUrl(proxyUrl);
        String resolvedEffort = (req.getReasoningEffort() != null && !req.getReasoningEffort().isBlank())
                ? normalizeEffortField(req.getReasoningEffort())
                : (existing != null ? normalizeEffortField(existing.getReasoningEffort()) : "auto");
        entity.setReasoningEffort(resolvedEffort);

        ProviderCapabilities caps = req.getCapabilities() != null
                ? req.getCapabilities()
                : (sameOriginAndProtocol
                        ? parseCapabilities(existing.getCapabilitiesJson())
                        : parseCapabilities(AiGatewayMirrorStore.inferDefaultCapabilitiesJson(baseUrl, protocol == AiProtocol.OLLAMA)));
        if (protocol == AiProtocol.OLLAMA && caps.getIsFreeOrLocal() == null) {
            caps.setIsFreeOrLocal(true);
        }
        entity.setCapabilitiesJson(writeJson(caps, "{}"));

        Map<String, Object> extra = sameOriginAndProtocol ? parseExtraMap(existing.getExtraParamsJson()) : new LinkedHashMap<>();
        if (req.getModelMetaOverrides() != null) {
            extra.put("modelMetaOverrides", req.getModelMetaOverrides());
        }
        if (req.getCustomHeaders() != null) {
            Map<String, String> validatedHeaders = sanitizeAndValidateCustomHeaders(req.getCustomHeaders());
            if (validatedHeaders.isEmpty()) {
                extra.remove("customHeaders");
            } else {
                extra.put("customHeaders", validatedHeaders);
            }
        }
        entity.setExtraParamsJson(writeJson(extra, "{}"));

        entity.setInputPricePer1m(req.getInputPricePer1m());
        entity.setOutputPricePer1m(req.getOutputPricePer1m());
        entity.setCurrency(currency);
        int resolvedAllowFallback = req.getAllowAsFallback() != null
                ? (req.getAllowAsFallback() ? 1 : 0)
                : (existing != null && Integer.valueOf(1).equals(existing.getAllowAsFallback()) ? 1 : 0);
        entity.setAllowAsFallback(resolvedAllowFallback);
        int resolvedEnabled = req.getEnabled() != null
                ? (req.getEnabled() ? 1 : 0)
                : (existing != null && existing.getEnabled() != null ? existing.getEnabled() : 1);
        entity.setEnabled(resolvedEnabled);
        entity.setSortOrder(req.getSortOrder() != null ? req.getSortOrder() : (existing != null ? existing.getSortOrder() : null));
        if (sameOriginAndProtocol) {
            entity.setLastTestStatus(existing.getLastTestStatus());
            entity.setLastTestMessage(existing.getLastTestMessage());
            entity.setLastTestLatencyMs(existing.getLastTestLatencyMs());
            entity.setLastTestedAt(existing.getLastTestedAt());
        }

        boolean makePrimary = Boolean.TRUE.equals(req.getPrimary());
        AiProviderProfileEntity saved = mirrorStore.saveProviderAndMirror(entity, isNew, makePrimary, req.getVersion());
        return toSummaryDto(saved);
    }

    public ProviderSummaryDto setPrimary(String providerId) {
        return toSummaryDto(mirrorStore.setPrimaryAndMirror(providerId));
    }

    public ProviderSummaryDto toggleProvider(String providerId, ToggleProviderRequest req) {
        if (req == null || (req.getEnabled() == null && req.getAllowAsFallback() == null)) {
            throw new IllegalArgumentException("请指定要切换的开关状态");
        }
        return toSummaryDto(mirrorStore.toggleProvider(providerId, req.getEnabled(), req.getAllowAsFallback(), req.getVersion()));
    }

    public AiGatewayMirrorStore.DeleteProviderOutcome deleteProvider(String providerId) {
        AiGatewayMirrorStore.DeleteProviderOutcome outcome = mirrorStore.deleteProviderAndCleanup(providerId);
        healthTracker.clearCooldown(providerId);
        return outcome;
    }

    public record SaveRoutesOutcome(int savedCount, List<String> warnings) {}

    public SaveRoutesOutcome saveSceneRoutes(SaveSceneRoutesRequest req) {
        if (req == null || req.getRoutes() == null || req.getRoutes().isEmpty()) {
            throw new IllegalArgumentException("请提供需要保存的场景路由列表");
        }
        List<AiProviderProfileEntity> allProviders = mirrorStore.listAllProviders();
        Map<String, AiProviderProfileEntity> byId = new HashMap<>();
        AiProviderProfileEntity primaryEntity = null;
        for (AiProviderProfileEntity p : allProviders) {
            byId.put(p.getId(), p);
            if (Integer.valueOf(1).equals(p.getIsPrimary())) {
                primaryEntity = p;
            }
        }

        List<AiSceneRouteEntity> toSave = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (SceneRouteItemRequest item : req.getRoutes()) {
            AiScene scene = AiScene.fromKey(item != null ? item.getSceneKey() : null);
            if (scene == null) {
                throw new IllegalArgumentException("未知的 AI 场景标识: " + (item != null ? item.getSceneKey() : "null"));
            }
            String pid = emptyToNull(item.getProviderId());
            if (pid != null && !byId.containsKey(pid)) {
                throw new IllegalArgumentException("场景「" + scene.displayName() + "」指定的模型渠道不存在");
            }
            AiProviderProfileEntity effectivePrimary = pid != null ? byId.get(pid) : primaryEntity;
            String modelOverride = emptyToNull(item.getModelOverride());
            String effectiveModel = effectivePrimary != null
                    ? firstNonBlank(modelOverride, effectivePrimary.getDefaultModel()) : "";

            FallbackMode fbMode = FallbackMode.parseStrict(item.getFallbackMode());
            String fbPid = null;
            String fbModel = null;
            if (fbMode == FallbackMode.SPECIFIC) {
                fbPid = emptyToNull(item.getFallbackProviderId());
                if (fbPid == null || !byId.containsKey(fbPid)) {
                    throw new IllegalArgumentException("场景「" + scene.displayName() + "」开启指定备卡容灾时，请选择有效的备用渠道");
                }
                AiProviderProfileEntity fbEntity = byId.get(fbPid);
                fbModel = emptyToNull(item.getFallbackModelOverride());
                String effectiveFbModel = firstNonBlank(fbModel, fbEntity.getDefaultModel());
                if (effectivePrimary != null
                        && Objects.equals(effectivePrimary.getId(), fbEntity.getId())
                        && Objects.equals(effectiveModel, effectiveFbModel)) {
                    throw new IllegalArgumentException("场景「" + scene.displayName() + "」的兜底目标不能与主目标完全相同（防止自环）");
                }
                if (!Integer.valueOf(1).equals(fbEntity.getEnabled())) {
                    warnings.add("场景「" + scene.displayName() + "」指定的备用渠道「" + fbEntity.getName() + "」当前已停用，故障兜底不会生效");
                }
            }

            if (effectivePrimary != null) {
                if (!Integer.valueOf(1).equals(effectivePrimary.getEnabled())) {
                    warnings.add("场景「" + scene.displayName() + "」当前指向的渠道「" + effectivePrimary.getName() + "」已停用，重新启用前该场景将无法调用 AI");
                }
                ProviderCapabilities caps = resolveEffectiveCapabilities(effectivePrimary, effectiveModel);
                if (scene == AiScene.WEB_SEARCH && Boolean.FALSE.equals(caps.getSupportsNativeSearch())) {
                    warnings.add("场景「" + scene.displayName() + "」当前指向的渠道未开启原生联网标记，背调时可能自动退回纯本地分析");
                } else if (scene == AiScene.VISION_EXTRACT && Boolean.FALSE.equals(caps.getSupportsVision())) {
                    warnings.add("场景「" + scene.displayName() + "」当前指向的模型标记为不支持识图，如该模型支持视觉可在凭证中勾选「识图」能力");
                }
            }

            AiSceneRouteEntity entity = new AiSceneRouteEntity();
            entity.setSceneKey(scene.name());
            entity.setProviderId(pid);
            entity.setModelOverride(modelOverride);
            entity.setReasoningEffortOverride(emptyToNull(item.getReasoningEffortOverride()));
            entity.setFallbackMode(fbMode.name());
            entity.setFallbackProviderId(fbPid);
            entity.setFallbackModelOverride(fbModel);
            entity.setMaxTokensBudget(item.getMaxTokensBudget());
            toSave.add(entity);
        }

        int saved = mirrorStore.saveSceneRoutes(toSave);
        return new SaveRoutesOutcome(saved, warnings);
    }

    /**
     * 解析单卡测通/拉取模型请求，严格执行换域防串 Key 与三态密钥规则。
     */
    public ResolvedAiTarget resolveProbeTarget(ProviderProbeRequest req, boolean requireModel) {
        if (req == null) {
            throw new IllegalArgumentException("请求参数不能为空");
        }
        String id = safeTrim(req.getId());
        AiProviderProfileEntity existing = id.isEmpty() ? null : mirrorStore.findProviderById(id);
        if (!id.isEmpty() && existing == null) {
            throw new IllegalArgumentException("未找到指定的模型渠道凭证");
        }

        AiProtocol protocol = req.getProtocol() != null && !req.getProtocol().isBlank()
                ? AiProtocol.parseStrict(req.getProtocol())
                : (existing != null ? AiProtocol.parseOrDefault(existing.getProtocol()) : AiProtocol.OPENAI_COMPAT);
        if (!protocol.supportedInT31()) {
            throw new IllegalArgumentException("当前版本暂不支持测通协议: " + protocol.name());
        }

        String baseUrl = normalizeBaseUrl(firstNonBlank(req.getBaseUrl(), existing != null ? existing.getBaseUrl() : null));
        if (baseUrl.isEmpty()) {
            throw new IllegalArgumentException("请先填写 API Base URL");
        }
        AiService.validateGatewayBaseUrl(baseUrl);

        ApiKeyAction action;
        if (req.getApiKeyAction() != null && !req.getApiKeyAction().isBlank()) {
            action = ApiKeyAction.parseStrict(req.getApiKeyAction(), existing != null);
        } else if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
            action = ApiKeyAction.REPLACE;
        } else {
            action = existing != null ? ApiKeyAction.KEEP : ApiKeyAction.CLEAR;
        }

        String apiKey = resolveNextApiKey(existing, baseUrl, protocol, action, req.getApiKey());
        if (apiKey.isEmpty() && !allowsBlankKey(protocol, baseUrl)) {
            throw new IllegalArgumentException("请填写当前网关的 API Key");
        }

        String model = firstNonBlank(req.getModel(), existing != null ? existing.getDefaultModel() : null);
        if (requireModel && model.isEmpty()) {
            throw new IllegalArgumentException("请先填写模型名称");
        }

        ProxyMode proxyMode = req.getProxyMode() != null && !req.getProxyMode().isBlank()
                ? ProxyMode.parseStrict(req.getProxyMode())
                : (existing != null ? ProxyMode.parseOrDefault(existing.getProxyMode()) : ProxyMode.FOLLOW_GLOBAL);
        String proxyUrl = firstNonBlank(req.getProxyUrl(), existing != null ? existing.getProxyUrl() : null);
        if (protocol != AiProtocol.OLLAMA && proxyMode == ProxyMode.CUSTOM) {
            proxyUrl = validateCustomProxyUrl(proxyUrl);
        }
        ProxyDirective directive = buildProxyDirective(protocol, baseUrl, proxyMode, proxyUrl);

        String effort = AiService.normalizeReasoningEffort(
                firstNonBlank(req.getReasoningEffort(), existing != null ? existing.getReasoningEffort() : null)
        );
        ProviderCapabilities caps = existing != null ? parseCapabilities(existing.getCapabilitiesJson()) : ProviderCapabilities.empty();
        // 换 Origin 时绝不静默复用已存旧自定义头，防止原网关凭据头泄漏给新域名
        Map<String, String> customHeaders;
        if (req.getCustomHeaders() != null) {
            customHeaders = sanitizeAndValidateCustomHeaders(req.getCustomHeaders());
        } else if (existing != null && AiService.sameGatewayOrigin(baseUrl, existing.getBaseUrl())) {
            customHeaders = parseCustomHeaders(existing.getExtraParamsJson());
        } else {
            customHeaders = Map.of();
        }

        return new ResolvedAiTarget(
                existing != null ? existing.getId() : "draft",
                existing != null ? existing.getName() : AiGatewayMirrorStore.inferProviderName(baseUrl, protocol == AiProtocol.OLLAMA),
                protocol,
                baseUrl,
                apiKey,
                model,
                directive,
                effort,
                caps,
                existing != null ? existing.getInputPricePer1m() : null,
                existing != null ? existing.getOutputPricePer1m() : null,
                existing != null ? existing.getCurrency() : "CNY",
                customHeaders
        );
    }

    /**
     * 判断探活/拉模型请求是否与数据库已存凭证完全一致（未携带抽屉中尚未保存的网关/密钥/协议/代理/模型覆写），
     * 防止用户取消抽屉编辑后仍把草稿探活结果写脏已保存模型卡。
     */
    public boolean isProbeMatchingSavedProvider(ProviderProbeRequest req, boolean checkModel) {
        if (req == null) return false;
        String id = safeTrim(req.getId());
        if (id.isEmpty() || "draft".equals(id)) return false;
        AiProviderProfileEntity existing = mirrorStore.findProviderById(id);
        if (existing == null) return false;

        if (req.getProtocol() != null && !req.getProtocol().isBlank()
                && !AiProtocol.parseOrDefault(existing.getProtocol()).name().equalsIgnoreCase(req.getProtocol().trim())) {
            return false;
        }
        if (req.getBaseUrl() != null && !req.getBaseUrl().isBlank()
                && !normalizeBaseUrl(req.getBaseUrl()).equals(normalizeBaseUrl(existing.getBaseUrl()))) {
            return false;
        }
        if (req.getApiKeyAction() != null && !req.getApiKeyAction().isBlank()
                && !"KEEP".equalsIgnoreCase(req.getApiKeyAction().trim())) {
            return false;
        }
        if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
            return false;
        }
        if (checkModel && req.getModel() != null && !req.getModel().isBlank()
                && !safeTrim(req.getModel()).equals(safeTrim(existing.getDefaultModel()))) {
            return false;
        }
        if (req.getProxyMode() != null && !req.getProxyMode().isBlank()) {
            ProxyMode curMode = ProxyMode.parseOrDefault(existing.getProxyMode());
            ProxyMode reqMode = ProxyMode.parseOrDefault(req.getProxyMode());
            if (curMode != reqMode) return false;
            if (reqMode == ProxyMode.CUSTOM && req.getProxyUrl() != null
                    && !safeTrim(req.getProxyUrl()).equals(safeTrim(existing.getProxyUrl()))) {
                return false;
            }
        }
        if (req.getCustomHeaders() != null) {
            try {
                Map<String, String> incomingHeaders = sanitizeAndValidateCustomHeaders(req.getCustomHeaders());
                Map<String, String> savedHeaders = parseCustomHeaders(existing.getExtraParamsJson());
                if (!incomingHeaders.equals(savedHeaders)) {
                    return false;
                }
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        return true;
    }

    /** 仅更新已缓存候选模型列表，不清除冷却状态、不覆写最近测通结果与耗时。 */
    public void cacheProviderModels(String providerId, List<String> cachedModels) {
        if (providerId == null || providerId.isBlank() || "draft".equals(providerId)) return;
        if (cachedModels == null || cachedModels.isEmpty()) return;
        mirrorStore.updateProbeMetadata(providerId, null, null, null, cachedModels, null);
    }

    public static String validateCustomProxyUrl(String rawProxyUrl) {
        String trimmed = safeTrim(rawProxyUrl);
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("选择「自定义代理」时请填写代理地址（例如 http://127.0.0.1:7897）");
        }
        String normalized = trimmed.contains("://") ? trimmed : ("http://" + trimmed);
        try {
            URI uri = URI.create(normalized);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new IllegalArgumentException("自定义代理仅支持 http:// 或 https:// 协议（例如 http://127.0.0.1:7897）");
            }
            if (uri.getHost() == null || uri.getHost().isBlank() || uri.getPort() <= 0 || uri.getPort() > 65535) {
                throw new IllegalArgumentException("自定义代理地址格式无效，请填写完整的主机与端口（例如 http://127.0.0.1:7897）");
            }
            return trimmed;
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("自定义代理")) {
                throw e;
            }
            throw new IllegalArgumentException("自定义代理地址格式无效，请检查是否包含非法字符（例如 http://127.0.0.1:7897）");
        }
    }

    public void recordProbeOutcome(
            String providerId,
            boolean ok,
            String message,
            Integer latencyMs,
            List<String> cachedModels,
            Boolean detectedNativeSearch
    ) {
        if (providerId == null || providerId.isBlank() || "draft".equals(providerId)) return;
        if (ok) {
            healthTracker.clearCooldown(providerId);
        }
        String mergedCapsJson = null;
        if (detectedNativeSearch != null) {
            AiProviderProfileEntity cur = mirrorStore.findProviderById(providerId);
            if (cur != null) {
                ProviderCapabilities caps = parseCapabilities(cur.getCapabilitiesJson());
                caps.setSupportsNativeSearch(detectedNativeSearch);
                mergedCapsJson = writeJson(caps, "{}");
            }
        }
        mirrorStore.updateProbeMetadata(
                providerId,
                ok ? "OK" : "FAIL",
                message,
                latencyMs,
                cachedModels,
                mergedCapsJson
        );
    }

    public List<ProviderPresetDto> getPresets() {
        return List.of(
                ProviderPresetDto.builder()
                        .key("deepseek")
                        .name("DeepSeek 官方")
                        .protocol(AiProtocol.OPENAI_COMPAT.name())
                        .baseUrl("https://api.deepseek.com/v1")
                        .suggestedModel("deepseek-chat")
                        .proxyMode(ProxyMode.DIRECT.name())
                        .currency("CNY")
                        .inputPricePer1m(2.0)
                        .outputPricePer1m(8.0)
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(false).supportsVision(false)
                                .supportsTools(true).supportsStreaming(true).build())
                        .hint("高性价比主力推理与简历精修；纯对话接口不支持原生联网")
                        .build(),
                ProviderPresetDto.builder()
                        .key("dashscope")
                        .name("阿里云百炼（通义千问）")
                        .protocol(AiProtocol.OPENAI_COMPAT.name())
                        .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
                        .suggestedModel("qwen-plus")
                        .proxyMode(ProxyMode.DIRECT.name())
                        .currency("CNY")
                        .inputPricePer1m(0.8)
                        .outputPricePer1m(2.0)
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(true).supportsVision(true)
                                .supportsTools(true).supportsStreaming(true).build())
                        .hint("国内直连支持原生联网背调；同卡可覆盖 qwen-vl-max 截图识图")
                        .build(),
                ProviderPresetDto.builder()
                        .key("zhipu")
                        .name("智谱 GLM")
                        .protocol(AiProtocol.OPENAI_COMPAT.name())
                        .baseUrl("https://open.bigmodel.cn/api/paas/v4")
                        .suggestedModel("glm-4.5")
                        .proxyMode(ProxyMode.DIRECT.name())
                        .currency("CNY")
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(true).supportsVision(true)
                                .supportsTools(true).supportsStreaming(true).build())
                        .hint("支持原生联网背调，直连延迟低")
                        .build(),
                ProviderPresetDto.builder()
                        .key("doubao")
                        .name("火山方舟（豆包）")
                        .protocol(AiProtocol.OPENAI_COMPAT.name())
                        .baseUrl("https://ark.cn-beijing.volces.com/api/v3")
                        .suggestedModel("doubao-seed-1-6")
                        .proxyMode(ProxyMode.DIRECT.name())
                        .currency("CNY")
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(true).supportsVision(true)
                                .supportsTools(true).supportsStreaming(true).build())
                        .hint("支持 Responses 原生联网与多模态识图")
                        .build(),
                ProviderPresetDto.builder()
                        .key("siliconflow")
                        .name("硅基流动")
                        .protocol(AiProtocol.OPENAI_COMPAT.name())
                        .baseUrl("https://api.siliconflow.cn/v1")
                        .suggestedModel("Qwen/Qwen2.5-72B-Instruct")
                        .proxyMode(ProxyMode.DIRECT.name())
                        .currency("CNY")
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(false).supportsVision(true)
                                .supportsTools(true).supportsStreaming(true).build())
                        .hint("聚合多款开源模型，直连稳定")
                        .build(),
                ProviderPresetDto.builder()
                        .key("openrouter")
                        .name("OpenRouter")
                        .protocol(AiProtocol.OPENAI_COMPAT.name())
                        .baseUrl("https://openrouter.ai/api/v1")
                        .suggestedModel("openai/gpt-4o-mini")
                        .proxyMode(ProxyMode.FOLLOW_GLOBAL.name())
                        .currency("USD")
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(true).supportsVision(true)
                                .supportsTools(true).supportsStreaming(true).build())
                        .hint("一把 Key 路由海外主流模型并支持原生联网")
                        .build(),
                ProviderPresetDto.builder()
                        .key("aimlapi")
                        .name("AI/ML API")
                        .protocol(AiProtocol.OPENAI_COMPAT.name())
                        .baseUrl("https://api.aimlapi.com/v1")
                        .suggestedModel("openai/gpt-4o-mini")
                        .proxyMode(ProxyMode.FOLLOW_GLOBAL.name())
                        .currency("USD")
                        .inputPricePer1m(0.15)
                        .outputPricePer1m(0.6)
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(false).supportsVision(true)
                                .supportsTools(true).supportsStreaming(true).build())
                        .hint("一把 Key 接入 OpenAI / Claude / Gemini / DeepSeek / Qwen 等海外与开源模型，按量计费")
                        .build(),
                ProviderPresetDto.builder()
                        .key("gemini_compat")
                        .name("Gemini（OpenAI 兼容端点）")
                        .protocol(AiProtocol.OPENAI_COMPAT.name())
                        .baseUrl("https://generativelanguage.googleapis.com/v1beta/openai")
                        .suggestedModel("gemini-2.5-flash")
                        .proxyMode(ProxyMode.FOLLOW_GLOBAL.name())
                        .currency("USD")
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(false).supportsVision(true)
                                .supportsTools(true).supportsStreaming(true).build())
                        .hint("通过 Google 官方 OpenAI 兼容端点直接接入，支持多模态识图")
                        .build(),
                ProviderPresetDto.builder()
                        .key("ollama")
                        .name("本地 Ollama")
                        .protocol(AiProtocol.OLLAMA.name())
                        .baseUrl("http://127.0.0.1:11434/v1")
                        .suggestedModel("qwen2.5:14b")
                        .proxyMode(ProxyMode.DIRECT.name())
                        .currency("CNY")
                        .inputPricePer1m(0.0)
                        .outputPricePer1m(0.0)
                        .capabilities(ProviderCapabilities.builder()
                                .supportsNativeSearch(false).supportsVision(false)
                                .supportsTools(true).supportsStreaming(true).isFreeOrLocal(true).build())
                        .hint("本机免 Key、强制直连绕过代理、零 Token 费用")
                        .build()
        );
    }

    public static String maskApiKey(String raw) {
        String key = safeTrim(raw);
        if (key.isEmpty()) return "";
        if (key.length() <= 6) {
            return "****";
        }
        if (key.length() <= 10) {
            return key.substring(0, 2) + "****" + key.substring(key.length() - 2);
        }
        String prefix = key.startsWith("sk-") ? "sk-" : key.substring(0, 3);
        return prefix + "****" + key.substring(key.length() - 4);
    }

    public static boolean isMaskedSentinel(String candidate, String existingRaw) {
        String c = safeTrim(candidate);
        if (c.isEmpty()) return false;
        if (c.contains("****") || c.contains("••••")) return true;
        if (existingRaw != null && !existingRaw.isBlank() && c.equals(maskApiKey(existingRaw))) {
            return true;
        }
        return false;
    }

    public static boolean allowsBlankKey(AiProtocol protocol, String baseUrl) {
        return protocol == AiProtocol.OLLAMA || isBlankKeyAllowedByUrl(baseUrl);
    }

    public static boolean isBlankKeyAllowedByUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) return false;
        try {
            URI uri = URI.create(baseUrl.trim());
            return AiService.isLocalOrPrivateHost(uri.getHost());
        } catch (Exception ignored) {
            return false;
        }
    }

    private String resolveNextApiKey(
            AiProviderProfileEntity existing,
            String nextBaseUrl,
            AiProtocol nextProtocol,
            ApiKeyAction action,
            String incomingKey
    ) {
        String existingKey = existing != null ? safeTrim(existing.getApiKey()) : "";
        return switch (action) {
            case CLEAR -> "";
            case KEEP -> {
                if (existing == null) {
                    if (allowsBlankKey(nextProtocol, nextBaseUrl)) yield "";
                    throw new IllegalArgumentException("新建渠道凭证请填写 API Key");
                }
                if (!existingKey.isEmpty() && !AiService.sameGatewayOrigin(nextBaseUrl, existing.getBaseUrl())) {
                    throw new IllegalArgumentException("网关地址（Origin）已变更，为防止密钥泄露禁止复用旧密钥，请切换到「替换新密钥」并填写新 Key");
                }
                yield existingKey;
            }
            case REPLACE -> {
                String next = safeTrim(incomingKey);
                if (next.isEmpty()) {
                    if (allowsBlankKey(nextProtocol, nextBaseUrl)) yield "";
                    throw new IllegalArgumentException("请填写新的 API Key，或选择「保留现存 / 清空密钥」");
                }
                if (isMaskedSentinel(next, existingKey)) {
                    throw new IllegalArgumentException("检测到掩码占位值，拒绝覆盖真实 API Key；如需保留原密钥请选择 KEEP");
                }
                yield next;
            }
        };
    }

    private ResolvedAiTarget resolveFallbackTarget(
            AiScene scene,
            AiSceneRouteEntity route,
            ResolvedAiTarget primaryTarget,
            List<AiProviderProfileEntity> allProviders,
            Map<String, AiProviderProfileEntity> byId
    ) {
        if (route == null) return null;
        FallbackMode mode = FallbackMode.parseOrDefault(route.getFallbackMode());
        if (mode == FallbackMode.OFF) return null;

        if (mode == FallbackMode.SPECIFIC) {
            String fbPid = emptyToNull(route.getFallbackProviderId());
            if (fbPid == null) return null;
            AiProviderProfileEntity fbEntity = byId.get(fbPid);
            Optional<ResolvedAiTarget> fbOpt = toTargetIfExecutable(
                    fbEntity, route.getFallbackModelOverride(), route.getReasoningEffortOverride());
            if (fbOpt.isEmpty()) return null;
            ResolvedAiTarget fb = fbOpt.get();
            if (Objects.equals(fb.providerId(), primaryTarget.providerId())
                    && Objects.equals(fb.model(), primaryTarget.model())) {
                return null;
            }
            return fb;
        }

        // POOL_AUTO：仅从显式勾选 allow_as_fallback = 1 的启用卡中挑选首个满足能力且未冷却的备选
        for (AiProviderProfileEntity p : allProviders) {
            if (!Integer.valueOf(1).equals(p.getEnabled()) || !Integer.valueOf(1).equals(p.getAllowAsFallback())) {
                continue;
            }
            if (Objects.equals(p.getId(), primaryTarget.providerId())) {
                continue;
            }
            Optional<ResolvedAiTarget> candOpt = toTargetIfExecutable(p, null, route.getReasoningEffortOverride());
            if (candOpt.isEmpty()) continue;
            ResolvedAiTarget cand = candOpt.get();
            if (!supportsSceneForAutoFallback(scene, cand)) {
                continue;
            }
            if (!healthTracker.isInCooldown(cand.providerId())) {
                return cand;
            }
        }
        return null;
    }

    static boolean supportsSceneForAutoFallback(AiScene scene, ResolvedAiTarget candidate) {
        ProviderCapabilities caps = candidate.capabilities();
        if (caps == null) return true;
        return switch (scene) {
            case WEB_SEARCH -> !Boolean.FALSE.equals(caps.getSupportsNativeSearch());
            case VISION_EXTRACT -> !Boolean.FALSE.equals(caps.getSupportsVision());
            case AGENT_CHAT -> !Boolean.FALSE.equals(caps.getSupportsTools());
            default -> true;
        };
    }

    private Optional<ResolvedAiTarget> toTargetIfExecutable(
            AiProviderProfileEntity entity,
            String modelOverride,
            String effortOverride
    ) {
        if (entity == null || !Integer.valueOf(1).equals(entity.getEnabled())) {
            return Optional.empty();
        }
        AiProtocol protocol = AiProtocol.parseOrDefault(entity.getProtocol());
        if (!protocol.supportedInT31()) {
            return Optional.empty();
        }
        String baseUrl = normalizeBaseUrl(entity.getBaseUrl());
        String model = firstNonBlank(modelOverride, entity.getDefaultModel());
        String apiKey = safeTrim(entity.getApiKey());
        if (baseUrl.isEmpty() || model.isEmpty()) {
            return Optional.empty();
        }
        if (apiKey.isEmpty() && !allowsBlankKey(protocol, baseUrl)) {
            return Optional.empty();
        }
        try {
            AiService.validateGatewayBaseUrl(baseUrl);
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }

        ProxyDirective proxyDirective = buildProxyDirective(
                protocol, baseUrl, ProxyMode.parseOrDefault(entity.getProxyMode()), entity.getProxyUrl());
        String effort = AiService.normalizeReasoningEffort(firstNonBlank(effortOverride, entity.getReasoningEffort()));

        ProviderCapabilities effectiveCaps = resolveEffectiveCapabilities(entity, model);
        ModelMetaOverride metaOverride = findModelMetaOverride(entity, model);
        Double inputPrice = metaOverride != null && metaOverride.getInputPricePer1m() != null
                ? metaOverride.getInputPricePer1m() : entity.getInputPricePer1m();
        Double outputPrice = metaOverride != null && metaOverride.getOutputPricePer1m() != null
                ? metaOverride.getOutputPricePer1m() : entity.getOutputPricePer1m();
        String currency = metaOverride != null && metaOverride.getCurrency() != null && !metaOverride.getCurrency().isBlank()
                ? metaOverride.getCurrency() : (entity.getCurrency() != null ? entity.getCurrency() : "CNY");

        return Optional.of(new ResolvedAiTarget(
                entity.getId(),
                entity.getName(),
                protocol,
                baseUrl,
                apiKey,
                model,
                proxyDirective,
                effort,
                effectiveCaps,
                inputPrice,
                outputPrice,
                currency,
                parseCustomHeaders(entity.getExtraParamsJson())
        ));
    }

    private boolean isExecutable(AiProviderProfileEntity entity, String model) {
        return toTargetIfExecutable(entity, model, null).isPresent();
    }

    private ProviderSummaryDto toSummaryDto(AiProviderProfileEntity e) {
        String apiKey = safeTrim(e.getApiKey());
        return ProviderSummaryDto.builder()
                .id(e.getId())
                .name(e.getName())
                .protocol(AiProtocol.parseOrDefault(e.getProtocol()).name())
                .baseUrl(safeTrim(e.getBaseUrl()))
                .apiKeyMasked(maskApiKey(apiKey))
                .hasApiKey(!apiKey.isEmpty())
                .defaultModel(safeTrim(e.getDefaultModel()))
                .cachedModels(parseStringList(e.getCachedModelsJson()))
                .proxyMode(ProxyMode.parseOrDefault(e.getProxyMode()).name())
                .proxyUrl(safeTrim(e.getProxyUrl()))
                .reasoningEffort(normalizeEffortField(e.getReasoningEffort()))
                .capabilities(parseCapabilities(e.getCapabilitiesJson()))
                .modelMetaOverrides(parseModelMetaOverrides(e.getExtraParamsJson()))
                .customHeaders(parseCustomHeaders(e.getExtraParamsJson()))
                .inputPricePer1m(e.getInputPricePer1m())
                .outputPricePer1m(e.getOutputPricePer1m())
                .currency(e.getCurrency() != null ? e.getCurrency() : "CNY")
                .primary(Integer.valueOf(1).equals(e.getIsPrimary()))
                .allowAsFallback(Integer.valueOf(1).equals(e.getAllowAsFallback()))
                .enabled(Integer.valueOf(1).equals(e.getEnabled()))
                .sortOrder(e.getSortOrder() != null ? e.getSortOrder() : 0)
                .version(e.getVersion() != null ? e.getVersion() : 1)
                .lastTestStatus(e.getLastTestStatus())
                .lastTestMessage(e.getLastTestMessage())
                .lastTestLatencyMs(e.getLastTestLatencyMs())
                .lastTestedAt(e.getLastTestedAt())
                .health(healthTracker.getHealth(e.getId()))
                .build();
    }

    private ProviderCapabilities resolveEffectiveCapabilities(AiProviderProfileEntity entity, String effectiveModel) {
        ProviderCapabilities base = parseCapabilities(entity.getCapabilitiesJson());
        ModelMetaOverride ov = findModelMetaOverride(entity, effectiveModel);
        if (ov == null) return base;
        return ProviderCapabilities.builder()
                .supportsNativeSearch(ov.getSupportsNativeSearch() != null ? ov.getSupportsNativeSearch() : base.getSupportsNativeSearch())
                .supportsVision(ov.getSupportsVision() != null ? ov.getSupportsVision() : base.getSupportsVision())
                .supportsTools(ov.getSupportsTools() != null ? ov.getSupportsTools() : base.getSupportsTools())
                .supportsStreaming(base.getSupportsStreaming())
                .supportsEmbedding(base.getSupportsEmbedding())
                .isFreeOrLocal(base.getIsFreeOrLocal())
                .build();
    }

    private ModelMetaOverride findModelMetaOverride(AiProviderProfileEntity entity, String modelName) {
        if (entity == null || modelName == null || modelName.isBlank()) return null;
        Map<String, ModelMetaOverride> map = parseModelMetaOverrides(entity.getExtraParamsJson());
        return map.get(modelName.trim());
    }

    private static ProxyDirective buildProxyDirective(
            AiProtocol protocol,
            String baseUrl,
            ProxyMode proxyMode,
            String proxyUrl
    ) {
        if (protocol == AiProtocol.OLLAMA || isBlankKeyAllowedByUrl(baseUrl)) {
            return ProxyDirective.direct();
        }
        return switch (proxyMode) {
            case DIRECT -> ProxyDirective.direct();
            case CUSTOM -> ProxyDirective.custom(proxyUrl);
            case FOLLOW_GLOBAL -> ProxyDirective.followGlobal();
        };
    }

    private static ProviderCapabilities parseCapabilities(String json) {
        if (json == null || json.isBlank()) return ProviderCapabilities.empty();
        try {
            ProviderCapabilities parsed = MAPPER.readValue(json, ProviderCapabilities.class);
            return parsed != null ? parsed : ProviderCapabilities.empty();
        } catch (Exception ignored) {
            return ProviderCapabilities.empty();
        }
    }

    private static Map<String, Object> parseExtraMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            Map<String, Object> parsed = MAPPER.readValue(json, MAP_TYPE);
            return parsed != null ? new LinkedHashMap<>(parsed) : new LinkedHashMap<>();
        } catch (Exception ignored) {
            return new LinkedHashMap<>();
        }
    }

    /**
     * T-59 供应商自定义请求头安全校验与规范化（权威单源）：
     * 1. 限制最多 20 条，检查 RFC 7230 Header 名合法性与长度上限，防空格/冒号/中文及 CRLF 注入；
     * 2. 封禁 Host / Content-Length / Transfer-Encoding / Connection / Authorization / api-key 等协议及鉴权保留头；
     * 3. 检查大小写不敏感重复键；Header 值严禁包含 \r、\n、\0 或其他控制字符。
     */
    public static Map<String, String> sanitizeAndValidateCustomHeaders(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> cleaned = new LinkedHashMap<>();
        Set<String> seenLower = new HashSet<>();
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String rawKey = entry.getKey() == null ? "" : entry.getKey().trim();
            String rawVal = entry.getValue() == null ? "" : entry.getValue().trim();
            if (rawKey.isEmpty() && rawVal.isEmpty()) {
                continue;
            }
            if (rawKey.isEmpty()) {
                throw new IllegalArgumentException("自定义请求头名称不能为空");
            }
            if (rawKey.length() > MAX_CUSTOM_HEADER_NAME_LEN || !HTTP_HEADER_NAME_PATTERN.matcher(rawKey).matches()) {
                throw new IllegalArgumentException("自定义请求头名称不合法（仅支持英文字母、数字及标准 Header 符号，不含空格或换行）: " + rawKey);
            }
            String lower = rawKey.toLowerCase(Locale.ROOT);
            if (FORBIDDEN_CUSTOM_HEADERS.contains(lower)) {
                throw new IllegalArgumentException("为保障协议与密钥安全，不允许通过自定义请求头覆盖保留头: " + rawKey);
            }
            if (!seenLower.add(lower)) {
                throw new IllegalArgumentException("存在重复的自定义请求头（忽略大小写）: " + rawKey);
            }
            if (rawVal.isEmpty()) {
                throw new IllegalArgumentException("自定义请求头「" + rawKey + "」的值不能为空");
            }
            if (rawVal.length() > MAX_CUSTOM_HEADER_VALUE_LEN) {
                throw new IllegalArgumentException("自定义请求头「" + rawKey + "」的值过长（最多 2048 字符）");
            }
            for (int i = 0; i < rawVal.length(); i++) {
                char c = rawVal.charAt(i);
                if (c != '\t' && (c < 0x20 || c > 0x7E)) {
                    throw new IllegalArgumentException("自定义请求头「" + rawKey + "」的值仅支持可见 ASCII 字符（不支持中文、换行或控制字符）");
                }
            }
            if (cleaned.size() >= MAX_CUSTOM_HEADERS) {
                throw new IllegalArgumentException("自定义请求头最多支持配置 " + MAX_CUSTOM_HEADERS + " 项");
            }
            cleaned.put(rawKey, rawVal);
        }
        return cleaned.isEmpty() ? Map.of() : Collections.unmodifiableMap(cleaned);
    }

    public static Map<String, String> parseCustomHeaders(String extraJson) {
        Map<String, Object> extra = parseExtraMap(extraJson);
        Object raw = extra.get("customHeaders");
        if (!(raw instanceof Map<?, ?> m) || m.isEmpty()) return Map.of();
        Map<String, String> valid = new LinkedHashMap<>();
        Set<String> seenLower = new HashSet<>();
        for (Map.Entry<?, ?> entry : m.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String k = String.valueOf(entry.getKey()).trim();
            String v = String.valueOf(entry.getValue()).trim();
            if (k.isEmpty() || v.isEmpty()) continue;
            String lower = k.toLowerCase(Locale.ROOT);
            if (FORBIDDEN_CUSTOM_HEADERS.contains(lower) || !seenLower.add(lower)) continue;
            try {
                Map<String, String> single = sanitizeAndValidateCustomHeaders(Map.of(k, v));
                valid.putAll(single);
            } catch (IllegalArgumentException ignored) {
                // 历史脏数据单条跳过，避免阻塞整个配置页加载
            }
            if (valid.size() >= MAX_CUSTOM_HEADERS) break;
        }
        return valid.isEmpty() ? Map.of() : Collections.unmodifiableMap(valid);
    }

    private static Map<String, ModelMetaOverride> parseModelMetaOverrides(String extraJson) {
        Map<String, Object> extra = parseExtraMap(extraJson);
        Object raw = extra.get("modelMetaOverrides");
        if (!(raw instanceof Map<?, ?> m) || m.isEmpty()) return Map.of();
        Map<String, ModelMetaOverride> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : m.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            try {
                ModelMetaOverride ov = MAPPER.convertValue(entry.getValue(), ModelMetaOverride.class);
                if (ov != null) {
                    out.put(String.valueOf(entry.getKey()).trim(), ov);
                }
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<String> list = MAPPER.readValue(json, STRING_LIST_TYPE);
            return sanitizeModelList(list);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static List<String> sanitizeModelList(List<String> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (String item : raw) {
            String t = safeTrim(item);
            if (!t.isEmpty()) {
                dedup.add(t);
            }
            if (dedup.size() >= 120) break;
        }
        return new ArrayList<>(dedup);
    }

    private static String normalizeBaseUrl(String raw) {
        String t = safeTrim(raw);
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static String normalizeEffortField(String raw) {
        String normalized = AiService.normalizeReasoningEffort(raw);
        return normalized != null ? normalized : "auto";
    }

    private static String normalizeCurrencyStrict(String raw) {
        if (raw == null || raw.isBlank()) return "CNY";
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if (!"CNY".equals(up) && !"USD".equals(up)) {
            throw new IllegalArgumentException("币种仅支持 CNY 或 USD");
        }
        return up;
    }

    private static void validatePrice(Double price, String label) {
        if (price != null && (Double.isNaN(price) || Double.isInfinite(price) || price < 0)) {
            throw new IllegalArgumentException(label + "不能为负数或非法数值");
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        return b != null ? b.trim() : "";
    }

    private static String emptyToNull(String raw) {
        String t = safeTrim(raw);
        return t.isEmpty() ? null : t;
    }

    private static String safeTrim(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String writeJson(Object obj, String fallback) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
