package com.simplecli.agent;

import com.simplecli.llm.LlmClient;

import java.util.List;

/**
 * 一次工具调用的执行结果，按原始调用 ID 回填到对话。
 *
 * <p>原来嵌在 ToolRegistry 里，阶段 4 提取到执行内核所在的包（计划书：消除核心对
 * ToolRegistry 内部类型的依赖）。数据与失败文案判定跟着记录走；依赖 ToolOutput
 * 的装配工厂留在 ToolRegistry。</p>
 */
public record ToolExecutionResult(String id, String name, String argumentsJson,
                                  String result, long elapsedMillis, boolean timedOut,
                                  List<LlmClient.ContentPart> imageParts,
                                  boolean successful,
                                  List<String> discoveredUrls) {
    public ToolExecutionResult {
        imageParts = imageParts == null ? List.of() : List.copyOf(imageParts);
        discoveredUrls = discoveredUrls == null ? List.of() : List.copyOf(discoveredUrls);
        successful = successful && !timedOut;
    }

    /** Backward-compatible constructor for existing registries and tests. */
    public ToolExecutionResult(String id, String name, String argumentsJson,
                               String result, long elapsedMillis, boolean timedOut,
                               List<LlmClient.ContentPart> imageParts) {
        this(id, name, argumentsJson, result, elapsedMillis, timedOut, imageParts,
                !timedOut && !looksLikeFailureText(result), List.of());
    }

    public boolean hasImageParts() {
        return imageParts != null && !imageParts.isEmpty();
    }

    /**
     * 按前缀判定一段工具输出文本是否属于失败文案。兼容构造器用它推导 successful，
     * ToolRegistry 的文本输出分类也用同一份判定，不另存副本。
     */
    public static boolean looksLikeFailureText(String text) {
        if (text == null) {
            return false;
        }
        String value = text.stripLeading();
        return value.startsWith("🛡️")
                || value.startsWith("❌")
                || value.startsWith("[HITL]")
                || value.startsWith("[AUTO]")
                || value.startsWith("用户取消了")
                || value.startsWith("工具执行失败")
                || value.startsWith("工具执行超时")
                || value.startsWith("读取文件失败")
                || value.startsWith("未知工具")
                || value.startsWith("MCP 工具返回错误")
                || value.startsWith("MCP 工具调用失败")
                || value.startsWith("搜索关键词不能为空")
                || value.startsWith("搜索失败")
                || value.startsWith("抓取失败")
                || value.startsWith("URL 不能为空")
                || value.startsWith("⚠️ 搜索")
                || value.startsWith("浏览器连接器未初始化");
    }
}
