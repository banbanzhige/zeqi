package com.zeqi.worker.service;

import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 单次手动投递的授权。由调用方显式带到控制线程，超时后禁止旧命令发起新的外部操作。 */
public final class DeliveryAttempt {
    // 自动采集在控制线程上逐岗执行。只在新的外发动作前检查冻结，已点击的回执继续核对。
    private static final ThreadLocal<BooleanSupplier> AUTO_SUBMIT = new ThreadLocal<>();

    static <T> T automatic(com.zeqi.worker.scheduler.PlatformMonitorCoordinator.Run run, Supplier<T> action) {
        if (run == null) return action.get();
        var previous = AUTO_SUBMIT.get();
        AUTO_SUBMIT.set(run::maySubmit);
        try { return action.get(); }
        finally {
            if (previous == null) AUTO_SUBMIT.remove();
            else AUTO_SUBMIT.set(previous);
        }
    }

    public static boolean submissionFrozen() {
        var allowed = AUTO_SUBMIT.get();
        return allowed != null && !allowed.getAsBoolean();
    }

    public static boolean awaitingAutomaticReceipt() {
        return AUTO_SUBMIT.get() != null;
    }

    private static final ThreadLocal<DeliveryAttempt> CURRENT = new ThreadLocal<>();
    private final BooleanSupplier cancelled;
    private final Consumer<String> progress;
    private boolean expired;
    private boolean guarded;
    private boolean refused;
    private boolean submitted;
    private boolean textConfirmed;
    private boolean uploading;

    DeliveryAttempt(BooleanSupplier cancelled, Consumer<String> progress) {
        this.cancelled = cancelled;
        this.progress = progress;
    }

    <T> T execute(Supplier<T> operation) {
        var previous = CURRENT.get();
        CURRENT.set(this);
        try { return operation.get(); }
        finally {
            if (previous != null) CURRENT.set(previous);
            else CURRENT.remove();
        }
    }

    public static <T> Callable<T> capture(Callable<T> action) {
        var current = CURRENT.get();
        if (current == null) return action;
        return () -> {
            var previous = CURRENT.get();
            CURRENT.set(current);
            try { return action.call(); }
            finally {
                if (previous != null) CURRENT.set(previous);
                else CURRENT.remove();
            }
        };
    }

    public static void opening() {
        var attempt = CURRENT.get();
        if (attempt == null) return;
        synchronized (attempt) {
            attempt.guarded = true;
            attempt.check();
        }
        attempt.progress.accept("正在打开原岗位");
    }

    private void check() {
        if (expired || cancelled.getAsBoolean()) {
            refused = true;
            throw new CancellationException("本次操作已停止");
        }
    }

    public static void submit(String stage) {
        if (submissionFrozen()) throw new CancellationException("自动投递已进入退出收尾，禁止新的外发");
        var attempt = CURRENT.get();
        if (attempt == null) return;
        synchronized (attempt) {
            attempt.check();
            if (attempt.submitted) throw new CancellationException("请先核对上次申请");
            attempt.submitted = true;
        }
        attempt.progress.accept(stage);
    }

    public static void imageChat() {
        var attempt = CURRENT.get();
        if (attempt == null) return;
        synchronized (attempt) { attempt.textConfirmed = true; }
        attempt.progress.accept("文字已发送，正在进入完整聊天");
    }

    public static void upload() {
        var attempt = CURRENT.get();
        if (attempt == null) return;
        synchronized (attempt) {
            attempt.check();
            if (attempt.uploading) throw new CancellationException("请先核对图片回执");
            attempt.uploading = true;
        }
        attempt.progress.accept("正在上传图片简历");
    }

    public static void receipt() {
        var attempt = CURRENT.get();
        if (attempt != null) attempt.progress.accept("正在等待平台回执");
    }

    synchronized void revoke() { expired = true; }

    synchronized boolean cancelledBeforeClick() {
        return refused && guarded && !submitted;
    }

    synchronized boolean stoppedBeforeSubmit() {
        return !submitted && (expired || cancelled.getAsBoolean());
    }

    /** 已发起文字提交等待回执，或已触发图片上传等待平台回执期间，安全退出不能把等待窗口截短。 */
    synchronized boolean isAwaitingReceipt() {
        return (submitted && !textConfirmed) || uploading;
    }

    /** 图片简历已触发上传，等待平台回执期间无论是安全退出还是停止后续，都保留原回执期限。 */
    synchronized boolean isUploading() {
        return uploading;
    }

    synchronized Map<String, Object> expire() {
        expired = true;
        if (textConfirmed) return Map.of("success", true, "imageResumeStatus", uploading ? "UNCONFIRMED" : "FAILED",
                "message", uploading ? "文字已发送，请核对图简" : "文字已发送，图简未发送");
        if (guarded && !submitted) return Map.of("skipped", true, "message", "已在提交前停止，未发送");
        return Map.of("unconfirmed", true, "message", "未取得可靠回执，请先核对记录，勿重复发送");
    }
}
