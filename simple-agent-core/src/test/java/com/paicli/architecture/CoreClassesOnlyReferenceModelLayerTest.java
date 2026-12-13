package com.paicli.architecture;

import com.paicli.core.AgentExecutionKernel;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检查内核模块编译后对 PaiCLI 自有包的引用：只允许模型层和内核自身，
 * 不允许依赖应用、终端组件或评测。即使以后有人改了 pom 加进其他模块，这条测试也会检查实际引用。
 */
class CoreClassesOnlyReferenceModelLayerTest {

    @Test
    void coreClassesOnlyReferenceModelLayer() throws IOException, URISyntaxException {
        Path classes = Path.of(AgentExecutionKernel.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<Path> classFiles = new ArrayList<>();
        try (Stream<Path> files = Files.walk(classes)) {
            files.filter(path -> path.toString().endsWith(".class")).forEach(classFiles::add);
        }
        assertFalse(classFiles.isEmpty(), () -> "找不到 class 文件：" + classes);

        List<String> offenders = new ArrayList<>();
        for (Path classFile : classFiles) {
            scan(classFile, offenders);
        }
        assertTrue(offenders.isEmpty(),
                () -> "内核模块只准依赖模型层（com.paicli.llm / com.paicli.ai）和自身（com.paicli.core），越界引用: "
                        + String.join(", ", offenders.subList(0, Math.min(10, offenders.size()))));
    }

    private static void scan(Path classFile, List<String> offenders) throws IOException {
        String bytes = new String(Files.readAllBytes(classFile), StandardCharsets.ISO_8859_1);
        int index = bytes.indexOf("com/paicli/");
        while (index >= 0) {
            int end = index + "com/paicli/".length();
            while (end < bytes.length() && isNameChar(bytes.charAt(end))) {
                end++;
            }
            String reference = bytes.substring(index, end);
            if (!isAllowed(reference)) {
                offenders.add(classFile.getFileName() + " -> " + reference);
            }
            index = bytes.indexOf("com/paicli/", end);
        }
    }

    private static boolean isAllowed(String reference) {
        // 白名单 = 模型层接口 + 内核自身包（含嵌套类型）。
        // 应用（agent/、tool/、render/……）、终端组件（tui/）、评测（eval/）一律不在此列。
        return reference.startsWith("com/paicli/llm/")
                || reference.startsWith("com/paicli/ai/")
                || reference.startsWith("com/paicli/core/")
                || reference.equals("com/paicli/llm")
                || reference.equals("com/paicli/ai")
                || reference.equals("com/paicli/core");
    }

    private static boolean isNameChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '/' || c == '_' || c == '$';
    }
}
