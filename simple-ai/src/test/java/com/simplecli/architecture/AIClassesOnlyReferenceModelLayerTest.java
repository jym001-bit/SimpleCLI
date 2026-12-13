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

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 架构守卫：simple-ai 是模型层，只准引用自己的两个包（llm、ai/runtime）。
 * 编译产物里出现终端组件、应用、评测的任何 com.simplecli 引用，都说明依赖方向被破坏
 * （模型层必须能独立编译、被底层复用），直接失败。扫描的是字节码：import、
 * 字段/方法描述符、字符串常量都算。
 */
class AIClassesOnlyReferenceModelLayerTest {

    @Test
    void compiledClassesOnlyReferenceOwnPackages() throws IOException {
        Path dir = findClassesDir();
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(dir)) {
            files.filter(path -> path.toString().endsWith(".class"))
                    .forEach(path -> scan(dir, path, offenders));
        }
        assertTrue(offenders.isEmpty(),
                () -> "模型层只准引用自己的包（com.simplecli.llm / com.simplecli.ai），越界引用: "
                        + String.join(", ", offenders.subList(0, Math.min(10, offenders.size()))));
    }

    private static void scan(Path root, Path classFile, List<String> offenders) {
        // ISO-8859-1 逐字节映射成字符，ASCII 模式串不会被 UTF-8 解码改写。
        String bytes = new String(readAllBytes(classFile), StandardCharsets.ISO_8859_1);
        int index = bytes.indexOf("com/simplecli/");
        while (index >= 0) {
            int end = index + "com/simplecli/".length();
            while (end < bytes.length() && isNameChar(bytes.charAt(end))) {
                end++;
            }
            String reference = bytes.substring(index, end);
            if (!isAllowed(reference)) {
                offenders.add(root.relativize(classFile) + " -> " + reference);
            }
            index = bytes.indexOf("com/simplecli/", end);
        }
    }

    private static boolean isAllowed(String reference) {
        return reference.startsWith("com/simplecli/llm/")
                || reference.startsWith("com/simplecli/ai/")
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
            // surefire 的工作目录通常是模块目录本身；从仓库根或其他位置运行时向上找。
            Path fromModuleDir = dir.resolve("target/classes");
            if (Files.isDirectory(fromModuleDir)) {
                return fromModuleDir;
            }
            Path fromRepoRoot = dir.resolve("simple-ai/target/classes");
            if (Files.isDirectory(fromRepoRoot)) {
                return fromRepoRoot;
            }
            dir = dir.getParent();
            if (dir == null) {
                break;
            }
        }
        throw new IllegalStateException("找不到 simple-ai/target/classes，请先完整编译再运行本测试");
    }
}
