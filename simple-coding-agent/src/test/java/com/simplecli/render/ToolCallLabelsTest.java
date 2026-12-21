package com.simplecli.render;

import com.simplecli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 四个界面共用的工具展示格式化规则：分组保序、名称标签、关键参数摘要与边界回退。
 */
class ToolCallLabelsTest {

    @Test
    void groupingKeepsFirstAppearanceOrderAndInGroupSequence() {
        Map<String, List<LlmClient.ToolCall>> grouped = ToolCallLabels.groupByName(List.of(
                tc("read_file", "{\"path\":\"a.md\"}"),
                tc("execute_command", "{\"command\":\"ls\"}"),
                tc("read_file", "{\"path\":\"b.md\"}")));

        assertEquals(List.of("read_file", "execute_command"), List.copyOf(grouped.keySet()));
        assertEquals(List.of("a.md", "b.md"),
                grouped.get("read_file").stream()
                        .map(call -> ToolCallLabels.extractKeyParam("read_file", call.function().arguments()))
                        .toList());
    }

    @Test
    void emptyListGroupsToNothing() {
        assertTrue(ToolCallLabels.groupByName(List.of()).isEmpty());
        assertTrue(ToolCallLabels.groupedDetailLines(Map.of()).isEmpty());
    }

    @Test
    void invalidJsonFallsBackToTruncatedRawArgs() {
        String detail = ToolCallLabels.extractKeyParam("read_file", "{not json");
        assertEquals("{not json", detail);
    }

    @Test
    void nullArgsRenderNoDetailLine() {
        assertEquals("", ToolCallLabels.extractKeyParam("read_file", null));
        List<String> lines = ToolCallLabels.groupedDetailLines(
                ToolCallLabels.groupByName(List.of(tc("read_file", null))));
        assertEquals(1, lines.size(), "只有标签行，不输出参数细节行");
    }

    @Test
    void keyParamTruncatesAroundEightyChars() {
        String longPath = "x".repeat(79);
        assertEquals(79, ToolCallLabels.extractKeyParam("read_file", "{\"path\":\"" + longPath + "\"}").length());
        assertEquals(80, ToolCallLabels.extractKeyParam("read_file", "{\"path\":\"" + longPath + "x\"}").length(),
                "80 字符处补省略号");
        assertEquals(80, ToolCallLabels.extractKeyParam("read_file", "{\"path\":\"" + longPath + "xy\"}").length());
    }

    @Test
    void chineseQueryIsExtractedIntact() {
        assertEquals("Java 并发 编程 博主",
                ToolCallLabels.extractKeyParam("web_search", "{\"query\":\"Java 并发 编程 博主\"}"));
    }

    @Test
    void malformedMcpNameStillGetsALabel() {
        // 没有 server/tool 两段的 mcp__ 前缀名不做拆分，按原名展示
        assertEquals("🔌 调用 MCP 工具 mcp__", ToolCallLabels.toolLabel("mcp__", 1));
        String odd = ToolCallLabels.toolLabel("mcp__onlyserver", 2);
        assertTrue(odd.contains("mcp__onlyserver"), odd);
        assertTrue(odd.contains("× 2"), odd);
    }

    @Test
    void unknownToolFallsBackToGenericLabel() {
        assertEquals("🔧 some_future_tool × 3", ToolCallLabels.toolLabel("some_future_tool", 3));
    }

    private static LlmClient.ToolCall tc(String name, String args) {
        return new LlmClient.ToolCall(name + "-id", new LlmClient.ToolCall.Function(name, args));
    }
}
