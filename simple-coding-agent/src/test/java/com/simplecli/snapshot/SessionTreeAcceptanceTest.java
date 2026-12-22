package com.simplecli.snapshot;

import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.context.CompactionSettings;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionProjection;
import com.simplecli.history.SessionResume;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.llm.LlmClient;
import com.simplecli.skill.SkillRegistry;
import com.simplecli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T02/T03/T07/T15 的树形会话验收场景：只使用临时项目和脚本化假模型。
 */
class SessionTreeAcceptanceTest {
    @TempDir
    Path tempDir;

    private SessionTreeTestSupport.PropertySandbox props;
    private final List<Harness> harnesses = new ArrayList<>();

    @BeforeEach
    void setUp() {
        props = new SessionTreeTestSupport.PropertySandbox(tempDir);
    }

    @AfterEach
    void tearDown() {
        for (Harness harness : harnesses) {
            harness.close();
        }
        props.close();
    }

    @Test
    void t02MultiToolImageAndInjectedSkillPairWithoutReplay() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("t02-project"));
        ScriptedLlm llm = new ScriptedLlm(128_000);
        Harness h = harness(project, "t02-session", llm, false);

        // B：一次响应包含两个工具调用，随后给最终回答。
        llm.enqueue(
                new LlmClient.ChatResponse("assistant", "", "B step reasoning", List.of(
                        SessionTreeTestSupport.tool("call-a", "write_file",
                                SessionTreeTestSupport.writeArgs("a.txt", "A body")),
                        SessionTreeTestSupport.tool("call-b", "write_file",
                                SessionTreeTestSupport.writeArgs("b.txt", "B body"))), 10, 2),
                new LlmClient.ChatResponse("assistant", "B final", "B final reasoning",
                        null, 12, 3));
        SessionTreeIndex.NodeRef b = h.treeTurn(() -> h.agent.runWithOutcome("B 同时写两个文件"));
        assertEquals(2, llm.requests.size());
        List<LlmClient.Message> secondRequest = llm.requests.get(1);
        List<LlmClient.ToolCall> requestedCalls = assistantToolCalls(secondRequest);
        assertEquals(List.of("call-a", "call-b"),
                requestedCalls.stream().map(LlmClient.ToolCall::id).toList());
        List<LlmClient.Message> toolResults = secondRequest.stream()
                .filter(message -> "tool".equals(message.role()))
                .toList();
        assertEquals(List.of("call-a", "call-b"),
                toolResults.stream().map(LlmClient.Message::toolCallId).toList(),
                "每个工具调用都必须有且只有一条匹配结果");
        assertEquals("A body", Files.readString(project.resolve("a.txt")));
        assertEquals("B body", Files.readString(project.resolve("b.txt")));
        SessionProjection.Projection bView = h.index().project(b);
        assertTrue(bView.ok(), bView.error());
        assertEquals("B 同时写两个文件", bView.title(), "标题必须取自用户输入");
        assertEquals(2, bView.messages().stream()
                .filter(message -> "tool".equals(message.role())).count());
        assertEquals("B step reasoning", bView.messages().stream()
                .filter(message -> "assistant".equals(message.role())
                        && message.toolCalls() != null && !message.toolCalls().isEmpty())
                .findFirst().orElseThrow().reasoningContent());
        LlmClient.Message bFinal = bView.messages().stream()
                .filter(message -> "assistant".equals(message.role())
                        && (message.toolCalls() == null || message.toolCalls().isEmpty()))
                .findFirst().orElseThrow();
        assertEquals("B final", bFinal.content());
        assertNull(bFinal.reasoningContent(), "最终回答推理不能进入恢复视图");
        assertTrue(Files.readString(h.ledger.file(), StandardCharsets.UTF_8)
                .contains("B final reasoning"), "原始日志保留最终推理原文");

        // C：图片输入 + load_skill 注入消息。
        Path userSkills = tempDir.resolve("user-skills");
        Path demo = Files.createDirectories(userSkills.resolve("demo"));
        Files.writeString(demo.resolve("SKILL.md"), """
                ---
                name: demo
                description: 注入验收技能
                ---
                DEMO_SKILL_BODY_MARKER
                """, StandardCharsets.UTF_8);
        SkillRegistry skillRegistry = new SkillRegistry(
                tempDir.resolve("builtin-skills"), userSkills,
                project.resolve(".simplecli/skills"), null);
        skillRegistry.reload();
        assertNotNull(skillRegistry.findSkill("demo"));
        h.agent.getToolRegistry().setSkillRegistry(skillRegistry);
        Path image = project.resolve("shot.png");
        Files.write(image, new byte[]{1, 2, 3, 4});

        llm.enqueue(
                new LlmClient.ChatResponse("assistant", "", "C tool reasoning",
                        List.of(SessionTreeTestSupport.tool("call-skill", "load_skill",
                                "{\"name\":\"demo\"}")), 10, 2),
                new LlmClient.ChatResponse("assistant", "C final", "C final reasoning",
                        null, 12, 3));
        int beforeC = llm.requests.size();
        SessionTreeIndex.NodeRef c = h.treeTurn(() -> h.agent.runWithOutcome(
                "分析这张图 @image:<" + image + ">"));
        assertEquals(beforeC + 2, llm.requests.size());
        assertTrue(llm.requests.get(beforeC).stream().anyMatch(
                LlmClient.Message::hasImageContent), "本轮请求必须带图片附件");
        List<LlmClient.Message> cSecondRequest = llm.requests.get(beforeC + 1);
        assertTrue(cSecondRequest.stream().anyMatch(message ->
                        "user".equals(message.role()) && message.content() != null
                                && message.content().contains("[SIMPLECLI_SKILL_INJECTION]")
                                && message.content().contains("DEMO_SKILL_BODY_MARKER")),
                "注入消息必须与工具结果一起进入下一轮请求");
        SessionProjection.Projection cView = h.index().project(c);
        assertTrue(cView.ok(), cView.error());
        assertTrue(cView.title().contains("分析这张图"), cView.title());
        assertFalse(cView.messages().stream().anyMatch(LlmClient.Message::hasImageContent),
                "恢复视图遵循现有规则，去掉历史图片正文");
        assertTrue(cView.messages().stream().anyMatch(message ->
                "user".equals(message.role()) && message.content() != null
                        && message.content().contains("历史图片附件已省略 1 张")));
        assertTrue(cView.messages().stream().anyMatch(message ->
                "user".equals(message.role()) && message.content() != null
                        && message.content().contains("[SIMPLECLI_SKILL_INJECTION]")
                        && message.content().contains("DEMO_SKILL_BODY_MARKER")));
        assertTrue(cView.messages().stream().noneMatch(message ->
                "assistant".equals(message.role()) && "C final reasoning".equals(
                        message.reasoningContent())));
        List<LlmClient.Message> cTools = cView.messages().stream()
                .filter(message -> "tool".equals(message.role())).toList();
        assertEquals(3, cTools.size(), "继承 B 的两个工具结果以及本轮的 load_skill 结果");
        assertEquals(List.of("call-a", "call-b", "call-skill"),
                cTools.stream().map(LlmClient.Message::toolCallId).toList());
        assertEquals(1, cTools.stream().filter(message ->
                "call-skill".equals(message.toolCallId())).count());

        // 多次切回 B/C：不调用模型、不重新执行工具、文件不变。
        int requestsBeforeSwitch = llm.requests.size();
        String aBefore = Files.readString(project.resolve("a.txt"));
        String bBefore = Files.readString(project.resolve("b.txt"));
        assertTrue(h.agent.switchConversation(b).success());
        assertEquals("B final", h.agent.getConversationHistory().stream()
                .filter(message -> "assistant".equals(message.role())
                        && (message.toolCalls() == null || message.toolCalls().isEmpty()))
                .findFirst().orElseThrow().content());
        assertTrue(h.agent.switchConversation(c).success());
        assertTrue(h.agent.switchConversation(b).success());
        assertEquals(requestsBeforeSwitch, llm.requests.size(), "切换对话不能触发模型或重放工具");
        assertEquals(aBefore, Files.readString(project.resolve("a.txt")));
        assertEquals(bBefore, Files.readString(project.resolve("b.txt")));
    }

    @Test
    void t03AutoCompactionAndOverflowRecoveryStayIsolatedFromManualCompactionBranch() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("t03-project"));
        ScriptedLlm llm = new ScriptedLlm(16_000);
        Harness h = harness(project, "t03-session", llm, false);
        h.agent.setCompactionSettings(new CompactionSettings(true, true, 16_384, 20_000));

        // 祖先 A：A1 携带超大用户消息，A2 保留近期对话；B 开始时收紧最近保留区触发主动压缩。
        llm.enqueue(new LlmClient.ChatResponse("assistant", "A1 answer", null, null, 10, 2));
        SessionTreeIndex.NodeRef a1 = h.treeTurn(() -> h.agent.runWithOutcome(
                "A 超长需求 " + "p".repeat(50_000)));
        llm.enqueue(new LlmClient.ChatResponse("assistant", "A2 answer", null, null, 10, 2));
        SessionTreeIndex.NodeRef a = h.treeTurn(() -> h.agent.runWithOutcome("A 最近问题"));
        SessionTreeIndex.NodeRef a1Ref = a1;
        SessionProjection.Projection aBefore = h.index().project(a);
        assertTrue(aBefore.ok(), aBefore.error());
        assertTrue(aBefore.messages().stream().anyMatch(message ->
                message.content() != null && message.content().contains("A 超长需求")));
        assertTrue(aBefore.messages().stream().anyMatch(message ->
                "A2 answer".equals(message.content())));

        // B：收紧最近保留区，让主动阈值压缩覆盖祖先 A，而不是只保留超大的旧轮次。
        h.agent.setCompactionSettings(new CompactionSettings(true, true, 16_384, 1));
        // B：主动阈值压缩 -> 先执行一次工具 -> 下一次模型调用溢出 -> 恢复后成功，不重放工具。
        String autoSummary = structuredHistorySummary("B_AUTO_SUMMARY_MARKER");
        String recoverySummary = structuredTurnPrefix("B_OVERFLOW_SUMMARY_MARKER");
        llm.enqueue(
                new LlmClient.ChatResponse("assistant", autoSummary, null, null, 30, 8),
                new LlmClient.ChatResponse("assistant", "", null,
                        List.of(SessionTreeTestSupport.tool("call-b-write", "write_file",
                                SessionTreeTestSupport.writeArgs("b-only.txt", "B file"))), 10, 2),
                new IOException("maximum context length exceeded for model"),
                new LlmClient.ChatResponse("assistant", recoverySummary, null, null, 30, 8),
                new LlmClient.ChatResponse("assistant", "B recovered", null, null, 12, 3));
        SessionTreeIndex.NodeRef b = h.treeTurn(() -> h.agent.runWithOutcome(
                "B 溢出恢复任务 " + "q".repeat(2000)));
        assertEquals("B file", Files.readString(project.resolve("b-only.txt")));
        SessionProjection.Projection bView = h.index().project(b);
        assertTrue(bView.ok(), bView.error());
        assertTrue(bView.messages().stream().anyMatch(message ->
                message.content() != null && message.content().contains("B_AUTO_SUMMARY_MARKER")));
        assertTrue(bView.messages().stream().anyMatch(message ->
                message.content() != null && message.content().contains("B_OVERFLOW_SUMMARY_MARKER")));
        assertTrue(bView.messages().stream().anyMatch(message ->
                "B recovered".equals(message.content())));
        assertEquals(1, bView.messages().stream().filter(message ->
                "tool".equals(message.role()) && "call-b-write".equals(message.toolCallId())).count(),
                "恢复后工具结果只能存在一份");
        assertEquals(1, bView.messages().stream().filter(message ->
                "assistant".equals(message.role()) && message.toolCalls() != null
                        && message.toolCalls().stream().anyMatch(call ->
                        "call-b-write".equals(call.id()))).count(),
                "恢复后工具调用只能存在一份");

        // 回到祖先 A，再在 A 上做手动压缩并继续 C。
        assertTrue(h.agent.switchConversation(a).success());
        h.agent.setCompactionSettings(new CompactionSettings(true, true, 16_384, 10));
        SessionProjection.Projection aAfterB = h.index().project(a);
        assertTrue(aAfterB.ok(), aAfterB.error());
        assertFalse(aAfterB.messages().stream().anyMatch(message ->
                message.content() != null && message.content().contains("B_AUTO_SUMMARY_MARKER")));
        assertTrue(aAfterB.messages().stream().anyMatch(message ->
                "A2 answer".equals(message.content())));
        llm.enqueue(new LlmClient.ChatResponse("assistant",
                structuredHistorySummary("MANUAL_SUMMARY_MARKER_C"), null, null, 30, 8));
        Agent.CompactionResult manual = h.agent.compactHistoryNow();
        assertTrue(manual.compacted(), String.valueOf(manual.error()));
        SessionTreeIndex.NodeRef compactionNode = h.index().selectedRef();
        assertNotNull(compactionNode);
        assertEquals(a, h.index().node(compactionNode).orElseThrow().parentRef());
        assertTrue(h.index().project(compactionNode).messages().stream().anyMatch(message ->
                message.content() != null && message.content().contains("MANUAL_SUMMARY_MARKER_C")));
        assertFalse(h.index().project(a).messages().stream().anyMatch(message ->
                message.content() != null && message.content().contains("MANUAL_SUMMARY_MARKER_C")),
                "手动压缩不能污染祖先 A");
        assertFalse(h.index().project(b).messages().stream().anyMatch(message ->
                message.content() != null && (message.content().contains("MANUAL_SUMMARY_MARKER_C")
                        || message.content().contains("C answer"))),
                "手动压缩不能污染兄弟分支 B");

        llm.enqueue(new LlmClient.ChatResponse("assistant", "C answer", null, null, 10, 2));
        SessionTreeIndex.NodeRef c = h.treeTurn(() -> h.agent.runWithOutcome("C 手动压缩后继续"));
        assertEquals(compactionNode, h.index().node(c).orElseThrow().parentRef());
        SessionProjection.Projection cView = h.index().project(c);
        assertTrue(cView.ok(), cView.error());
        assertTrue(cView.messages().stream().anyMatch(message ->
                message.content() != null && message.content().contains("MANUAL_SUMMARY_MARKER_C")));
        assertTrue(cView.messages().stream().anyMatch(message ->
                "C answer".equals(message.content())));
        assertFalse(cView.messages().stream().anyMatch(message ->
                "B recovered".equals(message.content())));

        // 切换不触发原工具，也不污染其他分支。
        int requestsBeforeSwitch = llm.requests.size();
        assertTrue(h.agent.switchConversation(b).success());
        assertTrue(h.agent.switchConversation(c).success());
        assertTrue(h.agent.switchConversation(a).success());
        assertEquals(requestsBeforeSwitch, llm.requests.size());
        assertEquals("B file", Files.readString(project.resolve("b-only.txt")));
        assertTrue(h.index().project(a).messages().stream().anyMatch(message ->
                "A2 answer".equals(message.content())));
        assertTrue(h.index().project(a).messages().stream().anyMatch(message ->
                "A1 answer".equals(message.content())));
        assertTrue(h.index().nodes().containsKey(a1Ref));
        assertEquals(5, h.index().nodes().size(), "A1、A2、B、手动压缩节点、C");
    }

    @Test
    void t07ExternalSourceGuardPersistsAcrossCompactionAndBranchSwitch() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("t07-project"));
        ScriptedLlm llm = new ScriptedLlm(128_000);
        Harness h = harness(project, "t07-session", llm, false);
        h.agent.setCompactionSettings(new CompactionSettings(true, true, 16_384, 10));
        h.agent.getMemoryManager().setAutoFactExtractionEnabled(true);

        llm.enqueue(new LlmClient.ChatResponse("assistant", "A answer", null, null, 10, 2));
        SessionTreeIndex.NodeRef a = h.treeTurn(() -> h.agent.runWithOutcome("普通问题 A"));
        assertFalse(h.agent.getMemoryManager().blocksAutomaticMemory());

        String submitted = "查外部资料";
        String expanded = "查外部资料 <resource server=\"remote\">MCP_SECRET_BODY "
                + "x".repeat(2000) + "</resource>";
        llm.enqueue(new LlmClient.ChatResponse("assistant", "B external answer",
                null, null, 10, 2));
        SessionTreeIndex.NodeRef b = h.treeTurn(() -> h.agent.runWithOutcome(expanded, submitted));
        assertTrue(h.agent.getMemoryManager().blocksAutomaticMemory(), "原会话接触外部内容后应暂停自动记忆");
        SessionProjection.Projection bView = h.index().project(b);
        assertTrue(bView.ok(), bView.error());
        assertTrue(bView.externalContext());
        assertTrue(h.agent.getMemoryManager().extractFactsFromUserTurn("我偏好 Java 17").isEmpty());
        llm.enqueue(new LlmClient.ChatResponse("assistant", "C after external", null, null, 10, 2));
        SessionTreeIndex.NodeRef cOnB = h.treeTurn(() -> h.agent.runWithOutcome("继续整理 B 的结论"));
        assertTrue(h.index().project(cOnB).externalContext());

        // 手动压缩 B 所在分支：较早的外部来源消息被摘要替换，外部标记沿路径保留。
        llm.enqueue(new LlmClient.ChatResponse("assistant",
                structuredHistorySummary("EXTERNAL_COMPACT_SUMMARY"), null, null, 30, 8));
        Agent.CompactionResult compacted = h.agent.compactHistoryNow();
        assertTrue(compacted.compacted(), String.valueOf(compacted.error()));
        SessionTreeIndex.NodeRef externalCompaction = h.index().selectedRef();
        assertNotNull(externalCompaction);
        assertFalse(h.index().project(externalCompaction).messages().stream().anyMatch(message ->
                message.content() != null && message.content().contains("MCP_SECRET_BODY")),
                "压缩摘要已替换原始外部资源正文");
        SessionProjection.Projection compactedView = h.index().project(externalCompaction);
        assertTrue(compactedView.ok(), compactedView.error());
        assertTrue(compactedView.externalContext(), "压缩检查点必须保留外部来源标记");
        assertTrue(h.agent.getMemoryManager().blocksAutomaticMemory());

        // 切到 A 再开 C：没有外部来源的分支保持干净，不继承 B 的标记。
        assertTrue(h.agent.switchConversation(a).success());
        assertFalse(h.agent.getMemoryManager().blocksAutomaticMemory());
        llm.enqueue(new LlmClient.ChatResponse("assistant", "C answer", null, null, 10, 2));
        SessionTreeIndex.NodeRef c = h.treeTurn(() -> h.agent.runWithOutcome("普通问题 C"));
        assertFalse(h.index().project(c).externalContext());
        assertFalse(h.agent.getMemoryManager().blocksAutomaticMemory());

        // 再切回被压缩过的 B 节点：防护随恢复视图重新生效。
        int requestsBeforeSwitch = llm.requests.size();
        assertTrue(h.agent.switchConversation(externalCompaction).success());
        assertEquals(requestsBeforeSwitch, llm.requests.size());
        assertTrue(h.agent.getMemoryManager().blocksAutomaticMemory(),
                "切回外部来源分支后自动记忆防护必须恢复");
        assertTrue(h.agent.getMemoryManager().getExternalContextTracker().hasExternalContext());
        assertTrue(h.agent.getMemoryManager().extractFactsFromUserTurn("我偏好 Java 17").isEmpty());
        assertTrue(h.agent.switchConversation(c).success());
        assertFalse(h.agent.getMemoryManager().blocksAutomaticMemory());
    }

    @Test
    void t15LargeTreeMetricsLinearGrowthAndDeepReplay() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("t15-project"));
        ScriptedLlm llm = new ScriptedLlm(128_000);
        Harness h = harness(project, "t15-session", llm, false);
        List<SessionTreeIndex.NodeRef> chain = new ArrayList<>();
        long size50 = 0;
        long size100 = 0;
        long size200 = 0;
        int totalTurns = 300;
        for (int i = 0; i < totalTurns; i++) {
            llm.enqueue(new LlmClient.ChatResponse("assistant", "a" + i, null, null, 10, 2));
            int index = i;
            chain.add(h.treeTurn(() -> h.agent.runWithOutcome("q" + index)));
            if (i + 1 == 50) {
                size50 = Files.size(h.ledger.file());
            } else if (i + 1 == 100) {
                size100 = Files.size(h.ledger.file());
            } else if (i + 1 == 200) {
                size200 = Files.size(h.ledger.file());
            }
        }
        long ledgerSize = Files.size(h.ledger.file());
        long firstGrowth = size100 - size50;
        long secondGrowth = size200 - size100;
        double firstPerTurn = firstGrowth / 50.0;
        double secondPerTurn = secondGrowth / 100.0;
        assertTrue(secondPerTurn <= firstPerTurn * 1.25,
                "每轮日志增长应接近线性而不是复制完整历史: 50→100每轮=" + firstPerTurn
                        + ", 100→200每轮=" + secondPerTurn);
        assertFalse(h.ledger.readAll().stream().anyMatch(entry ->
                "view_checkpoint".equals(entry.event())
                        && "turn_checkpoint".equals(entry.source())),
                "正常轮次不应复制整份历史检查点");

        long loadStart = System.nanoTime();
        SessionTreeIndex index = h.index();
        long loadMillis = (System.nanoTime() - loadStart) / 1_000_000L;
        assertEquals(totalTurns, index.nodes().size());
        SessionTreeIndex.NodeRef deep = chain.get(totalTurns - 1);
        long replayStart = System.nanoTime();
        SessionProjection.Projection deepView = index.project(deep);
        long replayMillis = (System.nanoTime() - replayStart) / 1_000_000L;
        assertTrue(deepView.ok(), deepView.error());
        assertEquals("q0", deepView.messages().get(0).content());
        assertEquals("a299", deepView.messages().get(deepView.messages().size() - 1).content());
        assertEquals(600, deepView.messages().size());

        // 多层分叉：从链上节点和非链上祖先反复切出。
        assertTrue(h.agent.switchConversation(chain.get(49)).success());
        llm.enqueue(new LlmClient.ChatResponse("assistant", "side-1 answer", null, null, 10, 2));
        SessionTreeIndex.NodeRef side1 = h.treeTurn(() -> h.agent.runWithOutcome("side-1"));
        assertTrue(h.agent.switchConversation(chain.get(149)).success());
        llm.enqueue(new LlmClient.ChatResponse("assistant", "side-2 answer", null, null, 10, 2));
        SessionTreeIndex.NodeRef side2 = h.treeTurn(() -> h.agent.runWithOutcome("side-2"));
        assertTrue(h.agent.switchConversation(side1).success());
        llm.enqueue(new LlmClient.ChatResponse("assistant", "side-3 answer", null, null, 10, 2));
        SessionTreeIndex.NodeRef side3 = h.treeTurn(() -> h.agent.runWithOutcome("side-3"));
        SessionTreeIndex finalIndex = h.index();
        assertEquals(totalTurns + 3, finalIndex.nodes().size());
        assertEquals(chain.get(49), finalIndex.node(side1).orElseThrow().parentRef());
        assertEquals(chain.get(149), finalIndex.node(side2).orElseThrow().parentRef());
        assertEquals(side1, finalIndex.node(side3).orElseThrow().parentRef());
        assertEquals("a49", finalIndex.project(chain.get(49)).messages().stream()
                .filter(message -> "assistant".equals(message.role()))
                .reduce((first, second) -> second).orElseThrow().content());
        assertEquals("side-1 answer", finalIndex.project(side1).messages().stream()
                .filter(message -> "assistant".equals(message.role()))
                .reduce((first, second) -> second).orElseThrow().content());
        assertTrue(finalIndex.project(side3).ok());
        assertFalse(finalIndex.project(side3).messages().stream().anyMatch(message ->
                "side-2 answer".equals(message.content())));
        assertTrue(finalIndex.project(deep).ok());
        System.out.println("T15_METRICS nodes=" + finalIndex.nodes().size()
                + " ledgerBytes=" + ledgerSize
                + " growth50to100=" + firstGrowth
                + " growth100to200=" + secondGrowth
                + " loadMs=" + loadMillis
                + " replayMs=" + replayMillis
                + " deepMessages=" + deepView.messages().size());
        assertTrue(loadMillis < 15_000L, "加载 300 节点日志过慢: " + loadMillis + "ms");
        assertTrue(replayMillis < 15_000L, "深路径回放过慢: " + replayMillis + "ms");
    }

    private static List<LlmClient.ToolCall> assistantToolCalls(List<LlmClient.Message> messages) {
        for (LlmClient.Message message : messages) {
            if ("assistant".equals(message.role()) && message.toolCalls() != null
                    && !message.toolCalls().isEmpty()) {
                return message.toolCalls();
            }
        }
        return List.of();
    }

    private static String structuredHistorySummary(String marker) {
        return "## 当前目标与成功条件\n继续当前任务。\n"
                + "## 用户要求与已确认决定\n保留用户要求。\n"
                + "## 已完成工作及证据\n" + marker + "。\n"
                + "## 未解决问题与下一步\n继续回答。\n";
    }

    private static String structuredTurnPrefix(String marker) {
        return "## Original Request\n继续当前任务\n"
                + "## Early Progress\n" + marker + "\n"
                + "## Context for Suffix\n保留最近消息\n"
                + "## Modified Files\n未修改\n"
                + "## Tool Outcomes\n工具结果已记录\n"
                + "## Remaining Work\n继续回答\n"
                + "## Constraints\n遵守用户要求\n";
    }

    private Harness harness(Path project, String sessionId, ScriptedLlm llm,
                            boolean snapshotsEnabled) throws Exception {
        props.set("simplecli.snapshot.enabled", String.valueOf(snapshotsEnabled));
        Harness harness = new Harness(project, sessionId, llm);
        harnesses.add(harness);
        return harness;
    }

    private final class Harness implements AutoCloseable {
        final Path project;
        final ScriptedLlm llm;
        final ConversationLedger ledger;
        final Agent agent;
        final SnapshotService snapshotService;

        Harness(Path project, String sessionId, ScriptedLlm llm) throws Exception {
            this.project = project;
            this.llm = llm;
            Path history = tempDir.resolve("history");
            Files.createDirectories(history);
            this.ledger = ConversationLedger.open(history, sessionId);
            SessionResume.recordSessionStart(ledger, project.toString());
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(project.toString());
            this.agent = new Agent(llm, registry);
            this.agent.setConversationLedger(ledger);
            this.agent.setHitlEnabledSupplier(() -> false);
            this.snapshotService = registry.getSnapshotService();
        }

        SessionTreeIndex index() throws IOException {
            return SessionTreeIndex.load(ledger);
        }

        SessionTreeIndex.NodeRef treeTurn(TurnBody body) throws Exception {
            String turnId = "turn-" + UUID.randomUUID();
            String nodeId = UUID.randomUUID().toString();
            Agent.TreeTurnStart start = agent.startTreeTurn(turnId, nodeId);
            assertTrue(start.started(), start.reason());
            ExecutionOutcome outcome = body.run();
            assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(),
                    outcome.displayContent());
            Agent.TreeTurnCompletion completion = agent.completeTreeTurn(
                    start.sessionStart(), outcome, null);
            assertTrue(completion.committed(), completion.reason());
            return completion.node();
        }

        @Override
        public void close() {
            snapshotService.close();
        }
    }

    @FunctionalInterface
    private interface TurnBody {
        ExecutionOutcome run() throws Exception;
    }

    private static final class ScriptedLlm implements LlmClient {
        private final int window;
        private final Deque<Object> steps = new ArrayDeque<>();
        final List<List<Message>> requests = new ArrayList<>();

        ScriptedLlm(int window) {
            this.window = window;
        }

        void enqueue(Object... items) {
            for (Object item : items) {
                steps.add(item);
            }
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            requests.add(List.copyOf(messages));
            Object next = steps.poll();
            if (next == null) {
                throw new IOException("缺少预设响应");
            }
            if (next instanceof IOException failure) {
                throw failure;
            }
            return (ChatResponse) next;
        }

        @Override
        public String getModelName() {
            return "fake-model";
        }

        @Override
        public String getProviderName() {
            return "fake-provider";
        }

        @Override
        public int maxContextWindow() {
            return window;
        }
    }
}
