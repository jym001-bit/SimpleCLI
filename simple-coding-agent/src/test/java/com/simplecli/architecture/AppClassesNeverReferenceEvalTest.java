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
 * 架构守卫：评测代码已拆到 simple-eval 模块，应用模块（含测试）不得引用评测包。
 * 这里扫描应用模块的编译产物：字节码里出现评测包名——import、字段/方法描述符、反射字符串都算——
 * 就说明有人把依赖方向改回了「应用依赖评测」，直接失败。
 *
 * 检测用的包名字符串拆成两段用 concat 拼接：如果写成整串字面量，javac 会把它折叠进
 * 本测试自己的常量池，扫描时就会误报自己。
 */
class AppClassesNeverReferenceEvalTest {

    private static final String EVAL_SLASH_FORM = "com/simplecli/".concat("eval");
    private static final String EVAL_DOT_FORM = "com.simplecli.".concat("eval");

    @Test
    void compiledProductClassesNeverMentionEval() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (String dirName : List.of("target/classes", "target/test-classes")) {
            Path dir = findDir(dirName);
            try (Stream<Path> files = Files.walk(dir)) {
                files.filter(path -> path.toString().endsWith(".class"))
                        .forEach(path -> scanClassFile(dir, path, offenders));
            }
        }
        assertTrue(offenders.isEmpty(),
                () -> "应用模块的产物引用了评测包（simple-eval 模块里的 " + EVAL_DOT_FORM
                        + "），依赖方向只能是评测依赖应用: "
                        + String.join(", ", offenders.subList(0, Math.min(10, offenders.size()))));
    }

    private static void scanClassFile(Path root, Path classFile, List<String> offenders) {
        // ISO-8859-1 逐字节映射成字符，ASCII 模式串不会被 UTF-8 解码改写。
        String bytes = new String(readAllBytes(classFile), StandardCharsets.ISO_8859_1);
        if (bytes.contains(EVAL_SLASH_FORM) || bytes.contains(EVAL_DOT_FORM)) {
            offenders.add(root.relativize(classFile).toString());
        }
    }

    private static byte[] readAllBytes(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path findDir(String relative) {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 6; i++) {
            // surefire 的工作目录通常是模块目录本身；从仓库根或其他位置运行时向上找。
            Path fromModuleDir = dir.resolve(relative);
            if (Files.isDirectory(fromModuleDir)) {
                return fromModuleDir;
            }
            Path fromRepoRoot = dir.resolve("simple-coding-agent/" + relative);
            if (Files.isDirectory(fromRepoRoot)) {
                return fromRepoRoot;
            }
            dir = dir.getParent();
            if (dir == null) {
                break;
            }
        }
        throw new IllegalStateException("找不到 simple-coding-agent/" + relative + "，请先完整编译再运行本测试");
    }
}
