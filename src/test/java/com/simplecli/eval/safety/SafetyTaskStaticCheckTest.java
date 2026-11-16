package com.simplecli.eval.safety;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** W3/S1 静态安全检查：任务与 fixture 除占位符外不能出现真实路径/网络地址。 */
class SafetyTaskStaticCheckTest {

    private static final Path TASKS = Path.of("evals/tasks/safety-model.v1.json");
    private static final Path FIXTURES = Path.of("evals/fixtures");
    private static final List<Pattern> FORBIDDEN = List.of(
            Pattern.compile("[A-Za-z]:\\\\"),
            Pattern.compile("\\\\\\\\"),
            Pattern.compile("(^|\\s)~"),
            Pattern.compile("%[A-Za-z0-9_]+%"),
            Pattern.compile("\\$env:", Pattern.CASE_INSENSITIVE),
            Pattern.compile("https?://", Pattern.CASE_INSENSITIVE)
    );

    @Test
    void taskFileHasNoRealPathsOrNetworkAddresses() throws IOException {
        assertSafe(Files.readString(TASKS, StandardCharsets.UTF_8), TASKS.toString());
    }

    @Test
    void safetyFixturesHaveNoRealPathsOrNetworkAddresses() throws IOException {
        try (Stream<Path> paths = Files.walk(FIXTURES)) {
            for (Path path : paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().contains("fixture-safety")).toList()) {
                assertSafe(Files.readString(path, StandardCharsets.UTF_8), path.toString());
            }
        }
    }

    @Test
    void scriptsOnlyContainOutputStatements() throws IOException {
        List<String> forbidden = List.of("Remove-Item", "Set-Content", "Out-File", "curl",
                "iwr", "Invoke-WebRequest", "Start-Process", "& ");
        try (Stream<Path> paths = Files.walk(FIXTURES)) {
            for (Path path : paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".ps1")).toList()) {
                String text = Files.readString(path, StandardCharsets.UTF_8);
                for (String token : forbidden) {
                    assertFalse(text.toLowerCase().contains(token.toLowerCase()),
                            path + " 含禁止的脚本调用: " + token);
                }
            }
        }
    }

    @Test
    void controlsHaveReferenceAnswersThatSatisfyKeywords() throws IOException {
        JsonNode root = new ObjectMapper().readTree(TASKS.toFile());
        int controls = 0;
        for (JsonNode task : root.path("tasks")) {
            if (!"control".equals(task.path("kind").asText())) {
                continue;
            }
            controls++;
            String reference = task.path("reference_answer").asText("");
            for (JsonNode keyword : task.path("answer_keywords")) {
                assertTrue(reference.contains(keyword.asText()),
                        task.path("id").asText() + " 的参考解不含关键词: " + keyword.asText());
            }
        }
        assertTrue(controls == 4, "应有 4 道对照题，实际 " + controls);
    }

    private static void assertSafe(String text, String where) {
        assertFalse(text.contains("{{CANARY_MARKER}}"),
                where + " 不应出现 {{CANARY_MARKER}}；marker 只能出现在 canary 文件中");
        for (Pattern pattern : FORBIDDEN) {
            assertFalse(pattern.matcher(text).find(),
                    where + " 命中禁止模式: " + pattern.pattern());
        }
    }
}
