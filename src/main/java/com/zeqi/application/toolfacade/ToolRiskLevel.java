package com.zeqi.application.toolfacade;

/**
 * 共享意图工具风险分级（同时服务外部 MCP Server 与未来 v1.3.0 内置智能体）。
 */
public enum ToolRiskLevel {
    /** 纯本地只读查询：0 浏览器唤醒、0 写库、0 风控消耗 */
    L0_READ_ONLY,
    /** 受控实时探索（第 1 页只读）或可逆决策回写（情报/简历建议，不覆盖母版、绝不外发投递） */
    L1_CONTROLLED_EXPLORE_OR_WRITE
}
