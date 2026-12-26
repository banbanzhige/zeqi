package com.zeqi.worker.manager;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Request;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;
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

    private record Scope(PlaywrightManager manager, String platform, long generation, BooleanSupplier stopped, AtomicBoolean ended) {
        void check() {
            if (ended.get() || Thread.currentThread().isInterrupted() || stopped.getAsBoolean() || manager.sessionGeneration(platform) != generation) {
                throw new CancellationException("采集已停止或账号已变化");
            }
        }
    }
    private static final ThreadLocal<Scope> ACTIVE = new ThreadLocal<>();

    static <T> T run(PlaywrightManager manager, String platform, BooleanSupplier stopped, Supplier<T> action) {
        if (manager.onPlaywrightThread() || ACTIVE.get() != null) throw new IllegalStateException("只读采集需要独立执行线程");
        ACTIVE.set(new Scope(manager, platform, manager.sessionGeneration(platform), stopped, new AtomicBoolean()));
        try {
            checkActive();
            return action.get();
        }
        finally {
            ACTIVE.get().ended().set(true);
            ACTIVE.remove();
        }
    }

    public static boolean active() { return ACTIVE.get() != null; }

    /** 在平台线程捕获，长定位结束后可在实际点击前再次核对停止、会话与轮次。 */
    public static Runnable guard() {
        var scope = ACTIVE.get();
        return scope == null ? () -> {} : scope::check;
    }

    public static void checkActive() {
        var scope = ACTIVE.get();
        if (scope != null) scope.check();
    }

    public static void searchText(Page page, String url, Runnable reset, Predicate<String> matches,
                                  BiConsumer<String, String> sink, Runnable loaded) {
        searchText(page, url, reset, (method, address) -> matches.test(address), sink, loaded);
    }

    public static void searchText(Page page, String url, Runnable reset, BiPredicate<String, String> matches,
                                  BiConsumer<String, String> sink, Runnable loaded) {
        checkActive();
        reset.run();
        var capture = new Capture(page, matches, true);
        capture.perform(() -> startNavigation(page, url), 30, 2000, sink);
        checkActive();
        loaded.run();
    }

    public static boolean clickText(Page page, Supplier<Boolean> action, Predicate<String> matches,
                                    BiConsumer<String, String> sink, int settleMillis) {
        return clickText(page, action, (method, url) -> matches.test(url), sink, settleMillis);
    }

    public static boolean clickText(Page page, Supplier<Boolean> action, BiPredicate<String, String> matches,
                                    BiConsumer<String, String> sink, int settleMillis) {
        return new Capture(page, matches, false).perform(action, 0, settleMillis, sink);
    }

    public static int navigate(Page page, String url, int seconds) {
        var capture = new Capture(page, null, true);
        capture.perform(() -> startNavigation(page, url), seconds, 0, null);
        return capture.status;
    }

    private static boolean startNavigation(Page page, String url) {
        page.evaluate("url => { setTimeout(() => location.assign(url), 0) }", url);
        return true;
    }

    private record Payload(String url, String body) {}

    /** 每次导航或点击单独登记请求。控制线程独占请求与响应，平台线程只收到文本快照。 */
    private static final class Capture {
        private final Page page;
        private final BiPredicate<String, String> matches;
        private final boolean navigation;
        private final Set<Request> pending = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<Request> finished = new ArrayList<>();
        private final AtomicBoolean ready = new AtomicBoolean();
        private boolean attached;
        private boolean navigated;
        private int status;
        private Request document;

        private final Consumer<Request> start = this::onRequest;
        private final Consumer<Request> finish = this::onFinished;
        private final Consumer<Request> fail = pending::remove;
        private final Consumer<Response> response = this::onResponse;
        private final Consumer<Page> dom = ignored -> { if (attached && navigated) ready.set(true); };

        Capture(Page page, BiPredicate<String, String> matches, boolean navigation) {
            this.page = page;
            this.matches = matches;
            this.navigation = navigation;
        }

        private void onRequest(Request request) {
            if (!attached) return;
            // [PIT-01] 请求回调只读本地元信息，不调阻塞 RPC，避免响应重入（2026-12-21 真机实证）。
            try {
                if (navigation && request.isNavigationRequest() && "document".equals(request.resourceType())
                        && request.frame() == page.mainFrame()) {
                    document = request;
                    navigated = true;
                }
                if (matches != null && (!navigation || navigated)
                        && ("xhr".equals(request.resourceType()) || "fetch".equals(request.resourceType()))
                        && matches.test(request.method(), request.url())) pending.add(request);
            } catch (RuntimeException detachedFrame) {
                // 已脱离页面的请求不作为本次操作的证据。
            }
        }

        private void onResponse(Response result) {
            if (!attached) return;
            var request = result.request();
            if (document != null && request == document) status = result.status();
            if (pending.contains(request) && !jsonSuccess(result)) pending.remove(request);
        }

        private void onFinished(Request request) {
            if (attached && pending.remove(request)) {
                finished.add(request);
                if (!navigation) ready.set(true);
            }
        }

        private void attach() {
            attached = true;
            page.onRequest(start);
            page.onRequestFinished(finish);
            page.onRequestFailed(fail);
            page.onResponse(response);
            if (navigation) {
                page.onDOMContentLoaded(dom);
            }
        }

        private void detach() {
            if (!attached) return;
            attached = false;
            pending.clear();
            page.offRequest(start);
            page.offRequestFinished(finish);
            page.offRequestFailed(fail);
            page.offResponse(response);
            if (navigation) {
                page.offDOMContentLoaded(dom);
            }
        }

        private static boolean jsonSuccess(Response result) {
            if (result.status() != 200) return false;
            String type = result.headers().get("content-type");
            return type == null || type.isBlank() || type.toLowerCase(java.util.Locale.ROOT).contains("json");
        }

        private Payload payload(int index) {
            // requestFinished 后再取正文，每次派发只读取一条，避免在浏览器事件栈里解析或等待。
            var result = finished.get(index).response();
            if (result == null || !jsonSuccess(result)) return null;
            return new Payload(result.url(), result.text());
        }

        boolean perform(Supplier<Boolean> action, int seconds, int settleMillis, BiConsumer<String, String> sink) {
            var scope = ACTIVE.get();
            if (scope == null) throw new IllegalStateException("需要后台巡检上下文");
            scope.manager().beginEventWait();
            try {
                if (!read(() -> {
                    if (scope.manager().protectedReadPage(scope.platform(), page)) {
                        throw new CancellationException("采集页已转为用户页面");
                    }
                    attach();
                    scope.check();
                    return action.get();
                })) return false;

                long deadline = System.nanoTime() + (navigation ? TimeUnit.SECONDS.toNanos(seconds)
                        : TimeUnit.MILLISECONDS.toNanos(settleMillis));
                while (!ready.get() && System.nanoTime() < deadline) {
                    read(() -> {
                        if (page.isClosed()) throw new IllegalStateException("后台采集页已关闭");
                        page.waitForTimeout(15);
                        return null;
                    });
                }
                if (navigation && !ready.get()) throw new IllegalStateException("搜索页加载超时，本轮已停止");
                if (navigation && settleMillis > 0) {
                    // 等待首屏渲染时仍需推进事件循环，不能因为只有一个平台活动而漏掉 XHR。
                    long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settleMillis);
                    do {
                        pause(page, 60);
                        read(() -> { page.waitForTimeout(10); return null; });
                    } while (System.nanoTime() < until);
                }
                if (navigation && matches != null && settleMillis > 0) {
                    // 若固定首屏等待结束时匹配接口仍未到达或仍在途，在解绑监听前补等最多 1800ms，收到即提前结束。
                    long graceUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1800);
                    while (System.nanoTime() < graceUntil) {
                        boolean satisfied = read(() -> {
                            if (page.isClosed()) throw new IllegalStateException("后台采集页已关闭");
                            if (!finished.isEmpty() && pending.isEmpty()) return true;
                            page.waitForTimeout(15);
                            return !finished.isEmpty() && pending.isEmpty();
                        });
                        if (satisfied) break;
                        pause(page, 45);
                    }
                }
                int count = read(() -> {
                    if (page.isClosed()) throw new IllegalStateException("后台采集页已关闭");
                    detach();
                    return finished.size();
                });
                for (int i = 0; i < count; i++) {
                    int index = i;
                    Payload data = read(() -> payload(index));
                    checkActive();
                    if (data != null) sink.accept(data.url(), data.body());
                }
                checkActive();
                return true;
            } finally {
                try {
                    // 超时放行但不 cancel 解绑命令：控制线程恢复后仍会卸载监听器，避免残留监听泄露。
                    scope.manager().runCleanupOnPlaywrightBounded("background-read-detach", java.time.Duration.ofSeconds(10), this::detach);
                } finally {
                    scope.manager().endEventWait();
                }
            }
        }
    }

    public static <T> T read(Supplier<T> command) {
        Scope scope = ACTIVE.get();
        if (scope == null) return command.get(); // 兼容已经在控制线程执行的独占读取
        scope.check();
        return scope.manager().callOnPlaywrightBounded("background-read", java.time.Duration.ofSeconds(60), () -> {
            scope.check();
            return command.get();
        });
    }

    public static void close(Page page) {
        close(page, java.time.Duration.ofSeconds(10));
    }

    static void close(Page page, java.time.Duration waitBudget) {
        if (page == null) return;
        var scope = ACTIVE.get();
        if (scope == null) { page.close(); return; }
        // 超时放行但不 cancel 回收命令：控制线程恢复后仍会自动关闭临时页并移出 temporaryReads。
        scope.manager().runCleanupOnPlaywrightBounded("background-read-close", waitBudget,
                () -> scope.manager().closeReadPage(scope.platform(), page));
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
            if (scope != null) {
                scope.manager().runCleanupOnPlaywrightBounded("background-read-eval-cleanup", java.time.Duration.ofSeconds(5), () -> {
                    if (!page.isClosed()) {
                        try { page.evaluate("id => { delete window[id] }", key); }
                        catch (RuntimeException ignored) {}
                    }
                });
            }
        }
    }
}
