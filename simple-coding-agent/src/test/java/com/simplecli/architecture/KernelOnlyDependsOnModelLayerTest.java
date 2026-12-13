package com.simplecli.architecture;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 架构守卫：三种执行方式共用的循环核心（AgentExecutionKernel 一族类）只准依赖模型层接口
 * （simple-ai 的 com.simplecli.llm / com.simplecli.ai.runtime）和它自己的嵌套类型。
 * 内核里出现终端实现（render/、tui/）、具体供应商选择（config/）或任何工具实现（tool/）
 * 的引用，都说明循环核心被污染——调度必须继续走 Renderer / ToolRegistry 这些既有网关，直接失败。
 */
class KernelOnlyDependsOnModelLayerTest {

    @Test
    void kernelClassFamilyOnlyReferencesModelLayer() throws IOException {
        Path classes = findClassesDir();
        Path agentDir = classes.resolve("com/simplecli/agent");
        List<Path> kernelFamily = new ArrayList<>();
        try (Stream<Path> files = Files.list(agentDir)) {
            files.filter(path -> {
                String name = path.getFileName().toString();
                return name.startsWith("AgentExecutionKernel") && name.endsWith(".class");
            }).forEach(kernelFamily::add);
        }
        assertFalse(kernelFamily.isEmpty(), () -> "找不到 AgentExecutionKernel*.class：" + agentDir);

        List<String> offenders = new ArrayList<>();
        for (Path classFile : kernelFamily) {
            scan(classFile, offenders);
        }
        assertTrue(offenders.isEmpty(),
                () -> "循环内核只准依赖模型层（com.simplecli.llm / com.simplecli.ai）和自身，越界引用: "
                        + String.join(", ", offenders.subList(0, Math.min(10, offenders.size()))));
    }

    private static void scan(Path classFile, List<String> offenders) {
        String bytes = new String(readAllBytes(classFile), StandardCharsets.ISO_8859_1);
        int index = bytes.indexOf("com/simplecli/");
        while (index >= 0) {
            int end = index + "com/simplecli/".length();
            while (end < bytes.length() && isNameChar(bytes.charAt(end))) {
                end++;
            }
            String reference = bytes.substring(index, end);
            if (!isAllowed(reference)) {
                offenders.add(classFile.getFileName() + " -> " + reference);
            }
            index = bytes.indexOf("com/simplecli/", end);
        }
    }

    private static boolean isAllowed(String reference) {
        // 白名单 = 模型层接口 + 内核自身嵌套类型 + 内核自己的循环契约（同包的预算门与工具调度类型）。
        // 同包的模式实现（Agent、AgentOrchestrator 等）、render/、config/、tool/ 一律不在此列。
        return reference.startsWith("com/simplecli/llm/")
                || reference.startsWith("com/simplecli/ai/")
                || reference.startsWith("com/simplecli/agent/AgentExecutionKernel")
                || reference.startsWith("com/simplecli/agent/AgentBudget")
                || reference.equals("com/simplecli/agent/ToolExecutionResult")
                || reference.equals("com/simplecli/agent/ToolInvocation")
                || reference.equals("com/simplecli/llm")
                || reference.equals("com/simplecli/ai");
    }

    private static boolean isNameChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '/' || c == '_' || c == '$';
    }

    private static byte[] readAllBytes(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path findClassesDir() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 6; i++) {
            Path fromModuleDir = dir.resolve("target/classes");
            if (Files.isDirectory(fromModuleDir)) {
                return fromModuleDir;
            }
            Path fromRepoRoot = dir.resolve("simple-coding-agent/target/classes");
            if (Files.isDirectory(fromRepoRoot)) {
                return fromRepoRoot;
            }
            dir = dir.getParent();
            if (dir == null) {
                break;
            }
        }
        throw new IllegalStateException("找不到 simple-coding-agent/target/classes，请先完整编译再运行本测试");
    }
}
