package com.zeqi.application.scoring.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * 侧栏与总览的通用招聘平台显隐管理服务。
 * <p>
 * 持久化于 config 表键 HIDDEN_SIDEBAR_PLATFORMS_JSON（默认空数组 []，即全部 6 个平台默认显示），
 * 用户可自由将任意不常用平台收纳进侧栏「已隐藏平台」折叠分组，或随时移回主列表（至少保留 1 个主显平台）。
 */
@Slf4j
@Service
public class OptionalPlatformVisibilityService {

    public static final String CONFIG_KEY_HIDDEN_PLATFORMS = "HIDDEN_SIDEBAR_PLATFORMS_JSON";
    /** 旧版可选平台启用设置，用于迁移用户主动配置的显隐状态。 */
    public static final String CONFIG_KEY_ENABLED_OPTIONAL_PLATFORMS = "ENABLED_OPTIONAL_PLATFORMS_JSON";
    public static final Set<String> OPTIONAL_PLATFORM_CATALOG = Set.of(ScoringModels.PLATFORM_WPIN);

    private static final List<String> ORDERED_PLATFORMS = List.of(
            ScoringModels.PLATFORM_BOSS,
            ScoringModels.PLATFORM_ZHILIAN,
            ScoringModels.PLATFORM_LIEPIN,
            ScoringModels.PLATFORM_JOB51,
            ScoringModels.PLATFORM_SOE,
            ScoringModels.PLATFORM_WPIN,
            ScoringModels.PLATFORM_GXRC
    );

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ConfigService configService;
    private final PlatformJobAdapterRegistry adapterRegistry;
    private List<String> inMemoryHidden = List.of();

    @Autowired
    public OptionalPlatformVisibilityService(
            @Autowired(required = false) ConfigService configService,
            @Autowired(required = false) PlatformJobAdapterRegistry adapterRegistry
    ) {
        this.configService = configService;
        this.adapterRegistry = adapterRegistry;
    }

    /**
     * 读取用户主动隐藏（收纳进侧栏折叠分组）的平台列表，默认空列表（6 平台全部显示）。
     */
    public synchronized List<String> getHiddenPlatforms() {
        if (configService == null) return inMemoryHidden;
        String raw = configService.getConfigValue(CONFIG_KEY_HIDDEN_PLATFORMS);
        if (raw != null) {
            List<String> hidden = parsePlatformList(raw);
            return hidden != null ? hidden : List.of();
        }

        List<String> legacyEnabled = parsePlatformList(configService.getConfigValue(CONFIG_KEY_ENABLED_OPTIONAL_PLATFORMS));
        if (legacyEnabled == null) return List.of();
        List<String> hidden = OPTIONAL_PLATFORM_CATALOG.stream().filter(p -> !legacyEnabled.contains(p)).toList();
        if (!configService.updateConfig(CONFIG_KEY_HIDDEN_PLATFORMS, writeJson(hidden))) {
            log.warn("未能写入迁移后的招聘平台显隐设置");
        }
        return hidden;
    }

