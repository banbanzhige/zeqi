package com.zeqi.worker.boss;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 *
 * Boss配置数据类
 * 配置加载由 BossConfigLoaderService 负责
 */
@Data
// Runtime settings consumed by the Boss delivery worker.
public class BossConfig {
    public static final String DEFAULT_REPEAT_CHAT_MESSAGES = String.join("\n",
            "请问是有什么顾虑需要沟通吗？",
            "我可以去贵公司面试吗？",
            "请问贵公司还招人吗？",
            "对于这个岗位有什么技术需求呢？",
            "我可以把我的简历发给您看看吗？",
            "能问一下贵公司办公地点在哪里吗？需不需要经常出差");

    /** 每行一条跟进消息；空列表时跳过，不回退到首次打招呼语。 */
    private String repeatChatMessages = DEFAULT_REPEAT_CHAT_MESSAGES;

    public String randomRepeatChatMessage() {
        List<String> messages = repeatChatMessages == null ? List.of()
                : repeatChatMessages.lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
        return messages.isEmpty() ? null
                : messages.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(messages.size()));
    }
    /**
     * 用于打招呼的语句
     */
    private String sayHi;

    /**
     * 开发者模式
     */
    private Boolean debugger;

    /**
     * 搜索关键词列表
     */
    private List<String> keywords;

    /**
     * 城市编码
     */
    private List<String> cityCode;

    /**
     * 自定义城市编码映射
     */
    private Map<String, String> customCityCode;

    /**
     * 行业列表
     */
    private List<String> industry;

    /**
     * 工作经验要求
     */
    private List<String> experience;

    /**
     * 工作类型
     */
    private String jobType;

    /**
     * 薪资范围（多选）
     */
    private java.util.List<String> salary;

    /**
     * 学历要求列表
     */
    private List<String> degree;

    /**
     * 公司规模列表
     */
    private List<String> scale;

    /**
     * 公司融资阶段列表
     */
    private List<String> stage;

    /**
     * 是否开放AI检测
     */
    private Boolean enableAI;

    /**
     * 是否过滤不活跃hr
     */
    private Boolean filterDeadHR;

    /**
     * 是否发送图片简历
     */
    private Boolean sendImgResume;
    /** 关联的简历中心默认版本 ID（空则自动沿用全局活跃简历或旧单图） */
    private Long defaultResumeId;
    /** 允许对“继续沟通”的Boss再次发送消息，默认关闭。 */
    private Boolean allowRepeatChat = false;

    /**
     * 目标薪资
     */
    private List<Integer> expectedSalary;

    /**
     * 等待时间
     */
    private String waitTime;

    public static final int DEFAULT_MONITOR_INTERVAL_MINUTES = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_MONITOR_INTERVAL_MINUTES;
    public static final String DEFAULT_MONITOR_ACTIVE_HOURS = "09:00-21:00";
    public static final int DEFAULT_MONITOR_MAX_SCAN = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_MONITOR_MAX_SCAN;
    public static final int DEFAULT_FULL_MAX_SCAN = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_FULL_MAX_SCAN;
    public static final int DEFAULT_MONITOR_DETAIL_CLICK_LIMIT = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT;
    public static final int DEFAULT_FULL_DETAIL_CLICK_LIMIT = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_FULL_DETAIL_CLICK_LIMIT;
    public static final int DEFAULT_MONITOR_DAILY_DETAIL_LIMIT = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_DAILY_DETAIL_LIMIT;
    public static final int DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_DETAIL_COOLDOWN_HOURS;
    public static final boolean DEFAULT_FULL_REFRESH_EXISTING = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_FULL_REFRESH_EXISTING;
    public static final String DEFAULT_MONITOR_RESCAN_GRADES = "S,A";
    public static final String RESCAN_GRADES_NONE = "NONE";
    public static final List<String> ALLOWED_RESCAN_GRADES = List.of("S", "A", "B", "C", "D");
    public static final boolean DEFAULT_MONITOR_PREFER_LATEST_SORT = false;
    public static final int DEFAULT_DAILY_GREET_LIMIT = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_DAILY_DELIVER_LIMIT;

    /**
     * HR未上线状态
     */
    private List<String> deadStatus;

    /** 自动打招呼总开关，默认关闭（仅监控入库与推送） */
    private Boolean autoGreet = false;
    /** 定时增量监控开关，默认关闭 */
    private Boolean monitorEnabled = false;
    /** 监控刷新间隔（分钟） */
    private Integer monitorIntervalMinutes = DEFAULT_MONITOR_INTERVAL_MINUTES;
    /** 允许运行的时间段（HH:mm-HH:mm） */
    private String monitorActiveHours = DEFAULT_MONITOR_ACTIVE_HOURS;

    public void setMonitorActiveHours(String hours) {
        // 仅兼容旧版 Boss 的全天约定，避免把其他平台的空时段扩大成全天自动联系。
        monitorActiveHours = "00:00-00:00".equals(hours) ? "00:00-23:59" : hours;
    }

    /** 监控模式每个关键词最多扫描卡片数 */
    private Integer monitorMaxScan = DEFAULT_MONITOR_MAX_SCAN;
    /** 深度建库模式每个关键词最多扫描卡片数 */
    private Integer fullMaxScan = DEFAULT_FULL_MAX_SCAN;
    /** 监控模式单轮详情点击上限 */
    private Integer monitorDetailClickLimit = DEFAULT_MONITOR_DETAIL_CLICK_LIMIT;
    /** 深度建库模式单轮详情点击上限 */
    private Integer fullDetailClickLimit = DEFAULT_FULL_DETAIL_CLICK_LIMIT;
    /** 深度建库模式是否强制重刷已有完整详情的老岗（默认 false：仅抓新岗/缺 JD/变动/重开） */
    private Boolean fullRefreshExisting = DEFAULT_FULL_REFRESH_EXISTING;
    /** 全模式共享的每日详情点击总上限 */
    private Integer monitorDailyDetailLimit = DEFAULT_MONITOR_DAILY_DETAIL_LIMIT;
    /** 监控模式高优老岗详情复查冷却时长（小时） */
    private Integer monitorDetailCooldownHours = DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
    /** 监控模式允许冷却抽检的老岗评级（空列表表示关闭周期抽检） */
    private List<String> monitorRescanGrades = List.of("S", "A");
    /** 监控/增量快扫是否优先尝试切换「最新」排序 */
    private Boolean monitorPreferLatestSort = DEFAULT_MONITOR_PREFER_LATEST_SORT;
    /** 每日自动打招呼上限 */
    private Integer dailyGreetLimit = DEFAULT_DAILY_GREET_LIMIT;
    /** 是否启用平台自选求职期望推荐流（优先通道） */
    private Boolean enableExpectFeed = false;
    /** 是否启用关键词搜索采集（默认开启，作为辅助或独立通道） */
    private Boolean enableKeywordSearch = true;
    /** 岗位池水位闸暂停上限（0=关闭，默认 120） */
    private Integer pendingQueueLimit = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_PENDING_QUEUE_LIMIT;
    /** 岗位池水位闸恢复水位（默认 90） */
    private Integer pendingQueueResumeLimit = com.zeqi.worker.utils.CollectionLimitPolicy.DEFAULT_PENDING_QUEUE_RESUME_LIMIT;

    /**
     * 解析冷却抽检老岗评级配置（null 回退默认 S,A；空字符串或 NONE 表示关闭周期抽检）。
     */
    public static List<String> parseRescanGrades(String raw) {
        if (raw == null) {
            return List.of("S", "A");
        }
        String s = raw.trim();
        if (s.isEmpty() || RESCAN_GRADES_NONE.equalsIgnoreCase(s)) {
            return List.of();
        }
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1).trim();
            if (s.isEmpty()) {
                return List.of();
            }
        }
        java.util.Set<String> matched = new java.util.HashSet<>();
        for (String token : s.split("[,，、;；\\s]+")) {
            String cleaned = token.replaceAll("^\"|\"$", "").trim().toUpperCase(java.util.Locale.ROOT);
            if (ALLOWED_RESCAN_GRADES.contains(cleaned)) {
                matched.add(cleaned);
            }
        }
        if (matched.isEmpty()) {
            return List.of("S", "A");
        }
        return ALLOWED_RESCAN_GRADES.stream().filter(matched::contains).toList();
    }

    /**
     * 将评级配置标准化为落库字符串（null 保持 null 以兼容选择性更新；空集合落库为 "NONE"）。
     */
    public static String normalizeRescanGradesForStorage(String raw) {
        if (raw == null) {
            return null;
        }
        List<String> parsed = parseRescanGrades(raw);
        return parsed.isEmpty() ? RESCAN_GRADES_NONE : String.join(",", parsed);
    }
}
