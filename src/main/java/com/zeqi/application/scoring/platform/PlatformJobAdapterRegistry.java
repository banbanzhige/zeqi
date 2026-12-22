package com.zeqi.application.scoring.platform;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 招聘平台适配器注册中心。
 */
@Component
public class PlatformJobAdapterRegistry {

    private final Map<String, PlatformJobAdapter> adapters = new LinkedHashMap<>();

    @Autowired
    public PlatformJobAdapterRegistry(List<PlatformJobAdapter> adapterList) {
        if (adapterList != null) {
            for (PlatformJobAdapter adapter : adapterList) {
                if (adapter != null && adapter.platform() != null) {
                    String key = registeredKey(adapter.platform());
                    if (adapters.putIfAbsent(key, adapter) != null) {
                        throw new IllegalArgumentException("平台适配器重复注册: " + key);
                    }
                }
            }
        }
    }

    public PlatformJobAdapter getRequired(String platform) {
        String key = resolveKey(platform);
        PlatformJobAdapter adapter = adapters.get(key);
        if (adapter == null) {
            throw new IllegalArgumentException("平台适配器未注册: " + key);
        }
        return adapter;
    }

    public Optional<PlatformJobAdapter> find(String platform) {
        if (platform == null || platform.isBlank()) {
            return Optional.ofNullable(adapters.get(ScoringModels.PLATFORM_BOSS));
        }
        try {
            return Optional.ofNullable(adapters.get(resolveKey(platform)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public List<PlatformCapabilities> listCapabilities() {
        List<PlatformCapabilities> result = new ArrayList<>();
        for (String p : adapters.keySet()) {
            PlatformJobAdapter adapter = adapters.get(p);
            if (adapter != null) {
                result.add(adapter.capabilities());
            }
        }
        return result;
    }

    public List<PlatformJobAdapter> listAllAdapters() {
        List<PlatformJobAdapter> result = new ArrayList<>();
        for (String p : adapters.keySet()) {
            PlatformJobAdapter adapter = adapters.get(p);
            if (adapter != null) {
                result.add(adapter);
            }
        }
        return result;
    }

    private static String registeredKey(String platform) {
        if (platform == null || platform.isBlank()) throw new IllegalArgumentException("缺少平台标识");
        String key = platform.trim().toLowerCase(Locale.ROOT);
        if (!key.matches("[a-z0-9][a-z0-9_-]*")) throw new IllegalArgumentException("无效平台标识");
        try { return ScoringModels.normalizePlatform(key); }
        catch (IllegalArgumentException unknown) { return key; }
    }

    public String resolveKey(String platform) {
        if (platform == null || platform.isBlank()) return ScoringModels.PLATFORM_BOSS;
        String key = platform.trim().toLowerCase(Locale.ROOT);
        return adapters.containsKey(key) ? key : ScoringModels.normalizePlatform(platform);
    }

    public List<BossJobDataEntity> listScoringViews(String platform) {
        List<CanonicalJob> jobs = getRequired(platform).listAllJobs();
        List<BossJobDataEntity> views = new ArrayList<>(jobs.size());
        for (CanonicalJob job : jobs) {
            views.add(job.toScoringView());
        }
        return views;
    }

    public BossJobDataEntity getScoringViewById(String platform, Long id) {
        if (id == null) return null;
        CanonicalJob job = getRequired(platform).getJobById(id);
        return job != null ? job.toScoringView() : null;
    }
}