    public boolean isPlatformHidden(String rawPlatform) {
        if (rawPlatform == null || rawPlatform.isBlank()) return false;
        try {
            String norm = ScoringModels.normalizePlatform(rawPlatform);
            return getHiddenPlatforms().contains(norm);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isPlatformVisible(String rawPlatform) {
        return !isPlatformHidden(rawPlatform);
    }

    public synchronized List<String> setHiddenPlatforms(List<String> requested) {
        LinkedHashSet<String> valid = new LinkedHashSet<>();
        if (requested != null) {
            for (String item : requested) {
                if (item == null || item.isBlank()) continue;
                try {
                    String norm = ScoringModels.normalizePlatform(item);
                    if (ORDERED_PLATFORMS.contains(norm)) {
                        valid.add(norm);
                    }
                } catch (Exception ignored) {}
            }
        }
        if (valid.size() >= ORDERED_PLATFORMS.size()) {
            throw new IllegalArgumentException("至少保留 1 个主显招聘平台，不能全部隐藏");
        }
        List<String> list = new ArrayList<>(valid);
        String json = writeJson(list);
        if (configService != null) {
            configService.updateConfig(CONFIG_KEY_HIDDEN_PLATFORMS, json);
        } else {
            inMemoryHidden = List.copyOf(list);
        }
        ScoringWriteLock.markDataMutated();
        return list;
    }

    public synchronized List<String> togglePlatformHidden(String rawPlatform, boolean hidden) {
        String norm = ScoringModels.normalizePlatform(rawPlatform);
        if (!ORDERED_PLATFORMS.contains(norm)) {
            throw new IllegalArgumentException("不支持的招聘平台：" + norm);
        }
        LinkedHashSet<String> current = new LinkedHashSet<>(getHiddenPlatforms());
        if (hidden) current.add(norm);
        else current.remove(norm);
        return setHiddenPlatforms(new ArrayList<>(current));
    }

    /**
     * 列出全部 6 个平台的侧栏显隐描述，供「设置 → 外观与隐私」与侧栏同步渲染。
     */
    public List<Map<String, Object>> listAllPlatformVisibilityDescriptors() {
        List<String> hidden = getHiddenPlatforms();
        Map<String, PlatformCapabilities> capsByPlatform = new HashMap<>();
        if (adapterRegistry != null) {
            for (PlatformCapabilities cap : adapterRegistry.listCapabilities()) {
                if (cap != null && cap.getPlatform() != null) {
                    capsByPlatform.put(cap.getPlatform(), cap);
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String p : ORDERED_PLATFORMS) {
            PlatformCapabilities cap = capsByPlatform.get(p);
            boolean isHidden = hidden.contains(p);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("platform", p);
            item.put("displayName", cap != null ? cap.getDisplayName() : ScoringModels.platformLabel(p));
            item.put("shortLabel", cap != null ? cap.getShortLabel() : ScoringModels.platformShortLabel(p));
            item.put("overseas", cap != null ? cap.isOverseas() : ScoringModels.PLATFORM_WPIN.equals(p));
            item.put("requiresLogin", cap != null ? cap.isRequiresLogin() : !ScoringModels.PLATFORM_SOE.equals(p));
            item.put("hidden", isHidden);
            item.put("enabled", !isHidden);
            out.add(item);
        }
        return out;
    }

    // ==================== 向后兼容旧版可选平台 API ====================

    public List<String> getEnabledOptionalPlatforms() {
        List<String> hidden = getHiddenPlatforms();
        List<String> out = new ArrayList<>();
        for (String p : OPTIONAL_PLATFORM_CATALOG) {
            if (!hidden.contains(p)) out.add(p);
        }
        return out;
    }

    public boolean isOptionalPlatformEnabled(String rawPlatform) {
        return isPlatformVisible(rawPlatform);
    }

    public synchronized List<String> setEnabledOptionalPlatforms(List<String> requested) {
        Set<String> enabledReq = new HashSet<>();
        if (requested != null) {
            for (String item : requested) {
                if (item == null || item.isBlank()) continue;
                try {
                    enabledReq.add(ScoringModels.normalizePlatform(item));
                } catch (Exception ignored) {}
            }
        }
        LinkedHashSet<String> nextHidden = new LinkedHashSet<>(getHiddenPlatforms());
        for (String p : OPTIONAL_PLATFORM_CATALOG) {
            if (enabledReq.contains(p)) nextHidden.remove(p);
            else nextHidden.add(p);
        }
        setHiddenPlatforms(new ArrayList<>(nextHidden));
        return getEnabledOptionalPlatforms();
    }

    public synchronized List<String> toggleOptionalPlatform(String rawPlatform, boolean enabled) {
        togglePlatformHidden(rawPlatform, !enabled);
        return getEnabledOptionalPlatforms();
    }

    public List<Map<String, Object>> listOptionalPlatformDescriptors() {
        return listAllPlatformVisibilityDescriptors();
    }

    private List<String> parsePlatformList(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            List<String> parsed = MAPPER.readValue(raw.trim(), new TypeReference<>() {});
            LinkedHashSet<String> valid = new LinkedHashSet<>();
            for (String item : parsed) {
                if (item == null || item.isBlank()) continue;
                try {
                    String norm = ScoringModels.normalizePlatform(item);
                    if (ORDERED_PLATFORMS.contains(norm)) valid.add(norm);
                } catch (Exception ignored) {}
            }
            if (valid.size() >= ORDERED_PLATFORMS.size()) {
                return null;
            }
            return new ArrayList<>(valid);
        } catch (Exception e) {
            return null;
        }
    }

    private static String writeJson(List<String> list) {
        try {
            return MAPPER.writeValueAsString(list != null ? list : List.of());
        } catch (Exception e) {
            return "[]";
        }
    }
}
