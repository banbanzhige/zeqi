package com.zeqi.worker.service;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverItemRequest;
import com.zeqi.worker.wpin.WpinMonitorScheduler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 平台保留各自的浏览器流程、回执判定和等待预算。外链平台不注册执行器。 */
@Configuration(proxyBeanMethods = false)
class PlatformDeliveryExecutors {
    @Bean
    PlatformDeliveryExecutor bossDeliveryExecutor(BossJobService jobs, BossService settings) {
        return new Greeting(() -> {
            var config = settings.getFirstConfig();
            return config == null ? null : config.getManualBatchDeliverLimit();
        }, (item, cancelled) -> jobs.deliverSingleJob(item.jobId(), item.customGreeting(), item.sendImgResume(),
                item.allowRepeatChat(), item.resumeId(), item.trackId(), item.expectedResume(), cancelled));
    }

    @Bean
    PlatformDeliveryExecutor zhilianDeliveryExecutor(ZhilianJobService jobs, ZhilianService settings) {
        return new Direct(ScoringModels.PLATFORM_ZHILIAN, 45, () -> {
            var config = settings.getFirstConfig();
            return config == null ? null : config.getManualBatchDeliverLimit();
        }, jobs::deliverSingleJob);
    }

    @Bean
    PlatformDeliveryExecutor liepinDeliveryExecutor(LiepinJobService jobs, LiepinService settings) {
        return new Direct(ScoringModels.PLATFORM_LIEPIN, 90, () -> {
            var config = settings.getFirstConfig();
            return config == null ? null : config.getManualBatchDeliverLimit();
        }, jobs::deliverSingleJob);
    }

    @Bean
    PlatformDeliveryExecutor job51DeliveryExecutor(Job51JobService jobs, Job51Service settings) {
        return new Direct(ScoringModels.PLATFORM_JOB51, 75, () -> {
            var config = settings.getFirstConfig();
            return config == null ? null : config.getManualBatchDeliverLimit();
        }, jobs::deliverSingleJob);
    }

    @Bean
    PlatformDeliveryExecutor wpinDeliveryExecutor(WpinMonitorScheduler jobs, WpinService settings) {
        return new Direct(ScoringModels.PLATFORM_WPIN, 90, () -> settings.getConfig().getManualBatchDeliverLimit(),
                jobs::deliverSingleJob);
    }

    private record Direct(String platformKey, int timeoutSeconds, Supplier<Integer> limit,
                          BiFunction<Long, BooleanSupplier, Map<String, Object>> action) implements PlatformDeliveryExecutor {
        public Integer configuredLimit() { return limit.get(); }

        public Map<String, Object> deliver(BatchDeliverItemRequest item, BooleanSupplier cancelled) {
            return action.apply(item.jobId(), cancelled);
        }
    }

    record Greeting(Supplier<Integer> limit,
                    BiFunction<BatchDeliverItemRequest, BooleanSupplier, Map<String, Object>> action)
            implements PlatformDeliveryExecutor {
        public String platformKey() { return ScoringModels.PLATFORM_BOSS; }
        public int timeoutSeconds() { return 180; }
        public Integer configuredLimit() { return limit.get(); }
        public boolean supportsRepeatChat() { return true; }

        public void validateConfirmation(BatchDeliverItemRequest item, ResumeResolutionService resumes) {
            if (item.customGreeting() == null || item.customGreeting().isBlank()) {
                throw new IllegalArgumentException("请确认开场白正文");
            }
            if (item.expectedResume() == null || item.expectedResume().source() == null || item.expectedResume().source().isBlank()) {
                throw new IllegalArgumentException("请先重新预览简历再发送");
            }
            if (resumes != null) {
                var context = new ResumeResolutionService.ResumeContext(item.resumeId(), platformKey(),
                        item.jobId(), null, null, item.trackId() == null ? null : String.valueOf(item.trackId()));
                resumes.resolve(context).confirmPreview(item.expectedResume(), item.sendImgResume());
            }
        }

        public Map<String, Object> deliver(BatchDeliverItemRequest item, BooleanSupplier cancelled) {
            return action.apply(item, cancelled);
        }
    }
}
