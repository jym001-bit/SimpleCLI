package com.simplecli.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * 工具动作标识：工具名 + 按键名排序后的参数，经 SHA-256 摘要。
 *
 * <p>预算门的停滞签名与应用层 RunawayGuard 的重复动作判定共用同一套表示
 * （模型交替交换 JSON 键的顺序也算同一个动作；批内调用顺序保留，翻页等参数值
 * 变化是进展不算停滞）。原来是 RunawayGuard 的私有实现，内核拆成独立模块时
 * 提到本包，应用层 RunawayGuard 转为委托调用，行为不变。</p>
 */
public final class ToolActionKeys {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolActionKeys() {
    }

    //工具名 ＋ 统一格式后的参数 → 动作标识
    public static String actionKey(String toolName, String argumentsJson) {
        return digest(toolName + "\0" + canonicalArguments(argumentsJson));
    }

    /** 参数按键名排序后再比较，模型换了键的顺序也算同一个动作。 */
    private static String canonicalArguments(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return "";
        }
        try {
            return MAPPER.writeValueAsString(canonicalize(MAPPER.readTree(argumentsJson)));
        } catch (Exception e) {
            return argumentsJson.trim();
        }
    }

    private static Object canonicalize(JsonNode node) {
        if (node.isObject()) {
            Map<String, Object> sorted = new TreeMap<>();
            node.fields().forEachRemaining(field -> sorted.put(field.getKey(), canonicalize(field.getValue())));
            return sorted;
        }
        if (node.isArray()) {
            return java.util.stream.StreamSupport.stream(node.spliterator(), false)
                    .map(ToolActionKeys::canonicalize)
                    .toList();
        }
        return node;
    }

    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
