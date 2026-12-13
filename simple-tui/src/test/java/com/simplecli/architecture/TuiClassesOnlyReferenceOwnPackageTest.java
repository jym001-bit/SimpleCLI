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
 * 架构守卫：simple-tui 是终端纯组件层，只准引用自己的包（com.simplecli.tui，第三方只允许 JLine）。
 * 编译产物里出现模型层、应用、评测的任何 com.simplecli 引用，都说明依赖方向被破坏
 * （组件层必须能独立编译、不反向依赖应用），直接失败。
 */
class TuiClassesOnlyReferenceOwnPackageTest {

    @Test
    void compiledClassesOnlyReferenceOwnPackage() throws IOException {
        Path dir = findClassesDir();
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(dir)) {
            files.filter(path -> path.toString().endsWith(".class"))
                    .forEach(path -> scan(dir, path, offenders));
        }
        assertTrue(offenders.isEmpty(),
                () -> "终端组件层只准引用自己的包（com.simplecli.tui），越界引用: "
                        + String.join(", ", offenders.subList(0, Math.min(10, offenders.size()))));
    }

    private static void scan(Path root, Path classFile, List<String> offenders) {
        String bytes = new String(readAllBytes(classFile), StandardCharsets.ISO_8859_1);
        int index = bytes.indexOf("com/simplecli/");
        while (index >= 0) {
            int end = index + "com/simplecli/".length();
            while (end < bytes.length() && isNameChar(bytes.charAt(end))) {
                end++;
            }
            String reference = bytes.substring(index, end);
            if (!reference.startsWith("com/simplecli/tui/")) {
                offenders.add(root.relativize(classFile) + " -> " + reference);
            }
            index = bytes.indexOf("com/simplecli/", end);
        }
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
            Path fromRepoRoot = dir.resolve("simple-tui/target/classes");
            if (Files.isDirectory(fromRepoRoot)) {
                return fromRepoRoot;
            }
            dir = dir.getParent();
            if (dir == null) {
                break;
            }
        }
        throw new IllegalStateException("找不到 simple-tui/target/classes，请先完整编译再运行本测试");
    }
}
