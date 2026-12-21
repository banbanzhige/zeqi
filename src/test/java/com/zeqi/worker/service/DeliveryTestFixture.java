package com.zeqi.worker.service;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverItemRequest;
import com.zeqi.worker.service.ManualBatchDeliverService.PauseSleeper;

import java.util.Map;
import java.util.function.BooleanSupplier;

final class DeliveryTestFixture {
    private DeliveryTestFixture() {}

    @FunctionalInterface
    interface SingleDeliverInvoker {
        Map<String, Object> deliver(String platform, BatchDeliverItemRequest item);
    }

    @FunctionalInterface
    interface PlatformLimitResolver {
        int resolveLimit(String platform);
    }

    /** 测试专用构造器，支持注入假投递器、上限解析器与零等待睡眠器。 */
    static ManualBatchDeliverService create(
            SingleDeliverInvoker invoker,
            PlatformLimitResolver limitResolver,
            PauseSleeper sleeper,
            long minIntervalMs,
            long maxIntervalMs,
            PlatformJobAdapterRegistry adapterRegistry,
            ApplicationTrackerService trackerService
    ) {
        return new ManualBatchDeliverService(adapterRegistry.listAllAdapters().stream()
                        .map(adapter -> simulatedExecutor(adapter.platform(), invoker, limitResolver)).toList(),
                sleeper, minIntervalMs, maxIntervalMs, adapterRegistry, trackerService);
    }

    private static PlatformDeliveryExecutor simulatedExecutor(String key, SingleDeliverInvoker invoker,
                                                               PlatformLimitResolver limit) {
        // 模拟器没有浏览器点击回调，调用开始后即按已提交处理，超时保持待核对。
        if (ScoringModels.PLATFORM_BOSS.equals(key)) {
            return new PlatformDeliveryExecutors.Greeting(() -> limit.resolveLimit(key), (item, cancelled) -> {
                DeliveryAttempt.submit("正在处理");
                return invoker.deliver(key, item);
            });
        }
        return new PlatformDeliveryExecutor() {
            public String platformKey() { return key; }
            public Integer configuredLimit() { return limit.resolveLimit(key); }
            public int timeoutSeconds() { return 90; }
            public Map<String, Object> deliver(BatchDeliverItemRequest item, BooleanSupplier cancelled) {
                DeliveryAttempt.submit("正在处理");
                return invoker.deliver(key, item);
            }
        };
    }
}
