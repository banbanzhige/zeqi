package com.zeqi.worker.manager;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 一轮只读采集的派发边界。页面和请求对象仅在控制线程上解引用。 */
public final class ReadOnlyBrowserSteps {
    /** 已捕获到目标请求，但请求失败或返回非 2xx HTTP 状态码。 */
    public static final class ResponseFailedException extends IllegalStateException {
        private final int status;

        public ResponseFailedException(String message, int status) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /** 已捕获到目标请求，但在预算内未收到响应完成（区别于未发出匹配请求）。 */
    public static final class RequestTimedOutException extends TimeoutException {
        public RequestTimedOutException(String message) {
            super(message);
        }
    }

    private final PlaywrightManager manager;
    private final PlatformMonitorCoordinator.Run run;
    private final BooleanSupplier stopped;
    private final LongSupplier clock;
    private final long session;

    public ReadOnlyBrowserSteps(PlaywrightManager manager, PlatformMonitorCoordinator.Run run, BooleanSupplier stopped) {
        this(manager, run, stopped, System::nanoTime);
    }

    ReadOnlyBrowserSteps(PlaywrightManager manager, PlatformMonitorCoordinator.Run run,
                         BooleanSupplier stopped, LongSupplier clock) {
        this(manager, run, stopped, clock, manager.sessionGeneration(run.platform()));
    }

    public ReadOnlyBrowserSteps(PlaywrightManager manager, PlatformMonitorCoordinator.Run run,
                                BooleanSupplier stopped, long session) {
        this(manager, run, stopped, System::nanoTime, session);
    }

    private ReadOnlyBrowserSteps(PlaywrightManager manager, PlatformMonitorCoordinator.Run run,
                                 BooleanSupplier stopped, LongSupplier clock, long session) {
        this.session = session;
        this.manager = manager;
        this.run = run;
        this.stopped = stopped;
        this.clock = clock;
    }

    private boolean cancelled() {
        return !run.ownsBrowser() || stopped.getAsBoolean() || manager.sessionGeneration(run.platform()) != session;
    }

    private void checkActive() {
        if (cancelled() || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("本轮采集已停止");
        }
    }

    public void navigate(Page page, String url) {
        checkActive();
        BackgroundReads.run(manager, run.platform(), this::cancelled,
                () -> BackgroundReads.navigate(page, url, 45));
    }

    private static final Duration STEP_CALL_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration CLEANUP_CALL_TIMEOUT = Duration.ofSeconds(10);

    public <T> T call(Supplier<T> action) {
        checkActive();
        return manager.callOnPlaywrightBounded("readonly-step", STEP_CALL_TIMEOUT, () -> {
            checkActive();
            return action.get();
        });
    }

    // 解绑监听不受停止标志与中断态影响；超时仅放行调用方但不 cancel 已入队的清理命令，控制线程恢复后仍会自动解绑。
    public void cleanup(Runnable detach) {
        cleanup(detach, CLEANUP_CALL_TIMEOUT);
    }

    void cleanup(Runnable detach, Duration waitBudget) {
        manager.runCleanupOnPlaywrightBounded("readonly-cleanup", waitBudget, detach);
    }

    /**
     * 在本次动作之后开始的请求中认领一个 GET。正文下载期间只派发短消息循环，
     * 由平台线程排下一步，其他已入队命令可先执行。无等待时不提交空转任务。
     */
    public String readAfterAction(Page page, Predicate<String> matches, Runnable action, Duration budget)
            throws TimeoutException {
        return readAfterAction(page, matches, action, budget, () -> false);
    }

    public String readAfterAction(Page page, Predicate<String> matches, Runnable action, Duration budget,
                                  BooleanSupplier pageRequiresAttention) throws TimeoutException {
        if (manager.onPlaywrightThread()) throw new IllegalStateException("控制线程不能等待采集结果");
        checkActive();
        long deadline = clock.getAsLong() + budget.toNanos();
        var event = new GetEvent(matches);
        manager.beginEventWait();
        try {
            manager.callOnPlaywrightBounded("readonly-action", STEP_CALL_TIMEOUT, () -> {
                checkActive();
                if (expired(deadline)) return null;
                if (page.isClosed()) throw new IllegalStateException("采集页面已关闭");
                event.attach(page);
                checkActive();
                if (!expired(deadline)) action.run();
                return null;
            });
            while (!expired(deadline)) {
                String result = call(() -> {
                    if (page.isClosed()) throw new IllegalStateException("采集页面已关闭");
                    if (!event.finished && !expired(deadline)) {
                        page.waitForTimeout(Math.min(20, Math.max(1, (deadline - clock.getAsLong()) / 1_000_000)));
                    }
                    if (pageRequiresAttention.getAsBoolean()) throw new IllegalStateException("当前页面需要处理");
                    if (event.failure != null) throw event.failure;
                    if (!event.finished || expired(deadline)) return null;
                    var response = event.target.response();
                    if (response == null || !response.ok()) {
                        int code = response != null ? response.status() : -1;
                        throw new ResponseFailedException("未取得有效的岗位响应", code);
                    }
                    return response.text();
                });
                if (result != null && !expired(deadline)) return result;
            }
            if (event.matched) {
                throw new RequestTimedOutException("目标岗位请求响应超时");
            }
            throw new TimeoutException("等待岗位响应超时");
        } finally {
            try {
                cleanup(() -> event.detach(page));
            } finally {
                manager.endEventWait();
            }
        }
    }

    private boolean expired(long deadline) {
        return clock.getAsLong() - deadline >= 0;
    }

    // 每次操作各用一组监听，只在控制线程读写。旧请求完成时不能命中新操作。
    private static final class GetEvent {
        private final Consumer<Request> started;
        private Request target;
        private volatile boolean matched;
        private boolean active;
        private boolean finished;
        private RuntimeException failure;
        private final Consumer<Request> completed = request -> {
            if (active && request == target) finished = true;
        };
        private final Consumer<Request> failed = request -> {
            if (active && request == target) failure = new ResponseFailedException("岗位请求未完成", -1);
        };

        GetEvent(Predicate<String> matches) {
            started = request -> {
                if (!active || target != null || failure != null) return;
                try {
                    if ("GET".equalsIgnoreCase(request.method()) && matches.test(request.url())) {
                        target = request;
                        matched = true;
                    }
                } catch (RuntimeException e) {
                    failure = e;
                }
            };
        }

        void attach(Page page) {
            active = true;
            page.onRequest(started);
            page.onRequestFinished(completed);
            page.onRequestFailed(failed);
        }

        void detach(Page page) {
            if (!active) return;
            active = false;
            try {
                page.offRequest(started);
            } finally {
                try {
                    page.offRequestFinished(completed);
                } finally {
                    page.offRequestFailed(failed);
                }
            }
        }
    }
}
