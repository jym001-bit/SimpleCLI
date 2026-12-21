package com.simplecli.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.llm.LlmClient;
import com.simplecli.tui.AnsiStyle;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具调用的统一展示格式化：按工具名分组（保持首次出现顺序与组内次序）、
 * 名称标签、关键参数摘要。
 *
 * <p>普通终端（PlainRenderer）、Plan 单任务与 Team Worker 的逐轮打印、行内折叠块
 * 的展开态共用这一份规则；各界面自己的布局（折叠头、宽度处理、输出流）仍在各自
 * 渲染器里。输入应是已按可见性过滤的调用列表，隐藏工具不得传进来。新增一种工具
 * 的公共标签只改这里的 {@link #toolLabel}。</p>
 */
public final class ToolCallLabels {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ToolCallLabels() {
    }

    /** 按工具名分组：键的顺序是首次出现顺序，组内保持调用次序。 */
    public static Map<String, List<LlmClient.ToolCall>> groupByName(List<LlmClient.ToolCall> toolCalls) {
        Map<String, List<LlmClient.ToolCall>> grouped = new LinkedHashMap<>();
        for (LlmClient.ToolCall tc : toolCalls) {
            grouped.computeIfAbsent(tc.function().name(), k -> new ArrayList<>()).add(tc);
        }
        return grouped;
    }

    /** 工具的展示标签（带数量）；MCP 工具显示 server.tool 形态。 */
    public static String toolLabel(String toolName, int count) {
        return switch (toolName) {
            case "read_file" -> "📖 读取 " + count + " 个文件";
            case "write_file" -> "✏️ 写入 " + count + " 个文件";
            case "edit_file" -> "✏️ 编辑 " + count + " 个文件";
            case "list_dir" -> "📂 列出 " + count + " 个目录";
            case "execute_command" -> "⚡ 执行 " + count + " 条命令";
            case "create_project" -> "🏗️ 创建 " + count + " 个项目";
            case "search_code" -> "🔍 搜索代码 " + count + " 次";
            case "web_search" -> "🌐 联网搜索 " + count + " 次";
            case "web_fetch" -> "📰 抓取 " + count + " 个网页";
            case "save_memory" -> "💾 保存长期记忆 " + count + " 条";
            default -> toolName != null && toolName.startsWith("mcp__")
                    ? mcpLabel(toolName, count)
                    : "🔧 " + toolName + " × " + count;
        };
    }

    /** 分组后的逐行展示：每行已是 subtle 样式，直接打印或进折叠块。 */
    public static List<String> groupedDetailLines(Map<String, List<LlmClient.ToolCall>> grouped) {
        List<String> lines = new ArrayList<>();
        for (var group : grouped.entrySet()) {
            String toolName = group.getKey();
            List<LlmClient.ToolCall> calls = group.getValue();
            lines.add(AnsiStyle.subtle("  " + toolLabel(toolName, calls.size())));
            for (LlmClient.ToolCall tc : calls) {
                String detail = extractKeyParam(toolName, tc.function().arguments());
                if (!detail.isEmpty()) {
                    lines.add(AnsiStyle.subtle("    └ " + detail));
                }
            }
        }
        return lines;
    }

    /**
     * 关键参数摘要：内置工具只取约定字段（path/command/query 等），未知工具回退
     * 显示截断到 80 字符的原始参数。参数为 null 或非法 JSON 时不显示细节行。
     */
    public static String extractKeyParam(String toolName, String argsJson) {
        try {
            JsonNode node = JSON.readTree(argsJson);
            String key = switch (toolName) {
                case "read_file", "write_file", "edit_file", "list_dir" -> "path";
                case "execute_command" -> "command";
                case "create_project" -> "name";
                case "search_code", "web_search" -> "query";
                case "web_fetch" -> "url";
                case "save_memory" -> "fact";
                default -> null;
            };
            if (key == null) {
                return argsJson != null && argsJson.length() > 80
                        ? argsJson.substring(0, 77) + "..." : argsJson == null ? "" : argsJson;
            }
            String value = node.path(key).asText("");
            if (value.length() > 80) {
                value = value.substring(0, 77) + "...";
            }
            return value;
        } catch (Exception e) {
            if (argsJson == null) {
                return "";
            }
            return argsJson.length() > 80 ? argsJson.substring(0, 77) + "..." : argsJson;
        }
    }

    private static String mcpLabel(String toolName, int count) {
        String[] parts = toolName.split("__", 3);
        String display = parts.length == 3 ? parts[1] + "." + parts[2] : toolName;
        return count == 1
                ? "🔌 调用 MCP 工具 " + display
                : "🔌 调用 MCP 工具 " + display + " × " + count;
    }
}
