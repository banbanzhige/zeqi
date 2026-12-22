package com.zeqi.application.toolfacade;

/**
 * 意图工具执行上下文。
 * <p>
 * 安全不变量：原简历快照永久强制经 {@code ResumeSanitizer.sanitizeResumeWithReport} 脱敏，
 * 本上下文刻意不提供任何“关闭简历脱敏”的开关；{@code sanitizeNotesOutput} 仅控制非简历的
 * 沟通预览、岗位一手情报与投后笔记脱敏策略（默认开启）。
 */
public record ToolExecutionContext(
        CallerChannel channel,
        boolean writeAllowed,
        boolean sanitizeNotesOutput
) {
    public enum CallerChannel {
        MCP,
        INTERNAL_AGENT
    }

    public static ToolExecutionContext mcpReadOnly(boolean sanitizeNotesOutput) {
        return new ToolExecutionContext(CallerChannel.MCP, false, sanitizeNotesOutput);
    }

    public static ToolExecutionContext mcpReadWrite(boolean sanitizeNotesOutput) {
        return new ToolExecutionContext(CallerChannel.MCP, true, sanitizeNotesOutput);
    }

    public void requireWriteAllowed(String toolName) {
        if (!writeAllowed) {
            throw new ToolPermissionDeniedException(
                    "当前处于「仅本地只读」模式，已拒绝调用写/探索工具：" + toolName
                            + "。如需使用请在择栖「设置 → 连接外部 AI 助手（MCP）」开启「允许控量探索与决策回写」");
        }
    }

    public static final class ToolPermissionDeniedException extends RuntimeException {
        public ToolPermissionDeniedException(String message) {
            super(message);
        }
    }
}
