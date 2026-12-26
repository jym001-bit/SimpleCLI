package com.simplecli.memory;

import com.simplecli.llm.LlmClient;

/**
 * 压缩模块共用的消息分类规则。
 *
 * <p>压缩切割、双摘要生成和恢复逻辑都需要识别：哪些 user 消息是真实用户轮次起点，
 * 哪些是系统注入的内部消息，哪些是之前压缩生成的摘要消息。把这些规则集中在一处，
 * 避免切割算法和摘要器对同一条消息得出不同结论。</p>
 */
public final class CompactionMessages {
    /** 历史摘要消息的前缀；旧会话记录和测试都依赖这个精确前缀。 */
    public static final String HISTORY_SUMMARY_PREFIX = "[已压缩的历史对话摘要]";
    /** 实验性会话记忆摘要消息的前缀。 */
    public static final String SESSION_MEMORY_SUMMARY_PREFIX = "[会话记忆摘要]";
    /** 切在轮次中间时，附在摘要消息里的“当前任务进度摘要”前缀。 */
    public static final String TURN_PREFIX_SUMMARY_PREFIX = "[当前任务进度摘要]";
    /** 摘要消息后的固定确认语；保留它让摘要消息与后续真实对话自然衔接。 */
    public static final String SUMMARY_ACK = "好的，我已了解之前的上下文，请继续。";

    private static final String TOOL_IMAGE_PREFIX = "工具 ";
    private static final String TOOL_IMAGE_MARKER = "返回了图片内容（属于工具数据";
    private static final String LSP_DIAGNOSTIC_PREFIX = "[LSP 诊断注入]";
    private static final String BUDGET_FINALIZATION_PREFIX = "执行预算安全阀已触发：";

    private CompactionMessages() {
    }

    public static int systemEnd(java.util.List<LlmClient.Message> history) {
        return history != null && !history.isEmpty() && "system".equals(history.get(0).role()) ? 1 : 0;
    }

    /** 是否是之前压缩生成的摘要消息（历史摘要、会话记忆摘要或当前任务进度摘要）。 */
    public static boolean isSummaryMessage(LlmClient.Message message) {
        if (message == null || !"user".equals(message.role()) || message.content() == null) {
            return false;
        }
        String content = message.content();
        return content.startsWith(HISTORY_SUMMARY_PREFIX)
                || content.startsWith(SESSION_MEMORY_SUMMARY_PREFIX)
                || content.startsWith(TURN_PREFIX_SUMMARY_PREFIX);
    }

    /** 摘要后的固定确认助手消息。 */
    public static boolean isSummaryAck(LlmClient.Message message) {
        return message != null
                && "assistant".equals(message.role())
                && SUMMARY_ACK.equals(message.content());
    }

    /**
     * 工具返回图片时追加的 user 消息。它不携带 tool_call_id，可以独立作为保留区的起点，
     * 与旧版按真实 user 消息划分轮次的兼容行为一致；这样可以把前面的工具文本结果压进摘要，
     * 同时保留图片附件消息本身，不会留下孤立的 tool 结果。
     */
    public static boolean isToolImageMessage(LlmClient.Message message) {
        return message != null
                && "user".equals(message.role())
                && message.hasContentParts()
                && message.hasImageContent()
                && message.content() != null
                && message.content().startsWith(TOOL_IMAGE_PREFIX)
                && message.content().contains(TOOL_IMAGE_MARKER);
    }

    /** 运行时注入的 user 消息：Skill 正文、runaway 提醒、LSP 诊断和预算收尾指令。 */
    public static boolean isInjectedUserMessage(LlmClient.Message message) {
        if (message == null || !"user".equals(message.role())) {
            return false;
        }
        if (InternalUserMessages.isInternal(message)) {
            return true;
        }
        String content = message.content();
        return content != null
                && (content.startsWith(LSP_DIAGNOSTIC_PREFIX)
                || content.startsWith(BUDGET_FINALIZATION_PREFIX));
    }

    /**
     * 合法切割点：真实用户消息、工具图片消息、压缩摘要消息或助手消息之前。
     * 工具结果和运行时注入的内部 user 消息（Skill、提醒、诊断等）不能作为切割点。
     * 工具图片消息没有 tool_call_id，可以放在保留区开头，不需要依赖前面的 tool 消息。
     */
    public static boolean isCutPointMessage(LlmClient.Message message) {
        if (message == null) {
            return false;
        }
        if ("assistant".equals(message.role())) {
            return true;
        }
        return "user".equals(message.role()) && !isInjectedUserMessage(message);
    }

    /** 一个用户任务（轮次）的起点：真实用户输入或之前压缩生成的摘要消息。 */
    public static boolean isTurnStartMessage(LlmClient.Message message) {
        if (message == null || !"user".equals(message.role())) {
            return false;
        }
        if (isSummaryMessage(message)) {
            return true;
        }
        return !isInjectedUserMessage(message);
    }
}
