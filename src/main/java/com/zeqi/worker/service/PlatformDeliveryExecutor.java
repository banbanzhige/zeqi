package com.zeqi.worker.service;

import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverItemRequest;

import java.util.Map;
import java.util.function.BooleanSupplier;

/** 站内投递扩展点。每个平台只注册一次，队列负责账号、浏览器独占、超时与落账。 */
public interface PlatformDeliveryExecutor {
    String platformKey();

    /** 每次受理和轮到发送时重新读取，空值采用安全默认值。 */
    Integer configuredLimit();

    int timeoutSeconds();

    default boolean supportsRepeatChat() { return false; }

    default void validateConfirmation(BatchDeliverItemRequest options, ResumeResolutionService resumes) {}

    /**
     * options 是用户确认时的不可变请求。平台在实际提交点仍须调用 DeliveryAttempt.submit，
     * 原样返回主回执与独立副回执（例如 imageResumeStatus），不得在此重试。
     */
    Map<String, Object> deliver(BatchDeliverItemRequest options, BooleanSupplier cancelled);
}
