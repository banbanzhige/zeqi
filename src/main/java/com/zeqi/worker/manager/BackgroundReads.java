package com.zeqi.worker.manager;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Request;
import java.util.function.Consumer;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 平台线程只持有不透明页引用。单次读操作回到所属浏览器线程，页面网络等待不占住它。 */
public final class BackgroundReads {
    private BackgroundReads() {}

    private record Scope(PlaywrightManager manager, String platform, long generation, BooleanSupplier stopped) {
        void check() {
            if (stopped.getAsBoolean() || manager.sessionGeneration(platform) != generation) {
                throw new CancellationException("采集已停止或账号已变化");
            }
        }
    }
    private static final ThreadLocal<Scope> ACTIVE = new ThreadLocal<>();

    static <T> T run(PlaywrightManager manager, String platform, BooleanSupplier stopped, Supplier<T> action) {
        if (manager.onPlaywrightThread() || ACTIVE.get() != null) throw new IllegalStateException("只读采集需要独立执行线程");
        ACTIVE.set(new Scope(manager, platform, manager.sessionGeneration(platform), stopped));
        try { return action.get(); }
        finally { ACTIVE.remove(); }
    }

    public static boolean active() { return ACTIVE.get() != null; }

    /** 首屏导航与固定等待让出控制线程。旧页面的请求即使迟到也不进入新查询缓存。 */
    public static void search(Page page, String url, Runnable reset, Consumer<Response> response, Runnable loaded) {
        navigateAndRead(page, url, reset, response, loaded, 30, 2000);
    }

    public static int navigate(Page page, String url, int seconds) {
        return navigateAndRead(page, url, () -> {}, null, () -> {}, seconds, 0);
    }

    private static int navigateAndRead(Page page, String url, Runnable reset, Consumer<Response> response,
                                       Runnable loaded, int seconds, int settleMillis) {
        var scope = ACTIVE.get();
        if (scope == null) throw new IllegalStateException("需要后台巡检上下文");
        var status = new java.util.concurrent.atomic.AtomicInteger();
        Consumer<Response> document = result -> {
            try {
                var request = result.request();
                if (request.isNavigationRequest() && "document".equals(request.resourceType())
                        && request.frame() == page.mainFrame()) status.set(result.status());
            } catch (RuntimeException ignored) { /* 旧框架失效时不推断 HTTP 成功。 */ }
        };
        var requests = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Request, Boolean>());
        var ready = new java.util.concurrent.atomic.AtomicBoolean();
        var navigated = new java.util.concurrent.atomic.AtomicBoolean();
        var failed = new java.util.concurrent.atomic.AtomicBoolean();
        Consumer<Request> start = request -> {
            try {
                if (request.isNavigationRequest() && "document".equals(request.resourceType())
                        && request.frame() == page.mainFrame()) navigated.set(true);
            } catch (RuntimeException inactive) { return; }
            if (response != null && navigated.get() && ("xhr".equals(request.resourceType()) || "fetch".equals(request.resourceType()))) {
                requests.add(request);
            }
        };
        Consumer<Request> finish = request -> {
            if (!requests.remove(request)) return;
            try {
                var result = request.response();
                if (result != null) response.accept(result);
            } catch (RuntimeException e) { failed.set(true); }
        };
        Consumer<Request> fail = requests::remove;
        Consumer<Page> dom = ignored -> { if (navigated.get()) ready.set(true); };
        scope.manager().beginEventWait();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        boolean completed = false;
        try {
            read(() -> {
                reset.run();
                page.onRequest(start);
                page.onResponse(document);
                page.onRequestFinished(finish);
                page.onRequestFailed(fail);
                page.onDOMContentLoaded(dom);
                page.evaluate("url => { setTimeout(() => location.assign(url), 0) }", url);
                return null;
            });
            while (!ready.get()) {
                if (System.nanoTime() >= deadline) throw new IllegalStateException("搜索页加载超时，本轮已停止");
                read(() -> {
                    if (page.isClosed()) throw new IllegalStateException("后台采集页已关闭");
                    page.waitForTimeout(20);
                    return null;
                });
            }
            if (settleMillis > 0) pause(page, settleMillis);
            read(() -> {
                if (failed.get()) throw new IllegalStateException("本轮搜索响应无法确认");
                if (page.isClosed()) throw new IllegalStateException("后台采集页已关闭");
                return null;
            });
            completed = true;
        } finally {
            boolean interrupted = Thread.interrupted();
            try {
                scope.manager().runOnPlaywright(() -> {
                    requests.clear();
                    page.offRequest(start);
                    page.offResponse(document);
                    page.offRequestFinished(finish);
                    page.offRequestFailed(fail);
                    page.offDOMContentLoaded(dom);
                });
            } finally {
                scope.manager().endEventWait();
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        if (completed) loaded.run();
        return status.get();
    }

    public static <T> T read(Supplier<T> command) {
        Scope scope = ACTIVE.get();
        if (scope == null) return command.get(); // 兼容已经在控制线程执行的独占读取
        return scope.manager().callOnPlaywright(() -> {
            scope.check();
            return command.get();
        });
    }

    public static void close(Page page) {
        if (page == null) return;
        var scope = ACTIVE.get();
        if (scope == null) { page.close(); return; }
        boolean interrupted = Thread.interrupted();
        try { scope.manager().runOnPlaywright(() -> { if (!page.isClosed()) page.close(); }); }
        finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    public static void pause(Page page, int millis) {
        if (ACTIVE.get() == null) { page.waitForTimeout(millis); return; }
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        while (true) {
            ACTIVE.get().check();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return;
            try { TimeUnit.NANOSECONDS.sleep(Math.min(remaining, 100_000_000L)); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("已停止采集");
            }
        }
    }

    /** 脚本仅来自同源只读适配器。URL 和查询参数通过独立参数传递，响应只读一次。 */
    public static Object evaluate(Page page, String script, Object arg) {
        if (ACTIVE.get() == null) return page.evaluate(script, arg);
        String key = "__zeqiRead" + UUID.randomUUID().toString().replace("-", "");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18);
        String start = "([id, arg]) => { const run = (" + script + ");"
                + "const cell = {done:false}; window[id] = cell;"
                + "run(arg).then(value => {cell.value=value; cell.done=true}, () => {cell.done=true}); }";
        read(() -> page.evaluate(start, List.of(key, arg)));
        try {
            while (System.nanoTime() < deadline) {
                pause(page, 65);
                Object raw = read(() -> page.evaluate("id => { const c=window[id];"
                        + "if(!c) return {lost:true}; if(!c.done) return null;"
                        + "delete window[id]; return {value:c.value}; }", key));
                if (raw instanceof Map<?, ?> response) return response.get("value");
            }
            return null;
        } finally {
            var scope = ACTIVE.get();
            if (!Thread.currentThread().isInterrupted()) {
                scope.manager().runOnPlaywright(() -> {
                    if (!page.isClosed()) page.evaluate("id => { delete window[id] }", key);
                });
            }
        }
    }
}
