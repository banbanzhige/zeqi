package com.zeqi.application.scoring.platform;

import com.zeqi.application.scoring.dto.ScoringModels;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
public final class PlatformMonitorPluginRegistry {
    private final Map<String, PlatformMonitorPlugin> plugins = new LinkedHashMap<>();

    /** Spring 按 @Order 收集。重复注册必须在启动时失败，避免把停止请求转到另一个执行器。 */
    public PlatformMonitorPluginRegistry(List<PlatformMonitorPlugin> ordered) {
        for (var plugin : ordered) {
            String key = plugin.platform();
            if (key == null || !key.matches("[a-z0-9][a-z0-9_-]*") || !key.equals(plugin.capabilities().getPlatform())
                    || !plugin.capabilities().isSupportsMonitor() || plugins.putIfAbsent(key, plugin) != null) {
                throw new IllegalArgumentException("巡检插件未正确声明或重复注册 " + key);
            }
        }
    }

    public Collection<PlatformMonitorPlugin> all() {
        return Collections.unmodifiableCollection(plugins.values());
    }

    public PlatformMonitorPlugin require(String raw) {
        if (raw != null && !raw.isBlank()) {
            var plugin = plugins.get(raw.trim().toLowerCase(Locale.ROOT));
            if (plugin != null) return plugin;
            // 仅旧平台别名需要兼容映射，新插件直接用其注册键。
            plugin = plugins.get(ScoringModels.normalizePlatform(raw));
            if (plugin != null) return plugin;
        }
        throw new IllegalArgumentException("请选择有效的招聘平台");
    }
}
