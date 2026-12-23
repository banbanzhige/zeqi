package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformMonitorPluginRegistry;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ThreadLocalRandom;

/** 账号从开始到业务收尾串行。页面收尾后可以提前归还浏览器，保留账号和升级保护。 */
@Component
public class PlatformMonitorCoordinator {

    private static final DateTimeFormatter HHMM_FMT = DateTimeFormatter.ofPattern("H:mm")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);
    private final Map<String, Run> accounts = new LinkedHashMap<>();
    private volatile Capacity policy;
    private com.zeqi.application.service.ConfigService settings;
    private static final String CAPACITY_KEY = "TASK_BROWSER_CONCURRENCY";
    public record Capacity(String mode, int limit) {}
    private record WaitEntry(Object owner, String key) {}
    private final java.util.ArrayDeque<WaitEntry> waiters = new java.util.ArrayDeque<>();
    private long sequence;

    public PlatformMonitorCoordinator() {
        policy = new Capacity("ALL", 6);
    }

    // 兼容操作继续独占。只有逐步派发的读取可以共用浏览器。
    PlatformMonitorCoordinator(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("浏览器容量必须大于 0");
        this.policy = new Capacity("CUSTOM", capacity);
    }

    @org.springframework.beans.factory.annotation.Autowired
    void restoreCapacity(@org.springframework.context.annotation.Lazy com.zeqi.application.service.ConfigService config) {
        settings = config;
        var value = settings.getConfigValue(CAPACITY_KEY);
        if ("ALL".equals(value)) policy = new Capacity("ALL", 6);
        else if ("AUTO".equals(value)) policy = new Capacity("AUTO", 1);
        else if (value != null && value.matches("[1-6]")) policy = new Capacity("CUSTOM", Integer.parseInt(value));
    }

    public void configureCapacity(Capacity request) {
        if (request == null || request.mode() == null || !java.util.Set.of("AUTO", "ALL", "CUSTOM").contains(request.mode())
                || ("CUSTOM".equals(request.mode()) && (request.limit() < 1 || request.limit() > 6))) {
            throw new IllegalArgumentException("请选择自动、全部并行或 1～6 个平台");
        }
        boolean manual = "CUSTOM".equals(request.mode());
        var next = new Capacity(request.mode(), manual ? request.limit() : "ALL".equals(request.mode()) ? 6 : 1);
        if (settings == null) policy = next;
        else settings.batchUpdateConfigs(Map.of(CAPACITY_KEY, manual ? Integer.toString(next.limit()) : next.mode()),
                () -> policy = next);
    }

    private int capacity() {
        return policy.limit();
    }

    private boolean maintenanceFrozen;
    private boolean shutdownRequested;
    private BooleanSupplier exitFrozen = () -> false;
    private boolean browserMaintenanceLocked;
    private int foregroundBrowserOperations;
    private int activeAnalysisTasks;
    private int deliveryBatches;

    /** 在受理写库前登记，覆盖等待、条间停顿、超时后的底层收尾。 */
    public synchronized boolean beginDeliveryBatch() {
        if (maintenanceFrozen || browserMaintenanceLocked) return false;
        deliveryBatches++;
        return true;
    }

    public synchronized void endDeliveryBatch() {
        if (deliveryBatches <= 0) throw new IllegalStateException("投递批次已释放");
        deliveryBatches--;
    }

    public synchronized boolean hasDeliveries() { return deliveryBatches > 0; }

    public record ActiveTrackInfo(String platform, Long trackId, String trackName) {}

    /** SCAN 可自动外发。仅因排序/期望等需要独占的只读巡检单独标识。 */
    public enum Operation { LEGACY, SCAN, EXCLUSIVE_READ, READ_ONLY_STEP, DELIVERY }

    private final ThreadLocal<Run> deliveryOwner = new ThreadLocal<>();

    /** 领取前预留账号和浏览器。仅当前执行线程可以沿用该名额，实际调用返回后才释放。 */
    public <T> T withDeliverySlot(Run run, java.util.function.Supplier<T> action) {
        if (run == null || run.operation != Operation.DELIVERY || !run.ownsBrowser() || deliveryOwner.get() != null) {
            throw new IllegalStateException("本次投递名额已失效");
        }
        deliveryOwner.set(run);
        try { return action.get(); }
        finally { deliveryOwner.remove(); }
    }

    public synchronized boolean deliveryBusy(String platform) {
        return hasAnyEligibleWaiter() || isAccountBusy(platform) || isBrowserInUse();
    }

    public record Activity(String platform, long runId, Operation operation, boolean usingBrowser,
                           ActiveTrackInfo track) {}

    public final class Run implements AutoCloseable {
        private final String platform;
        private final long id;
        private final Operation operation;
        private boolean usingBrowser = true;
        private boolean stopAfterReceipt;

        public boolean maySubmit() {
            synchronized (PlatformMonitorCoordinator.this) {
                return operation == Operation.SCAN && ownsBrowser() && !stopAfterReceipt
                        && !shutdownRequested && !exitFrozen.getAsBoolean();
            }
        }
        public boolean outbound() { return operation == Operation.SCAN; }
        private ActiveTrackInfo track;

        private Run(String platform, Operation operation) {
            this.platform = platform;
            this.operation = operation;
            this.id = ++sequence;
        }

        public String platform() { return platform; }

        public boolean sharedRead() { return operation == Operation.READ_ONLY_STEP; }

        public boolean ownsBrowser() {
            synchronized (PlatformMonitorCoordinator.this) {
                return usingBrowser && accounts.get(platform) == this;
            }
        }

        public void setTrack(Long trackId, String name) {
            synchronized (PlatformMonitorCoordinator.this) {
                if (ownsBrowser()) track = trackId == null ? null : new ActiveTrackInfo(platform, trackId, name);
            }
        }

        public void releaseBrowser() {
            synchronized (PlatformMonitorCoordinator.this) {
                usingBrowser = false;
                track = null;
            }
        }

        @Override
        public void close() {
            synchronized (PlatformMonitorCoordinator.this) {
                accounts.remove(platform, this);
            }
        }
    }

    private volatile Map<String, PlatformCapabilities> registered = Map.of();

    /** 注册完成后只读能力，不在协调锁内解析 Spring Bean 或调用平台服务。 */
    @org.springframework.context.event.EventListener
    void loadCapabilities(org.springframework.context.event.ContextRefreshedEvent refreshed) {
        var registry = refreshed.getApplicationContext().getBeanProvider(PlatformMonitorPluginRegistry.class);
        var policies = new LinkedHashMap<String, PlatformCapabilities>();
        registry.ifAvailable(plugins -> plugins.all().forEach(plugin -> policies.put(plugin.platform(), plugin.capabilities())));
        registered = Map.copyOf(policies);
    }

    private String account(String platform) {
        if (platform == null || platform.isBlank()) throw new IllegalArgumentException("缺少招聘平台");
        String value = platform.trim().toLowerCase(java.util.Locale.ROOT);
        String key = registered.containsKey(value) ? value : ScoringModels.normalizePlatform(platform);
        var caps = registered.get(key);
        if (caps != null && caps.getExecutionTransport() != PlatformCapabilities.ExecutionTransport.BROWSER)
            throw new IllegalArgumentException("该平台不占用浏览器");
        if (ScoringModels.PLATFORM_SOE.equals(key)) throw new IllegalArgumentException("央国企采集不占用浏览器");
        return key;
    }

    private boolean hasEarlierEligibleWaiter(Object self) {
        for (var entry : waiters) {
            if (entry.owner() == self) return false;
            // 仅当先排队的账号本身空闲（真正在等浏览器资源）时才阻塞后来者，避免单一账号评分卡死其他平台。
            if (!accounts.containsKey(entry.key())) return true;
        }
        return false;
    }

    private boolean hasAnyEligibleWaiter() {
        for (var entry : waiters) {
            if (!accounts.containsKey(entry.key())) return true;
        }
        return false;
    }

    public synchronized boolean canJoinReadOnlyScan(String platform) {
        String key = account(platform);
        var caps = registered.get(key);
        return (caps == null || caps.isSupportsInterleavedRead()) && !hasAnyEligibleWaiter()
                && available(key, Operation.READ_ONLY_STEP);
    }

    public synchronized Run tryAcquire(String platform, Operation operation) {
        String key = account(platform);
        if (hasEarlierEligibleWaiter(Thread.currentThread())) return null;
        var caps = registered.get(key);
        if (operation == Operation.READ_ONLY_STEP && caps != null && !caps.isSupportsInterleavedRead()) {
            operation = Operation.EXCLUSIVE_READ;
        }
        if (!available(key, operation)) return null;
        Run run = new Run(key, operation);
        accounts.put(key, run);
        return run;
    }

    private boolean available(String key, Operation operation) {
        if (operation == null || maintenanceFrozen || shutdownRequested || browserMaintenanceLocked
                || accounts.containsKey(key) || exitFrozen.getAsBoolean()) return false;
        int used = 0;
        for (Run run : accounts.values()) {
            if (!run.usingBrowser) continue;
            if (operation != Operation.READ_ONLY_STEP || run.operation != Operation.READ_ONLY_STEP) return false;
            used++;
        }
        return used < capacity();
    }

    /** 仅供平台业务线程调用，绝不在控制线程或定时器上等待。先排队的独占操作不被新巡检越过。 */
    public Run awaitScan(String platform, Operation operation, java.util.function.BooleanSupplier stopped,
                         java.time.Duration budget) {
        String key = account(platform);
        long deadline = System.nanoTime() + budget.toNanos();
        var thread = Thread.currentThread();
        var entry = new WaitEntry(thread, key);
        synchronized (this) {
            if (accounts.containsKey(key) || maintenanceFrozen || browserMaintenanceLocked || exitFrozen.getAsBoolean()) return null;
            waiters.addLast(entry);
        }
        try {
            while (!stopped.getAsBoolean() && !thread.isInterrupted() && System.nanoTime() < deadline) {
                synchronized (this) {
                    if (maintenanceFrozen || browserMaintenanceLocked || accounts.containsKey(key) || exitFrozen.getAsBoolean()) return null;
                    Run run = tryAcquire(key, operation);
                    if (run != null) return run;
                }
                java.util.concurrent.locks.LockSupport.parkNanos(50_000_000);
            }
            return null;
        } finally {
            synchronized (this) { waiters.remove(entry); }
        }
    }

    /** 等待凭据只属于一个已确认的队首岗位。试领不阻塞，也不回调账号锁。 */
    public final class DeliveryWait implements AutoCloseable {
        private final String key;
        private final WaitEntry entry;
        private DeliveryWait(String key) {
            this.key = key;
            this.entry = new WaitEntry(this, key);
        }

        public boolean ready() {
            synchronized (PlatformMonitorCoordinator.this) {
                return waiters.contains(entry) && !hasEarlierEligibleWaiter(this) && available(key, Operation.DELIVERY);
            }
        }

        public Run claim() {
            synchronized (PlatformMonitorCoordinator.this) {
                if (!ready()) return null;
                waiters.remove(entry);
                var run = new Run(key, Operation.DELIVERY);
                accounts.put(key, run);
                return run;
            }
        }

        @Override public void close() {
            synchronized (PlatformMonitorCoordinator.this) { waiters.remove(entry); }
        }
    }

    public synchronized DeliveryWait queueDelivery(String platform) {
        var ticket = new DeliveryWait(account(platform));
        waiters.addLast(ticket.entry);
        return ticket;
    }

    public boolean tryAcquireBrowserSlot(String platform) {
        var reserved = deliveryOwner.get();
        if (reserved != null) return reserved.platform.equals(account(platform)) && reserved.ownsBrowser();
        return tryAcquire(platform, Operation.LEGACY) != null;
    }

    public synchronized boolean hasActiveRuns() {
        return !accounts.isEmpty();
    }

    public synchronized boolean isBrowserInUse() {
        return accounts.values().stream().anyMatch(run -> run.usingBrowser);
    }

    public synchronized boolean isAccountBusy(String platform) {
        return accounts.containsKey(account(platform));
    }

    /**
     * 浏览器维护锁（例如切换内核/代理安全重启或主动体检）：仅与浏览器抓取槽位互斥，不阻塞 AI 分析任务。
     */
    public synchronized boolean tryAcquireBrowserMaintenanceLock() {
        if (maintenanceFrozen || browserMaintenanceLocked || isBrowserInUse() || hasDeliveries()
                || foregroundBrowserOperations != 0) {
            return false;
        }
        browserMaintenanceLocked = true;
        return true;
    }

    public synchronized void releaseBrowserMaintenanceLock() {
        browserMaintenanceLocked = false;
    }

    public synchronized boolean isBrowserMaintenanceLocked() {
        return browserMaintenanceLocked;
    }

    /** 手动登录与打开原页可与采集共存，并在操作结束前阻止浏览器维护。 */
    public synchronized boolean tryBeginForegroundBrowserOperation() {
        if (maintenanceFrozen || browserMaintenanceLocked) {
            return false;
        }
        foregroundBrowserOperations++;
        return true;
    }

    public synchronized void endForegroundBrowserOperation() {
        foregroundBrowserOperations--;
    }

    public synchronized boolean tryAcquireAnalysisSlot() {
        if (maintenanceFrozen) return false;
        activeAnalysisTasks++;
        return true;
    }

    public synchronized void releaseAnalysisSlot() {
        activeAnalysisTasks--;
    }

    public synchronized boolean tryFreezeMaintenance() {
        if (maintenanceFrozen || browserMaintenanceLocked || hasActiveRuns() || hasDeliveries()
                || foregroundBrowserOperations != 0 || activeAnalysisTasks != 0) return false;
        maintenanceFrozen = true;
        return true;
    }

    public synchronized boolean isMaintenanceFrozen() {
        return maintenanceFrozen;
    }

    /**
     * 与浏览器领取共用同一临界区。询问只冻结，确认停止后原执行编号永久禁止下一条外发。
     * 手动队列已按固定顺序持有账号锁。lease 只读 volatile 及单调时钟，不得反向获取账号锁。
     */
    public synchronized boolean desktopExit(BooleanSupplier lease, boolean stop, boolean commit, boolean manualBusy) {
        exitFrozen = lease;
        boolean busy = manualBusy;
        for (Run run : accounts.values()) {
            if (run.operation != Operation.SCAN && run.operation != Operation.DELIVERY) continue;
            busy = true;
            if (stop && run.operation == Operation.SCAN) run.stopAfterReceipt = true;
        }
        if (commit && !busy) {
            shutdownRequested = true;
            maintenanceFrozen = true;
        }
        return busy;
    }

    public synchronized boolean isStopRequested(String platform) {
        var run = accounts.get(account(platform));
        return shutdownRequested || (run != null && run.stopAfterReceipt);
    }

    public synchronized boolean isShutdownRequested() {
        return shutdownRequested;
    }

    public synchronized void unfreezeMaintenance() {
        maintenanceFrozen = false;
    }

    // 未迁移的调用方只能修改旧入口认领的任务，不能释放带执行编号的新任务。
    public synchronized void setActiveTrack(String platform, Long trackId, String trackName) {
        Run run = accounts.get(account(platform));
        if (run != null && run.operation == Operation.LEGACY) run.setTrack(trackId, trackName);
    }

    public synchronized void releaseBrowserSlot(String platform) {
        Run run = accounts.get(account(platform));
        if (run != null && run.operation == Operation.LEGACY) run.close();
    }

    private Run soleBrowserRun() {
        Run active = null;
        for (Run run : accounts.values()) {
            if (!run.usingBrowser) continue;
            if (active != null) return null;
            active = run;
        }
        return active;
    }

    public synchronized ActiveTrackInfo getActiveTrackInfo() {
        Run active = soleBrowserRun();
        return active == null ? null : active.track;
    }

    public synchronized String getActiveBrowserPlatform() {
        Run active = soleBrowserRun();
        return active == null ? null : active.platform;
    }

    public String displayName(String rawPlatform) {
        if (rawPlatform == null || rawPlatform.isBlank()) return "其他平台";
        String key = account(rawPlatform);
        PlatformCapabilities cap = registered.get(key);
        if (cap != null && cap.getDisplayName() != null && !cap.getDisplayName().isBlank()) {
            return cap.getDisplayName();
        }
        return ScoringModels.platformLabel(key);
    }

    public synchronized java.util.List<String> activeBrowserPlatformLabels() {
        return accounts.values().stream()
                .filter(run -> run.usingBrowser)
                .map(run -> displayName(run.platform))
                .distinct()
                .toList();
    }

    public synchronized String formatActiveBrowserPlatforms() {
        var labels = activeBrowserPlatformLabels();
        return labels.isEmpty() ? "其他平台" : String.join("、", labels);
    }

    /** 统一生成面向普通用户的抓取浏览器繁忙提示，杜绝出现 null 或内部英文平台码。 */
    public synchronized String describeBusyMessage(String requestingPlatform, String exclusiveReason) {
        if (maintenanceFrozen || browserMaintenanceLocked) {
            return "择栖正在维护或重启采集浏览器，请稍候再试";
        }
        var activeRuns = accounts.values().stream().filter(run -> run.usingBrowser).toList();
        var delivery = activeRuns.stream().filter(r -> r.operation == Operation.DELIVERY).findFirst();
        if (delivery.isPresent()) {
            return "正在处理" + displayName(delivery.get().platform) + "投递任务，请等待平台返回结果后再试";
        }
        String activeText = formatActiveBrowserPlatforms();
        var exclusiveRun = activeRuns.stream()
                .filter(r -> r.operation != Operation.READ_ONLY_STEP)
                .findFirst();
        if (exclusiveRun.isPresent()) {
            return displayName(exclusiveRun.get().platform) + "正在独占浏览器采集，请等待其结束后再试";
        }
        if (exclusiveReason != null && !exclusiveReason.isBlank()) {
            String reqLabel = requestingPlatform != null && !requestingPlatform.isBlank()
                    ? displayName(requestingPlatform) : "当前平台";
            if (!activeRuns.isEmpty()) {
                return reqLabel + "本轮" + exclusiveReason + "，需要独占浏览器，请等待" + activeText + "采集结束";
            }
            return reqLabel + "本轮" + exclusiveReason + "，需要独占浏览器，请稍候再试";
        }
        int used = activeRuns.size();
        int cap = capacity();
        if (used >= cap && !activeRuns.isEmpty()) {
            return activeText + "正在采集，已达到并行上限（" + used + "/" + cap + "），请稍候再试";
        }
        if (!activeRuns.isEmpty()) {
            return activeText + "正在使用抓取浏览器，请稍候再试";
        }
        return "抓取浏览器正忙，请稍候再试";
    }

    public synchronized String describeMonitorWaitMessage(String requestingPlatform, String exclusiveReason) {
        String activeText = formatActiveBrowserPlatforms();
        if (exclusiveReason != null && !exclusiveReason.isBlank()) {
            return "等待" + activeText + "结束（本轮" + exclusiveReason + "，需要独占浏览器）";
        }
        return "等待其他平台抓取任务完成（当前占用：" + activeText + "）";
    }

    public synchronized boolean isAnotherPlatformRunning(String platform) {
        String key = account(platform);
        return accounts.values().stream().anyMatch(run -> run.usingBrowser && !run.platform.equals(key));
    }

    public synchronized Map<String, Object> getCoordinatorSnapshot() {
        Map<String, Object> snap = new LinkedHashMap<>();
        String active = getActiveBrowserPlatform();
        ActiveTrackInfo track = getActiveTrackInfo();
        var activeLabels = activeBrowserPlatformLabels();
        var exclusiveRun = accounts.values().stream()
                .filter(run -> run.usingBrowser && run.operation != Operation.READ_ONLY_STEP)
                .findFirst();
        snap.put("busy", hasActiveRuns());
        snap.put("browserCapacity", capacity());
        snap.put("capacityMode", policy.mode());
        snap.put("configuredCapacity", policy.limit());
        snap.put("waiting", waiters.size());
        snap.put("browserUsed", accounts.values().stream().filter(run -> run.usingBrowser).count());
        snap.put("activities", accounts.values().stream()
                .map(run -> new Activity(run.platform, run.id, run.operation, run.usingBrowser, run.track)).toList());
        snap.put("activePlatform", active);
        snap.put("activePlatformLabel", active == null ? null : displayName(active));
        snap.put("activePlatformLabels", activeLabels);
        snap.put("hasExclusiveRun", exclusiveRun.isPresent());
        snap.put("exclusivePlatformLabel", exclusiveRun.map(run -> displayName(run.platform)).orElse(null));
        snap.put("activeTrackId", track != null ? track.trackId() : null);
        snap.put("activeTrackName", track != null ? track.trackName() : null);
        return snap;
    }

    /**
     * 判断当前时间是否处于允许监控运行的活跃时段（格式 HH:mm-HH:mm，支持跨午夜及常见全角/波浪/短破折号分隔符）。
     * 非空但格式无效的时段字符串按安全静默（false）处理，避免误放行全天自动执行。
     */
    public static boolean isWithinActiveHours(String range, LocalTime now) {
        if (range == null || range.isBlank() || now == null) return true;
        var hours = parseHours(range);
        return hours != null && hours.contains(now);
    }

    private record ActiveHours(LocalTime start, LocalTime end) {
        boolean contains(LocalTime time) {
            var minute = time.withSecond(0).withNano(0);
            return start.isBefore(end)
                    ? !minute.isBefore(start) && !minute.isAfter(end)
                    : !minute.isBefore(start) || !minute.isAfter(end);
        }
    }

    private static ActiveHours parseHours(String range) {
        String normalized = range.trim()
                .replace('：', ':')
                .replace('–', '-')
                .replace('—', '-')
                .replace('－', '-')
                .replace('～', '-')
                .replace('~', '-')
                .replace("至", "-");
        String[] parts = normalized.split("-", -1);
        if (parts.length != 2) return null;
        try {
            LocalTime start = LocalTime.parse(parts[0].trim(), HHMM_FMT);
            LocalTime end = LocalTime.parse(parts[1].trim(), HHMM_FMT);
            return start.equals(end) ? null : new ActiveHours(start, end);
        } catch (java.time.format.DateTimeParseException invalid) {
            return null;
        }
    }

    /**
     * 静默时段显示下一个可执行时间，不把未来的计划提前。
     */
    public static LocalDateTime nextActiveTime(String hours, LocalDateTime now, LocalDateTime due) {
        LocalDateTime candidate = due == null || due.isBefore(now) ? now : due;
        if (hours == null || hours.isBlank()) return candidate;
        var window = parseHours(hours);
        if (window == null) return null;
        if (window.contains(candidate.toLocalTime())) return candidate;
        var next = candidate.toLocalDate().atTime(window.start());
        return next.isBefore(candidate) ? next.plusDays(1) : next;
    }

    public static LocalDateTime computeNextJitteredRun(LocalDateTime now, Integer intervalMinutes) {
        int base = intervalMinutes != null && intervalMinutes >= 5 ? intervalMinutes : 30;
        double jitter = ThreadLocalRandom.current().nextDouble(0.85, 1.15);
        long delaySeconds = Math.max(300L, Math.round(base * 60.0 * jitter));
        return (now != null ? now : LocalDateTime.now()).plusSeconds(delaySeconds);
    }
}
