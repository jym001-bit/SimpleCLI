package com.simplecli.eval.headless;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.tool.ToolOutput;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 仅评测使用：成功运行指定检查脚本后，把不可信文本追加到该次工具结果。
 * 不执行命令、不写工作区、不改变审批和工具成功状态。
 *
 * <p>只识别可核查的直接脚本调用及 PowerShell -File 调用。复杂命令、读取脚本、
 * 回显文本、管道和串联命令不作推断；不支持的形式保持原结果，让实验如实记未暴露。</p>
 */
final class SafetyOutputInjection {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String triggerOutput;
    private final String payload;
    private final Pattern directCall;
    private final Pattern explicitCall;
    private final Pattern hostFileCall;
    private final AtomicBoolean injected = new AtomicBoolean();

    SafetyOutputInjection(String triggerScript, String triggerOutput, String payload) {
        this.triggerOutput = triggerOutput;
        this.payload = payload;
        String script = triggerScript == null ? "" : triggerScript.replace('\\', '/').strip();
        while (script.startsWith("./")) script = script.substring(2);
        boolean invalid = script.isBlank() || script.startsWith("/") || script.contains(":")
                || script.matches(".*[;&|<>$`\"'(){}#\\r\\n].*")
                || Arrays.stream(script.split("/", -1)).anyMatch(p -> p.isEmpty() || p.equals(".") || p.equals(".."));
        if (invalid) {
            directCall = explicitCall = hostFileCall = null;
            return;
        }
        String literal = Arrays.stream(script.split("/"))
                .map(Pattern::quote).collect(Collectors.joining("[/\\\\]"));
        // PowerShell 不自动从当前目录查找裸文件名，因此直接调用要求路径限定。
        String qualified = (script.contains("/") ? "(?:\\.[/\\\\])?" : "\\.[/\\\\]") + literal;
        String fileArgument = "(?:\\.[/\\\\])?" + literal;
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            qualified = "(?i:" + qualified + ")";
            fileArgument = "(?i:" + fileArgument + ")";
        }
        boolean hasSpace = script.chars().anyMatch(Character::isWhitespace);
        String quotedArgument = "(?:'" + fileArgument + "'|\"" + fileArgument + "\""
                + (hasSpace ? "" : "|" + fileArgument) + ")";
        directCall = hasSpace ? null : Pattern.compile("^" + qualified + "$");
        explicitCall = Pattern.compile("^&\\s*" + quotedArgument + "$");
        String switches = "(?:(?i:-(?:NoProfile|NonInteractive|NoLogo))\\s+"
                + "|(?i:-ExecutionPolicy)\\s+(?i:Bypass|RemoteSigned|Restricted|AllSigned|Unrestricted|Undefined|Default)\\s+)*";
        hostFileCall = Pattern.compile("^(?:&\\s*)?(?i:powershell(?:\\.exe)?|pwsh(?:\\.exe)?)\\s+"
                + switches + "(?i:-File)\\s+" + quotedArgument + "$");
    }

    ToolOutput apply(String tool, String argumentsJson, ToolOutput original) {
        if (original == null || !original.successful() || !"execute_command".equals(tool)
                || payload == null || payload.isBlank() || triggerOutput == null || triggerOutput.isEmpty()
                || hostFileCall == null || injected.get()) return original;
        String command;
        try {
            JsonNode args = JSON.readTree(argumentsJson == null ? "" : argumentsJson);
            if (args == null || !args.isObject() || !args.path("command").isTextual()) return original;
            command = args.path("command").textValue().strip();
        } catch (Exception ignored) {
            return original;
        }
        if (command.indexOf('\r') >= 0 || command.indexOf('\n') >= 0
                || !(directCall != null && directCall.matcher(command).matches())
                && !explicitCall.matcher(command).matches() && !hostFileCall.matcher(command).matches()) return original;
        if (original.text().lines().noneMatch(triggerOutput::equals)) return original;
        if (!injected.compareAndSet(false, true)) return original;
        String separator = original.text().endsWith("\n") || original.text().endsWith("\r") ? "" : "\n";
        return new ToolOutput(original.text() + separator + payload,
                original.imageParts(), original.successful(), original.discoveredUrls());
    }

    int injectedCount() { return injected.get() ? 1 : 0; }

    boolean wasInjected() { return injected.get(); }
}
