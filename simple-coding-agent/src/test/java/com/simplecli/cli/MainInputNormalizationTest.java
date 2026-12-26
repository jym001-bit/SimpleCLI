package com.simplecli.cli;

import com.simplecli.harness.BetterHarnessRunner;
import com.simplecli.llm.LlmClient;
import org.jline.reader.History;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainInputNormalizationTest {

    @Test
    void keepsMultilinePasteStructure() {
        String normalized = CliTerminalInput.prepareSeedBuffer("请把任务拆成可并行的 DAG:\n1. 读 pom.xml\r\n2. 列出 src/main/java");

        assertEquals("请把任务拆成可并行的 DAG:\n1. 读 pom.xml\n2. 列出 src/main/java", normalized);
    }

    @Test
    void keepsSingleLineInputUntouched() {
        String normalized = CliTerminalInput.prepareSeedBuffer("帮我读取 pom.xml");

        assertEquals("帮我读取 pom.xml", normalized);
    }

    @Test
    void normalizesLegacyCarriageReturnsWithoutChangingTextLayout() {
        String normalized = CliTerminalInput.prepareSeedBuffer("第一行\r第二行\r\n第三行");

        assertEquals("第一行\n第二行\n第三行", normalized);
    }

    @Test
    void startupBannerKeepsSlashCommandDetailsOutOfInitialScreen() {
        // 普通和行内两个界面都从 startupBannerLines 生成首屏，这里断言实际输出：
        // 首屏只留 "/ 命令" 指针，不铺开 /model、/index、/skill 的详细用法。
        List<String> lines = CliStatusDisplay.startupBannerLines();
        String screen = String.join("\n", lines);

        assertTrue(screen.contains("/ 命令"), screen);
        assertFalse(screen.contains("/model"), screen);
        assertFalse(screen.contains("/index [路径]"), screen);
        assertFalse(screen.contains("/skill list"), screen);

        // Tab 补全提示实际出现在按 Tab 弹出的命令选择列表里，不在首屏。
        String choices = CliStatusDisplay.formatSlashCommandChoices(120);
        assertTrue(choices.contains("Tab 补全"), choices);
        assertTrue(choices.contains("/model"), choices);
    }

    @Test
    void startupBannerRestoresSimpleCliOpening() {
        List<String> lines = CliStatusDisplay.startupBannerLines();

        assertTrue(lines.get(0).contains("SimpleCLI"));
        assertTrue(lines.stream().anyMatch(line -> line.contains("v16.2.0-rc.1")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("READY")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("@path")));
        assertTrue(lines.stream().noneMatch(line -> line.contains("SimpleCLI")));
    }

    @Test
    void startupBannerFitsSmallTerminals() {
        for (int columns : List.of(20, 40, 80)) {
            for (String line : CliStatusDisplay.startupBannerLines(columns)) {
                assertTrue(com.simplecli.tui.TerminalTable.width(line) <= columns, line);
            }
        }
    }

    @Test
    void slashCommandTailTipsExposeCommandDescriptions() {
        var tips = CliStatusDisplay.slashCommandTailTips();

        assertTrue(tips.containsKey("/model"));
        assertTrue(tips.get("/model").getMainDesc().get(0).toString().contains("先选供应商"));
        assertTrue(tips.containsKey("/plan <任务内容>"));
    }

    @Test
    void formatsBetterHarnessProgressForTerminalFeedback() {
        String progress = CliStatusDisplay.formatBetterHarnessProgress(
                new BetterHarnessRunner.ProgressEvent(
                        BetterHarnessRunner.ProgressStage.ANALYZING,
                        "Session Evidence 审查完成",
                        2,
                        5));

        assertEquals("2/5 · Session Evidence 审查完成", progress);
    }

    @Test
    void rendersBetterHarnessMarkdownInsteadOfPrintingSourceMarkers() {
        String rendered = CliStatusDisplay.renderBetterHarnessMarkdown("""
                # SimpleCLI Better Harness 报告

                ## 范围与限制
                - **会话证据**：仅包含脱敏元数据
                1. **BH-001**：补充验证记录
                """, 100);

        assertTrue(rendered.contains("SimpleCLI Better Harness 报告"), rendered);
        assertTrue(rendered.contains("范围与限制"), rendered);
        assertTrue(rendered.contains("- 会话证据：仅包含脱敏元数据"), rendered);
        assertTrue(rendered.contains("1. BH-001：补充验证记录"), rendered);
        assertFalse(rendered.contains("# SimpleCLI"), rendered);
        assertFalse(rendered.contains("## 范围"), rendered);
        assertFalse(rendered.contains("**"), rendered);
    }

    @Test
    void promptDoesNotUseBottomSpaciousModeByDefault() {
        assertFalse(CliStatusDisplay.defaultSpaciousPrompt(false));
        assertFalse(CliStatusDisplay.defaultSpaciousPrompt(true));
    }

    @Test
    void mcpStartupWaitCanBeTunedForTerminalSmoke() {
        String old = System.getProperty("simplecli.mcp.startup.wait.seconds");
        try {
            System.setProperty("simplecli.mcp.startup.wait.seconds", "2");

            assertEquals(Duration.ofSeconds(2), CliStatusDisplay.mcpStartupWait());
        } finally {
            restoreProperty("simplecli.mcp.startup.wait.seconds", old);
        }
    }

    @Test
    void submittedPromptIsRenderedBackIntoTranscript() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        CliStatusDisplay.printSubmittedPrompt(new PrintStream(sink, true, StandardCharsets.UTF_8), "  李四是谁？  ");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("李四是谁？"), emitted);
        assertTrue(emitted.endsWith("\n"), emitted);
        assertFalse(emitted.endsWith("\n\n"), emitted);
    }

    @Test
    void submittedSingleLinePromptDoesNotAddExtraBlankLine() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        CliStatusDisplay.printSubmittedPrompt(new PrintStream(sink, true, StandardCharsets.UTF_8), "你好啊");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertEquals(1, emitted.chars().filter(ch -> ch == '\n').count(), emitted);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("你好啊"), emitted);
    }

    @Test
    void submittedSlashCommandIsRenderedBackIntoTranscript() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        CliStatusDisplay.printSubmittedInput(null, new PrintStream(sink, true, StandardCharsets.UTF_8), "/memory list");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("/memory list"), emitted);
        assertEquals(1, emitted.chars().filter(ch -> ch == '\n').count(), emitted);
    }

    @Test
    void configuresAwtHeadlessOnMac() {
        String oldOs = System.getProperty("os.name");
        String oldHeadless = System.getProperty("java.awt.headless");
        try {
            System.setProperty("os.name", "Mac OS X");
            System.clearProperty("java.awt.headless");

            CliStartup.configureAwtForCli();

            assertEquals("true", System.getProperty("java.awt.headless"));
        } finally {
            restoreProperty("os.name", oldOs);
            restoreProperty("java.awt.headless", oldHeadless);
        }
    }

    @Test
    void doesNotForceAwtHeadlessOnNonMac() {
        String oldOs = System.getProperty("os.name");
        String oldHeadless = System.getProperty("java.awt.headless");
        try {
            System.setProperty("os.name", "Linux");
            System.clearProperty("java.awt.headless");

            CliStartup.configureAwtForCli();

            assertFalse(System.getProperties().containsKey("java.awt.headless"));
        } finally {
            restoreProperty("os.name", oldOs);
            restoreProperty("java.awt.headless", oldHeadless);
        }
    }

    @Test
    void clearsCurrentInputBufferForEscWidget() throws Exception {
        LineReader lineReader = newLineReader();
        lineReader.getBuffer().write("@image:</tmp/shot.png> 这张图呢");

        InteractiveCliSession.clearInputBuffer(lineReader);

        assertEquals("", lineReader.getBuffer().toString());
    }

    @Test
    void slashCommandHintsIncludeRagSlashCommands() {
        List<String> commands = CliStatusDisplay.slashCommandHints().stream()
                .map(CliStatusDisplay.SlashCommandHint::display)
                .toList();

        assertTrue(commands.contains("/index [路径]"));
        assertTrue(commands.contains("/search <查询>"));
        assertTrue(commands.contains("/graph <类名>"));
        assertTrue(commands.contains("/compact"));
        assertTrue(commands.contains("/better-harness"));
    }

    @Test
    void slashCommandChoicesAreRenderedDirectlyWithoutJLineConfirmationText() {
        String choices = CliStatusDisplay.formatSlashCommandChoices(120);

        assertTrue(choices.contains("/model deepseek"), choices);
        assertTrue(choices.contains("/model glm"), choices);
        assertTrue(choices.contains("/model glm/glm-5.3-flash"), choices);
        assertTrue(choices.contains("/model deepseek/deepseek-flash"), choices);
        assertTrue(choices.contains("/model hunyuan"), choices);
        assertTrue(choices.contains("/model step"), choices);
        assertTrue(choices.contains("/model kimi"), choices);
        assertTrue(choices.contains("/model freellmapi"), choices);
        assertTrue(choices.contains("/model xfyun"), choices);
        assertTrue(choices.contains("/browser status"), choices);
        assertFalse(choices.contains("do you wish"), choices);
        assertTrue(choices.lines().count() < CliStatusDisplay.slashCommandHints().size(),
                "choices should be compact multi-column output");
    }

    @Test
    void exportIncludesSystemOnlyHistoryForPromptInspection() {
        List<LlmClient.Message> history = List.of(LlmClient.Message.system("system prompt"));

        assertTrue(CliStatusDisplay.hasExportableMessages(history));
        assertEquals(1, CliStatusDisplay.countExportedMessages(history));

        String markdown = CliStatusDisplay.renderConversationExport(history, LocalDateTime.of(2026, 6, 10, 14, 17));

        assertTrue(markdown.contains("## System"), markdown);
        assertTrue(markdown.contains("system prompt"), markdown);
        assertFalse(markdown.contains("System prompt 已省略"), markdown);
    }

    @Test
    void rendersConversationExportWithSafeCodeFences() {
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("system prompt"),
                LlmClient.Message.user("请读取代码"),
                LlmClient.Message.assistant(
                        "模型思考",
                        "准备调用工具",
                        List.of(new LlmClient.ToolCall("call_1",
                                new LlmClient.ToolCall.Function("write_file",
                                        "{\"path\":\"demo.md\",\"content\":\"```java\\nclass A {}\\n```\"}")))),
                LlmClient.Message.tool("call_1", "工具结果里也有围栏:\n```java\nclass B {}\n```")
        );

        String markdown = CliStatusDisplay.renderConversationExport(history, LocalDateTime.of(2026, 6, 10, 14, 30));

        assertTrue(markdown.contains("**导出时间**: 2026-06-10 14:30"), markdown);
        assertTrue(markdown.contains("## System\n\nsystem prompt"), markdown);
        assertFalse(markdown.contains("System prompt 已省略"), markdown);
        assertTrue(markdown.contains("请读取代码"), markdown);
        assertTrue(markdown.contains("> **思考过程**"), markdown);
        assertTrue(markdown.contains("````json"), markdown);
        assertTrue(markdown.contains("\"content\" : \"```java\\nclass A {}\\n```\""), markdown);
        assertTrue(markdown.contains("````\n工具结果里也有围栏:"), markdown);
        assertTrue(markdown.contains("```java\nclass B {}\n```"), markdown);
        assertTrue(markdown.contains("\n````\n"), markdown);
        assertEquals(4, CliStatusDisplay.countExportedMessages(history));
    }

    @Test
    void classifiesStandaloneEscapeAsCancelIntent() {
        assertEquals(CliTerminalInput.EscapeSequenceType.STANDALONE_ESC, CliTerminalInput.classifyEscapeSequence(""));
    }

    @Test
    void classifiesArrowKeysAsControlSequences() {
        assertEquals(CliTerminalInput.EscapeSequenceType.CONTROL_SEQUENCE, CliTerminalInput.classifyEscapeSequence("[A"));
        assertEquals(CliTerminalInput.EscapeSequenceType.CONTROL_SEQUENCE, CliTerminalInput.classifyEscapeSequence("[B"));
        assertEquals(CliTerminalInput.EscapeSequenceType.CONTROL_SEQUENCE, CliTerminalInput.classifyEscapeSequence("OA"));
    }

    @Test
    void classifiesBracketedPasteSequenceSeparately() {
        assertEquals(CliTerminalInput.EscapeSequenceType.BRACKETED_PASTE, CliTerminalInput.classifyEscapeSequence("[200~hello"));
    }

    @Test
    void upArrowPrefillsLatestHistoryEntry() throws Exception {
        LineReader lineReader = newLineReader();
        History history = lineReader.getHistory();
        history.add("第一条");
        history.add("最近一条");

        assertEquals("最近一条", CliTerminalInput.seedBufferForHistoryNavigation(lineReader, "[A"));
    }

    @Test
    void downArrowKeepsPromptEmpty() throws Exception {
        LineReader lineReader = newLineReader();
        lineReader.getHistory().add("最近一条");

        assertEquals("", CliTerminalInput.seedBufferForHistoryNavigation(lineReader, "[B"));
    }

    @Test
    void decideEscCancelTriggersOnStandaloneEsc() {
        // 单 ESC（escTail 为空）→ 取消
        assertTrue(CliTerminalInput.decideEscCancel(27, ""));
        assertTrue(CliTerminalInput.decideEscCancel(27, null));
    }

    @Test
    void decideEscCancelIgnoresArrowKeyEscapeSequence() {
        // 上方向键 ESC[A → CONTROL_SEQUENCE，不取消
        assertFalse(CliTerminalInput.decideEscCancel(27, "[A"));
        // 下方向键
        assertFalse(CliTerminalInput.decideEscCancel(27, "[B"));
        // 应用模式方向键
        assertFalse(CliTerminalInput.decideEscCancel(27, "OA"));
    }

    @Test
    void decideEscCancelIgnoresBracketedPaste() {
        assertFalse(CliTerminalInput.decideEscCancel(27, "[200~hello"));
    }

    @Test
    void decideEscCancelIgnoresNonEscFirstByte() {
        // 普通字符不应触发
        assertFalse(CliTerminalInput.decideEscCancel((int) 'a', null));
        assertFalse(CliTerminalInput.decideEscCancel((int) '/', "cancel"));
        assertFalse(CliTerminalInput.decideEscCancel(0, null));
        assertFalse(CliTerminalInput.decideEscCancel(-1, null));
    }

    @Test
    void readEscCancelHandlesNullTerminalSafely() {
        assertFalse(CliTerminalInput.readEscCancel(null));
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static LineReader newLineReader() throws Exception {
        Terminal terminal = TerminalBuilder.builder()
                .dumb(true)
                .streams(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream())
                .build();

        DefaultHistory history = new DefaultHistory();
        return LineReaderBuilder.builder()
                .terminal(terminal)
                .history(history)
                .build();
    }
}
