package com.simplecli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.simplecli.llm.LlmClient;
import com.simplecli.mcp.protocol.McpToolDescriptor;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/** 同时发布工具定义、执行校验规则和执行器，避免 MCP 刷新时读到一半新、一半旧。 */
final class ToolCatalog {
    private volatile Map<String, Entry> entries = Map.of();

    synchronized void addBuiltIn(ToolRegistry.Tool definition) {
        Map<String, Entry> next = new HashMap<>(entries);
        if (next.putIfAbsent(definition.name(), new Entry(definition, null, null)) != null) {
            throw new IllegalStateException("重复登记内置工具: " + definition.name());
        }
        entries = Map.copyOf(next);
    }

    synchronized void registerMcp(McpToolDescriptor descriptor, Function<String, ToolOutput> invoker) {
        Map<String, Entry> next = new HashMap<>(entries);
        putMcp(next, descriptor, invoker);
        entries = Map.copyOf(next);
    }

    synchronized void unregisterMcp(String toolName) {
        if (toolName == null || toolName.isBlank() || !entries.containsKey(toolName)) {
            return;
        }
        Map<String, Entry> next = new HashMap<>(entries);
        next.remove(toolName);
        entries = Map.copyOf(next);
    }

    synchronized void replaceMcp(String serverName, List<McpToolDescriptor> descriptors,
                                 Function<McpToolDescriptor, Function<String, ToolOutput>> invokerFactory) {
        Objects.requireNonNull(serverName, "serverName");
        Objects.requireNonNull(descriptors, "newTools");
        Objects.requireNonNull(invokerFactory, "invokerFactory");
        String prefix = "mcp__" + serverName + "__";
        Map<String, Entry> next = new HashMap<>(entries);
        next.entrySet().removeIf(entry -> entry.getValue().isMcp() && entry.getKey().startsWith(prefix));
        for (McpToolDescriptor descriptor : descriptors) {
            putMcp(next, descriptor, invokerFactory.apply(descriptor));
        }
        entries = Map.copyOf(next);
    }

    Entry find(String name) {
        return entries.get(Objects.requireNonNull(name, "tool name"));
    }

    List<LlmClient.Tool> definitions() {
        return entries.values().stream().map(Entry::definition)
                .sorted(Comparator.comparing(ToolRegistry.Tool::name))
                .map(tool -> new LlmClient.Tool(tool.name(), tool.description(), tool.parameters()))
                .toList();
    }

    private static void putMcp(Map<String, Entry> target, McpToolDescriptor descriptor,
                               Function<String, ToolOutput> invoker) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(invoker, "invoker");
        String base = descriptor.description() == null || descriptor.description().isBlank()
                ? "MCP server 提供的外部工具"
                : descriptor.description();
        String description = base + " (MCP server: " + descriptor.serverName() + ", tool: " + descriptor.name() + ")";
        var definition = new ToolRegistry.Tool(descriptor.namespacedName(), description, descriptor.inputSchema(),
                args -> "MCP 工具不应通过 Map<String,String> 入口执行");
        // 保留动态工具同名更新语义：新的定义、原始 Schema 和执行器一起替换。
        target.put(definition.name(), new Entry(definition, descriptor, invoker));
    }

    record Entry(ToolRegistry.Tool definition, McpToolDescriptor mcpDescriptor,
                 Function<String, ToolOutput> mcpInvoker) {
        boolean isMcp() {
            return mcpDescriptor != null;
        }

        JsonNode validationSchema() {
            return isMcp() ? mcpDescriptor.validationSchema() : definition.parameters();
        }
    }
}
