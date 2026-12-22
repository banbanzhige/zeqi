package com.zeqi.application.scoring.platform;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 招聘平台能力声明（Capabilities）。
 * <p>
 * 后端与前端共享工作台根据此声明自适应渲染（例如：无 HR 活跃度字段时自动隐藏活跃 HR 筛选，
 * 智联/51job 使用一键投递确认弹窗而非打招呼语编辑框），避免在 UI 与引擎里写死 if(platform == ...)。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PlatformCapabilities {

    public static final String DELIVERY_CHAT_GREETING = "CHAT_GREETING";
    public static final String DELIVERY_QUICK_CHAT = "QUICK_CHAT";
    public static final String DELIVERY_ONE_CLICK_APPLY = "ONE_CLICK_APPLY";
    public static final String DELIVERY_EXTERNAL_LINK_ONLY = "EXTERNAL_LINK_ONLY";

    public enum ExecutionTransport { BROWSER, HTTP }

    @Builder.Default
    private ExecutionTransport executionTransport = ExecutionTransport.BROWSER;
    /** 仅适用于可分步派发的只读工作页，未声明的浏览器插件默认独占。 */
    private boolean supportsInterleavedRead;
    private String platform;
    private String displayName;
    private String shortLabel;
    /** 投递交互模式：CHAT_GREETING / QUICK_CHAT / ONE_CLICK_APPLY / EXTERNAL_LINK_ONLY */
    private String deliveryMode;
    /** 列表与评分是否具备 HR 活跃度硬信号 */
    private boolean hasHrActiveStatus;
    /** 平台原生是否返回经纬度（false 时仍可走 0-Key 区县中心与高德缓存） */
    private boolean hasNativeGeoCoords;
    /** 是否支持详情页 JD 懒拉取 */
    private boolean supportsDetailFetch;
    /** 是否支持发送图片简历 */
    private boolean supportsImageResume;
    /** 是否支持自动投递/自动打招呼开关（默认均关闭，纯采集安全模式） */
    private boolean supportsAutoDeliver;
    /** 是否支持站内单岗精准投递 */
    private boolean supportsSingleDeliver;
    /** 是否已接入定时增量监控 */
    private boolean supportsMonitor;
    /** 是否已启用 9/10 维决策评分与洞察引擎 */
    private boolean scoringEnabled;
    /** 是否需要登录个人招聘平台账号（前 4 商业平台为 true，央国企公开源为 false） */
    @Builder.Default
    private boolean requiresLogin = true;
    /** 是否支持平台账号自选期望推荐流与收藏夹同步（前 4 商业平台为 true，央国企/海外公开源为 false） */
    @Builder.Default
    private boolean supportsExpectationsSync = true;
    /** 是否为跨境/海外招聘平台（用于地点评分、地图隔离与人民币大盘口径保护） */
    @Builder.Default
    private boolean overseas = false;
    /** 是否默认收纳在「拓展平台」按需开启（true 表示不在默认侧栏主列表打扰，由用户按需启用） */
    @Builder.Default
    private boolean optInByDefault = false;
}
