package com.simplecli.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.history.BranchSummaries;
import com.simplecli.history.BranchSummarizer;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionProjection;
import com.simplecli.history.SessionResume;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.history.TreeSession;
import com.simplecli.llm.LlmClient;
import com.simplecli.snapshot.SnapshotService;
import com.simplecli.snapshot.WorkspaceRestoreService;
import com.simplecli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分支摘要切换的行为测试（全部使用假模型，不调用真实模型）。
 * 覆盖：材料范围、三态选择/默认/取消/非法输入、摘要成功挂载与后续继承、
 * 重启重建、失败回退、上下文容量拒绝、联动恢复与生成期间文件变化的复核。
 */
class BranchSummarySwitchTest {
    private static final String SUMMARY = "离开分支摘要：尝试了 C 方案，已确认失败原因";

    @TempDir
    Path tempDir;

    private final List<String[]> savedProps = new ArrayList<>();
    private final List<SnapshotService> services = new ArrayList<>();

    @BeforeEach
    void setUp() {
        set("simplecli.snapshot.dir", tempDir.resolve("snapshots").toString());
        set("simplecli.snapshot.enabled", "true");
        set("simplecli.memory.dir", tempDir.resolve("memory").toString());
        set("simplecli.sessionTree.dir", tempDir.resolve("private").toString());
        set("simplecli.restore.lock.timeout.ms", "1500");
        set("simplecli.restore.idle.timeout.ms", "800");
    }

    @AfterEach
    void tearDown() {
        for (SnapshotService service : services) {
            service.close();
        }
        services.clear();
        for (int i = savedProps.size() - 1; i >= 0; i--) {
            String key = savedProps.get(i)[0];
            String old = savedProps.get(i)[1];
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
        savedProps.clear();
    }

    private void set(String key, String value) {
        savedProps.add(new String[]{key, System.getProperty(key)});
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static String writeArgs(String path, String content) {
        try {
            return new ObjectMapper().writeValueAsString(Map.of("path", path, "content", content));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static LlmClient.ToolCall tool(String id, String path, String content) {
        return new LlmClient.ToolCall(id, new LlmClient.ToolCall.Function(
                "write_file", writeArgs(path, content)));
    }

    private static LlmClient.ChatResponse toolResponse(LlmClient.ToolCall... calls) {
        return new LlmClient.ChatResponse("assistant", "", null, List.of(calls), 10, 2);
    }

    private static LlmClient.ChatResponse answer(String text) {
        return new LlmClient.ChatResponse("assistant", text, null, null, 10, 2);
    }

    private Harness harness(Path project, String sessionId, boolean snapshotsEnabled) throws Exception {
        set("simplecli.snapshot.enabled", String.valueOf(snapshotsEnabled));
        Files.createDirectories(project);
        ConversationLedger ledger = ConversationLedger.open(tempDir.resolve("history"), sessionId);
        SessionResume.recordSessionStart(ledger, project.toString());
        RecordingLlm llm = new RecordingLlm();
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        Agent agent = new Agent(llm, registry);
        agent.setConversationLedger(ledger);
        agent.setHitlEnabledSupplier(() -> false);
        SnapshotService snapshotService = registry.getSnapshotService();
        services.add(snapshotService);
        return new Harness(project, ledger, llm, agent, snapshotService);
    }

    private final class Harness {
        final Path project;
        final ConversationLedger ledger;
        final RecordingLlm llm;
        final Agent agent;
        final SnapshotService snapshotService;
        SessionTreeIndex.NodeRef lastNode;

        Harness(Path project, ConversationLedger ledger, RecordingLlm llm, Agent agent,
                SnapshotService snapshotService) {
            this.project = project;
            this.ledger = ledger;
            this.llm = llm;
            this.agent = agent;
            this.snapshotService = snapshotService;
        }

        SessionTreeIndex index() throws IOException {
            return SessionTreeIndex.load(ledger);
        }

        SessionTreeIndex.NodeRef turn(String input, List<LlmClient.ChatResponse> responses)
                throws Exception {
            llm.enqueue(responses);
            String turnId = "react-" + UUID.randomUUID();
            String nodeId = UUID.randomUUID().toString();
            Agent.TreeTurnStart start = agent.startTreeTurn(turnId, nodeId);
            assertTrue(start.started(), start.reason());
            ExecutionOutcome[] holder = new ExecutionOutcome[1];
            SnapshotService.TreeTurnCapture<ExecutionOutcome> capture = snapshotService.runTreeTurn(
                    turnId, "test", () -> {
                        holder[0] = agent.runWithOutcome(input);
                        return holder[0];
                    });
            assertEquals(ExecutionOutcome.Reason.COMPLETED, holder[0].reason());
            SessionTreeIndex.SnapshotRef snapshot = new SessionTreeIndex.SnapshotRef(
                    turnId,
                    capture.pre() != null && capture.pre().captured() ? capture.preCommitId() : "",
                    capture.complete() ? capture.postCommitId() : "",
                    capture.complete(), capture.complete() ? "" : capture.missingReason(), false);
            Agent.TreeTurnCompletion completion = agent.completeTreeTurn(
                    start.sessionStart(), holder[0], snapshot);
            assertTrue(completion.committed(), completion.reason());
            lastNode = completion.node();
            return lastNode;
        }

        WorkspaceRestoreService restore() {
            return new WorkspaceRestoreService(
                    project, snapshotService, tempDir.resolve("private"), 1500, 800);
        }
    }

    /** 按脚本依次返回选择，同时记录每次看到的提示词。 */
    private static TreeCommandHandler.SummaryChoice choices(List<String> prompts,
                                                            BranchSummaries.Choice... choices) {
        Queue<BranchSummaries.Choice> queue = new ArrayDeque<>(List.of(choices));
        return prompt -> {
            prompts.add(prompt);
            return queue.isEmpty() ? BranchSummaries.Choice.CANCELLED : queue.poll();
        };
    }

    private static int markerCount(List<LlmClient.Message> messages) {
        int count = 0;
        for (LlmClient.Message message : messages) {
            if (message != null && message.content() != null
                    && message.content().contains(BranchSummaries.SUMMARY_MARKER)) {
                count++;
            }
        }
        return count;
    }

    private static LlmClient.Message lastUserMessage(List<LlmClient.Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).role())) {
                return messages.get(i);
            }
        }
        return null;
    }

    @Test
    void conversationSummarySwitchAttachesReferenceChildAndDoesNotPolluteOriginalNode()
            throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("p1"));
        Harness h = harness(project, "s-summary", false);
        h.turn("A 根任务", List.of(answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B 分支任务", List.of(answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertTrue(h.agent.switchConversation(a).success());
        h.turn("C 分支任务", List.of(answer("C done")));
        SessionTreeIndex.NodeRef c = h.lastNode;
        int requestsBeforeSwitch = h.llm.requests.size();
        int nodesBefore = h.index().nodes().size();

        // 当前在 C，切到兄弟 B：先选 1 生成摘要。
        h.llm.enqueue(List.of(answer(SUMMARY)));
        TreeCommandHandler.Result switched = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.GENERATE));
        assertTrue(switched.selectionChanged(), switched.output());
        assertTrue(switched.output().contains("摘要子节点"), switched.output());

        // 只多了 1 个摘要模型请求，且请求不带工具；材料只含离开分支 C，不含公共祖先 A 和目标 B。
        assertEquals(requestsBeforeSwitch + 1, h.llm.requests.size());
        List<LlmClient.Message> summaryRequest = h.llm.requests.get(h.llm.requests.size() - 1);
        assertTrue(h.llm.toolLists.get(h.llm.toolLists.size() - 1) == null,
                "摘要请求不提供工具");
        String summaryPrompt = summaryRequest.get(summaryRequest.size() - 1).content();
        assertTrue(summaryPrompt.contains("C 分支任务"), summaryPrompt);
        assertFalse(summaryPrompt.contains("A 根任务"), "公共祖先不应进入摘要材料");
        assertFalse(summaryPrompt.contains("B 分支任务"), "目标分支不应进入摘要材料");

        SessionTreeIndex after = h.index();
        assertEquals(nodesBefore + 1, after.nodes().size());
        SessionTreeIndex.NodeRef summaryRef = after.selectedRef();
        assertNotNull(summaryRef);
        assertFalse(summaryRef.equals(b), "选中节点应是摘要子节点而不是原目标");
        SessionTreeIndex.Node summaryNode = after.node(summaryRef).orElseThrow();
        assertEquals("branch_summary", summaryNode.kind());
        assertEquals(b, summaryNode.parentRef(), "摘要节点挂在原目标下");
        assertTrue(summaryNode.usable(), summaryNode.unavailableReason());
        assertTrue(after.children(b).stream().anyMatch(node -> node.ref().equals(summaryRef)));
        assertTrue(summaryNode.inheritedSnapshot());
        assertEquals(after.effectiveSnapshot(b).toMap(), after.effectiveSnapshot(summaryRef).toMap());
        // 原目标 B 不变：父节点仍是 A，视图不带摘要。
        assertEquals(a, after.node(b).orElseThrow().parentRef());
        SessionProjection.Projection targetView = after.project(b);
        assertTrue(targetView.ok(), targetView.error());
        assertEquals(0, markerCount(targetView.messages()));

        // 检查点一次性保存：选中摘要节点 + 摘要元数据 + 目标原引用 + 消息含一条摘要。
        ConversationLedger.Entry checkpoint = latestTreeSwitch(h.ledger);
        assertNotNull(checkpoint);
        assertEquals("conversation", checkpoint.metadata().get("mode"));
        @SuppressWarnings("unchecked")
        Map<String, Object> branchMeta = (Map<String, Object>) checkpoint.metadata().get("branchSummary");
        assertEquals(summaryRef.nodeId(), branchMeta.get("nodeId"));
        assertEquals(b, SessionTreeIndex.NodeRef.fromMap(branchMeta.get("targetRef")));
        assertEquals(c, SessionTreeIndex.NodeRef.fromMap(branchMeta.get("sourceRef")));
        assertEquals(SUMMARY, branchMeta.get("summary"));
        assertEquals(Boolean.FALSE, branchMeta.get("truncated"));
        assertEquals(summaryRef, SessionTreeIndex.NodeRef.fromMap(checkpoint.metadata().get("selectedRef")));
        @SuppressWarnings("unchecked")
        List<Object> storedMessages = (List<Object>) checkpoint.metadata().get("messages");
        assertEquals(1, markerCountFromRaw(storedMessages), "检查点视图里只应有一条摘要消息");

        // 重复切换不递归：从摘要节点切回父节点 B，离开分支只剩摘要节点本身，应静默跳过。
        TreeCommandHandler.Result repeat = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                prompt -> {
                    throw new AssertionError("离开分支只有旧摘要节点时不应再询问摘要");
                });
        assertTrue(repeat.selectionChanged(), repeat.output());
        assertEquals(b, h.index().selectedRef());
        assertEquals(requestsBeforeSwitch + 1, h.llm.requests.size());
        // B 切回摘要节点 S 属于向已有后代前进，同样不询问、不调用模型。
        TreeCommandHandler.Result forward = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(summaryRef.nodeId()), h.restore(), prompt -> true,
                prompt -> {
                    throw new AssertionError("目标是当前节点的后代时不应询问摘要");
                });
        assertTrue(forward.selectionChanged(), forward.output());
        assertEquals(summaryRef, h.index().selectedRef());
        assertEquals(1, markerCount(h.agent.getConversationHistory()));
        assertEquals(requestsBeforeSwitch + 1, h.llm.requests.size());

        // 后续真实轮次：模型请求里恰好看到一次摘要，新节点是摘要节点的子节点。
        h.llm.enqueue(List.of(answer("G done")));
        h.turn("G 基于摘要继续", List.of(answer("G done")));
        SessionTreeIndex.NodeRef g = h.lastNode;
        assertEquals(summaryRef, h.index().node(g).orElseThrow().parentRef());
        List<LlmClient.Message> realRequest = h.llm.requests.get(h.llm.requests.size() - 1);
        assertEquals(1, markerCount(realRequest), "后续请求应只带一条摘要，不重复拼接");
        assertEquals(1, markerCount(h.agent.getConversationHistory()));
        LlmClient.Message summaryMessage = realRequest.stream()
                .filter(BranchSummaries::isBranchSummary).findFirst().orElseThrow();
        assertTrue(summaryMessage.content().contains(SUMMARY), summaryMessage.content());
        assertTrue(summaryMessage.content().contains("历史参考"), summaryMessage.content());
        assertEquals("assistant", realRequest.get(realRequest.indexOf(summaryMessage) + 1).role());

        // 直接切回 B：目标视图不含摘要；回到摘要节点时视图仍一致。
        TreeCommandHandler.Result backToB = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.DIRECT));
        assertTrue(backToB.selectionChanged(), backToB.output());
        assertEquals(0, markerCount(h.agent.getConversationHistory()));
        assertEquals(b, h.index().selectedRef());
        SessionTreeIndex.NodeRef summaryRef2 = summaryRef;
        assertTrue(h.agent.switchConversation(summaryRef2).success());
        assertEquals(1, markerCount(h.agent.getConversationHistory()));

        // /tree 显示分支摘要标签与说明。
        TreeCommandHandler.Result tree = TreeCommandHandler.handleTree(h.agent, null);
        assertTrue(tree.output().contains("分支摘要"), tree.output());
        assertTrue(tree.output().contains("不改文件"), tree.output());
        TreeCommandHandler.Result detail =
                TreeCommandHandler.handleTree(h.agent, SessionTreeIndex.shortId(summaryRef.nodeId()));
        assertTrue(detail.output().contains("分支摘要节点"), detail.output());
    }

    @Test
    void materialScopeSilentSkipsAndOldApiCompatibility() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("p2"));
        Harness h = harness(project, "s-scope", false);
        h.turn("A 根", List.of(answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B 子", List.of(answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertTrue(h.agent.switchConversation(a).success());
        h.turn("C 子", List.of(answer("C done")));
        SessionTreeIndex.NodeRef c = h.lastNode;

        // C -> B：只取 C 节点的原始消息，按时间顺序。
        SessionTreeIndex index = h.index();
        BranchSummaries.Material sibling = BranchSummaries.collect(index, b);
        assertTrue(sibling.applicable(), sibling.skipReason());
        assertEquals(c, sibling.sourceRef());
        assertEquals(1, sibling.turnCount());
        List<String> texts = sibling.messages().stream().map(LlmClient.Message::content).toList();
        assertTrue(texts.contains("C 子"), texts.toString());
        assertFalse(texts.contains("A 根"), texts.toString());
        assertFalse(texts.contains("B 子"), texts.toString());
        assertTrue(texts.indexOf("C 子") < texts.size() - 1
                && texts.contains("C done"), "用户消息在助手回复之前");

        // 同节点：不支持摘要。
        assertFalse(BranchSummaries.collect(index, c).applicable());
        // 当前是祖先 A，目标是后代 C：静默跳过，不询问、不调用模型。
        assertTrue(h.agent.switchConversation(a).success());
        SessionTreeIndex fromAncestor = h.index();
        BranchSummaries.Material descendant = BranchSummaries.collect(fromAncestor, c);
        assertFalse(descendant.applicable());
        assertFalse(descendant.explainSkip());
        AtomicInteger asked = new AtomicInteger();
        int modelCallsBefore = h.llm.requests.size();
        TreeCommandHandler.Result toDescendant = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(c.nodeId()), h.restore(), prompt -> true,
                prompt -> {
                    asked.incrementAndGet();
                    return BranchSummaries.Choice.GENERATE;
                });
        assertTrue(toDescendant.selectionChanged(), toDescendant.output());
        assertEquals(0, asked.get(), "目标在后代分支时不应询问摘要");
        assertEquals(modelCallsBefore, h.llm.requests.size(), "未询问就不应调用模型");

        // 旧 4 参 API（无摘要回调）：即使离开分支有内容，也直接切换、不询问、不调用模型。
        assertTrue(h.agent.switchConversation(b).success());
        int before = h.llm.requests.size();
        TreeCommandHandler.Result oldApi = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(c.nodeId()), h.restore(), prompt -> true);
        assertTrue(oldApi.selectionChanged(), oldApi.output());
        assertEquals(before, h.llm.requests.size());
        assertEquals(c, h.index().selectedRef());

        // 另一会话的旧根节点与当前节点没有公共祖先：解释原因并跳过，不询问。
        ConversationLedger other = ConversationLedger.open(tempDir.resolve("history"), "s-other-legacy");
        SessionResume.recordSessionStart(other, project.toString());
        other.appendMessage("react", "agent", "chat", LlmClient.Message.user("外面的旧会话问题"));
        other.appendMessage("react", "agent", "chat", LlmClient.Message.assistant("旧会话回答"));
        // 通过 /resume 把另一个会话导入当前会话树，再切换过去。
        TreeSession.ResumePlan resumePlan = h.agent.prepareTreeResume("s-other-legacy");
        TreeSession.SwitchCheckpoint resumed = h.agent.applyTreeResume(resumePlan);
        assertTrue(resumed.success(), resumed.reason() + " / plan=" + resumePlan.message());
        SessionTreeIndex withLegacy = h.index();
        SessionTreeIndex.NodeRef legacyRoot = withLegacy.selectedRef();
        assertNotNull(legacyRoot);
        assertFalse(legacyRoot.equals(c));
        BranchSummaries.Material cross = BranchSummaries.collect(withLegacy, c);
        assertFalse(cross.applicable());
        assertTrue(cross.explainSkip(), cross.skipReason());
        assertFalse(cross.skipReason().isBlank());
        TreeCommandHandler.Result crossSwitch = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(c.nodeId()), h.restore(), prompt -> true,
                prompt -> {
                    throw new AssertionError("无公共祖先时不应询问摘要");
                });
        assertTrue(crossSwitch.output().contains("未生成分支摘要"), crossSwitch.output());
        assertEquals(c, h.index().selectedRef());
    }

    @Test
    void choiceParsingDefaultCancelAndInvalidInputReask() throws Exception {
        assertEquals(BranchSummaries.Choice.GENERATE, BranchSummaries.parseChoiceInput("1", "请选择 [2] "));
        assertEquals(BranchSummaries.Choice.DIRECT, BranchSummaries.parseChoiceInput("2", "请选择 [2] "));
        assertEquals(BranchSummaries.Choice.CANCELLED, BranchSummaries.parseChoiceInput(" 3 ", "请选择 [2] "));
        assertEquals(BranchSummaries.Choice.DIRECT, BranchSummaries.parseChoiceInput("", "请选择 [2] "));
        assertEquals(BranchSummaries.Choice.CANCELLED, BranchSummaries.parseChoiceInput(null, "请选择 [3] "));
        assertTrue(BranchSummaries.parseChoiceInput("4", "请选择 [2] ") == null);
        assertTrue(BranchSummaries.parseChoiceInput("yes", "请选择 [2] ") == null);

        Queue<String> input = new ArrayDeque<>(List.of("abc", "1"));
        List<String> prompts = new ArrayList<>();
        BranchSummaries.Choice parsed = BranchSummaries.chooseFromInput(line -> {
            prompts.add(line);
            return input.poll();
        }, "请选择 [2] ");
        assertEquals(BranchSummaries.Choice.GENERATE, parsed);
        assertEquals(2, prompts.size());
        assertTrue(prompts.get(1).contains("输入无效"), prompts.get(1));
        assertTrue(prompts.get(1).contains("请选择 [2]"), prompts.get(1));

        assertEquals(BranchSummaries.Choice.CANCELLED,
                BranchSummaries.chooseFromInput(line -> null, "请选择 [2] "));
        assertEquals(BranchSummaries.Choice.CANCELLED,
                BranchSummaries.chooseFromInput(line -> {
                    throw new IllegalStateException("closed");
                }, "请选择 [2] "));

        Path project = Files.createDirectories(tempDir.resolve("p3"));
        Harness h = harness(project, "s-choice", false);
        h.turn("A", List.of(answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B", List.of(answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertTrue(h.agent.switchConversation(a).success());
        h.turn("C", List.of(answer("C done")));
        SessionTreeIndex.NodeRef c = h.lastNode;

        // 模拟终端空回车：默认直接切换，不调用摘要模型。
        Queue<String> reader = new ArrayDeque<>(List.of(""));
        List<String> seenPrompts = new ArrayList<>();
        int callsBeforeChoice = h.llm.requests.size();
        TreeCommandHandler.Result direct = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                prompt -> BranchSummaries.chooseFromInput(line -> {
                    seenPrompts.add(line);
                    return reader.poll();
                }, prompt));
        assertTrue(direct.selectionChanged(), direct.output());
        assertEquals(callsBeforeChoice, h.llm.requests.size());
        assertEquals(b, h.index().selectedRef());
        assertTrue(seenPrompts.get(0).contains("1  生成摘要并切换"), seenPrompts.get(0));
        assertTrue(seenPrompts.get(0).contains("请选择 [2]"), seenPrompts.get(0));

        // 选 3 取消：不改选中节点、不写检查点。
        assertTrue(h.agent.switchConversation(c).success());
        long seqBefore = maxSequence(h.ledger);
        TreeCommandHandler.Result cancelled = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.CANCELLED));
        assertTrue(cancelled.output().contains("已取消"), cancelled.output());
        assertFalse(cancelled.selectionChanged());
        assertEquals(c, h.index().selectedRef());
        assertEquals(seqBefore, maxSequence(h.ledger));
        assertEquals(callsBeforeChoice, h.llm.requests.size());

        // 回调抛异常按取消处理。
        TreeCommandHandler.Result thrown = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                prompt -> {
                    throw new IllegalStateException("terminal closed");
                });
        assertTrue(thrown.output().contains("已取消"), thrown.output());
        assertEquals(c, h.index().selectedRef());
        assertEquals(callsBeforeChoice, h.llm.requests.size());
    }

    @Test
    void summaryFailureOffersRetryDirectOrCancelAndNeverLeavesPartialNode() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("p4"));
        Harness h = harness(project, "s-fail", false);
        h.turn("A", List.of(answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B", List.of(answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertTrue(h.agent.switchConversation(a).success());
        h.turn("C", List.of(answer("C done")));
        SessionTreeIndex.NodeRef c = h.lastNode;
        int nodesBefore = h.index().nodes().size();
        int failureCallsBefore = h.llm.requests.size();

        // 第一次失败 -> 重选文案默认取消（空输入也应是取消，而不是直接切换）。
        h.llm.enqueue(List.of(new IOException("timeout")));
        List<String> prompts = new ArrayList<>();
        TreeCommandHandler.Result failedCancel = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                choices(prompts, BranchSummaries.Choice.GENERATE, BranchSummaries.Choice.CANCELLED));
        assertTrue(failedCancel.output().contains("已取消"), failedCancel.output());
        assertEquals(2, prompts.size());
        assertTrue(prompts.get(1).contains("生成分支摘要失败"), prompts.get(1));
        assertTrue(prompts.get(1).contains("请选择 [3]"), prompts.get(1));
        assertEquals(c, h.index().selectedRef());
        assertEquals(nodesBefore, h.index().nodes().size());
        assertEquals(failureCallsBefore + 1, h.llm.requests.size());

        // 失败后选 2：直接切换，不挂摘要节点。
        h.llm.enqueue(List.of(answer("")));
        TreeCommandHandler.Result failedDirect = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.GENERATE, BranchSummaries.Choice.DIRECT));
        assertTrue(failedDirect.selectionChanged(), failedDirect.output());
        assertEquals(b, h.index().selectedRef());
        assertEquals(nodesBefore, h.index().nodes().size());
        assertEquals(0, markerCount(h.agent.getConversationHistory()));
        assertTrue(h.index().nodes().values().stream()
                .noneMatch(node -> "branch_summary".equals(node.kind())));

        // 连续两次失败（选 1 重试一次后再失败）：自动取消，不提交摘要。
        assertTrue(h.agent.switchConversation(c).success());
        h.llm.enqueue(List.of(toolResponse(tool("t-sum", "x.txt", "x")), new IOException("still down")));
        List<String> retryPrompts = new ArrayList<>();
        TreeCommandHandler.Result twiceFailed = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                choices(retryPrompts, BranchSummaries.Choice.GENERATE, BranchSummaries.Choice.GENERATE));
        assertTrue(twiceFailed.output().contains("已取消"), twiceFailed.output());
        assertEquals(2, retryPrompts.size());
        assertEquals(c, h.index().selectedRef());
        assertEquals(nodesBefore, h.index().nodes().size());
        assertTrue(h.index().nodes().values().stream()
                .noneMatch(node -> "branch_summary".equals(node.kind())));

        // 摘要节点 ID 已存在时检查点拒绝写入，不覆盖已有节点、不追加事件。
        int eventsBefore = h.ledger.readAll().size();
        SessionTreeIndex.NodeRef selected = h.index().selectedRef();
        SessionProjection.Projection currentView = h.index().project(selected);
        TreeSession.SwitchCheckpoint duplicate = h.agent.getTreeSession().appendSwitchCheckpoint(
                selected, currentView, false, "dup-op",
                new TreeSession.BranchSummary(selected.nodeId(), c, "覆盖测试", false));
        assertFalse(duplicate.success());
        assertTrue(duplicate.reason().contains("已存在"), duplicate.reason());
        assertEquals(eventsBefore, h.ledger.readAll().size());
    }

    @Test
    void conversationSourceAndFileBaselineAreIndependentInWorkspaceSwitch() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("p8"));
        Files.writeString(project.resolve("a.txt"), "base\n");
        Harness h = harness(project, "s-mixed", true);
        h.turn("A 写入 a", List.of(toolResponse(tool("w-a", "a.txt", "A\n")), answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B 写入 b", List.of(toolResponse(tool("w-b", "b.txt", "B\n")), answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = h.restore();
        // 先联动回到 A，让磁盘状态与 A 的快照一致，再在 A 下创建 D（保证 D 与 A 的轮次连续）。
        TreeCommandHandler.Result resetA = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(a.nodeId()) + " --workspace", restore,
                prompt -> true);
        assertTrue(resetA.selectionChanged(), resetA.output());
        h.turn("D 写入 d", List.of(toolResponse(tool("w-d", "d.txt", "D\n")), answer("D done")));
        SessionTreeIndex.NodeRef d = h.lastNode;
        assertEquals(a, h.index().node(d).orElseThrow().parentRef());
        assertEquals("a.txt=A d.txt=D", fileState(project));
        // 仅对话切到 B：选中 B，但文件基准仍是 D（B 的快照里有 b.txt，磁盘仍是 D 的 a+d）。
        assertTrue(h.agent.switchConversation(b).success());
        assertEquals(b, h.index().selectedRef());
        assertEquals(d, h.index().state().baselineNodeRef());
        int callsBefore = h.llm.requests.size();

        // 联动切到 A：摘要材料只来自选中分支 B；文件差异按基准 D -> 目标 A 计算。
        h.llm.enqueue(List.of(answer(SUMMARY)));
        TreeCommandHandler.Result result = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(a.nodeId()) + " --workspace", restore,
                prompt -> true, choices(new ArrayList<>(), BranchSummaries.Choice.GENERATE));
        assertTrue(result.selectionChanged(), result.output());
        assertEquals(callsBefore + 1, h.llm.requests.size());
        List<LlmClient.Message> summaryRequest = h.llm.requests.get(h.llm.requests.size() - 1);
        String prompt = summaryRequest.get(summaryRequest.size() - 1).content();
        assertTrue(prompt.contains("B 写入 b"), prompt);
        assertFalse(prompt.contains("D 写入 d"), "摘要材料不取文件基准 D 的对话");
        assertFalse(prompt.contains("A 写入 a"), "摘要材料不取公共祖先 A");
        // 文件恢复到目标 A：b.txt 和 d.txt 被移除，a.txt 保持 A。
        assertEquals("a.txt=A", fileState(project));
        SessionTreeIndex finalIndex = h.index();
        assertEquals(a, finalIndex.state().baselineNodeRef());
        assertTrue(finalIndex.nodes().values().stream()
                .anyMatch(node -> "branch_summary".equals(node.kind())
                        && finalIndex.selectedRef().equals(node.ref())));
    }

    private static String fileState(Path project) throws IOException {
        List<String> parts = new ArrayList<>();
        for (String name : List.of("a.txt", "b.txt", "d.txt")) {
            Path file = project.resolve(name);
            if (Files.exists(file)) {
                parts.add(name + "=" + Files.readString(file).trim());
            }
        }
        return String.join(" ", parts);
    }

    @Test
    void summaryCapacityRejectionOffersFallbackWithoutDeletingTargetContent() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("p5"));
        Harness h = harness(project, "s-capacity", false);
        h.llm.contextWindow = 8_000;
        String huge = "长".repeat(60_000);
        h.turn(huge, List.of(answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B 小分支", List.of(answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        int nodesBefore = h.index().nodes().size();

        // 选 1 生成摘要后超出上下文窗口：不允许删除目标原文，只能取消或改直接切换。
        h.llm.enqueue(List.of(answer(SUMMARY)));
        List<String> prompts = new ArrayList<>();
        TreeCommandHandler.Result rejected = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(a.nodeId()), h.restore(), prompt -> true,
                choices(prompts, BranchSummaries.Choice.GENERATE, BranchSummaries.Choice.CANCELLED));
        assertTrue(rejected.output().contains("已取消"), rejected.output());
        assertTrue(rejected.output().contains("上下文"), rejected.output());
        assertEquals(b, h.index().selectedRef());
        assertEquals(nodesBefore, h.index().nodes().size());
        assertTrue(prompts.get(1).contains("超过模型上下文窗口"), prompts.get(1));

        // 再试一次，在失败提示里选 2 直接切换：目标原文完整保留，只是没有摘要。
        h.llm.enqueue(List.of(answer(SUMMARY)));
        TreeCommandHandler.Result fallback = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(a.nodeId()), h.restore(), prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.GENERATE, BranchSummaries.Choice.DIRECT));
        assertTrue(fallback.selectionChanged(), fallback.output());
        assertEquals(a, h.index().selectedRef());
        assertEquals(nodesBefore, h.index().nodes().size());
        assertTrue(h.agent.getConversationHistory().stream()
                .anyMatch(message -> message.content() != null && message.content().contains(huge)));
        assertEquals(0, markerCount(h.agent.getConversationHistory()));
    }

    @Test
    void restartRebuildsSummaryNodeAndProjectionConsistently() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("p6"));
        Harness h = harness(project, "s-restart", false);
        h.turn("A", List.of(answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B", List.of(answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertTrue(h.agent.switchConversation(a).success());
        h.turn("C", List.of(answer("C done")));
        h.llm.enqueue(List.of(answer(SUMMARY)));
        TreeCommandHandler.Result switched = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), h.restore(), prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.GENERATE));
        assertTrue(switched.selectionChanged(), switched.output());
        SessionTreeIndex.NodeRef summaryRef = h.index().selectedRef();
        assertNotNull(summaryRef);

        // 模拟重启：重新打开同一份会话日志和新的 Agent。
        ConversationLedger reopened = ConversationLedger.open(tempDir.resolve("history"), "s-restart");
        SessionTreeIndex rebuilt = SessionTreeIndex.load(reopened);
        assertTrue(rebuilt.available(), rebuilt.unavailableReason());
        assertEquals(summaryRef, rebuilt.selectedRef());
        SessionTreeIndex.Node rebuiltSummary = rebuilt.node(summaryRef).orElseThrow();
        assertEquals("branch_summary", rebuiltSummary.kind());
        assertEquals(b, rebuiltSummary.parentRef());
        assertTrue(rebuiltSummary.usable(), rebuiltSummary.unavailableReason());
        assertEquals(a, rebuilt.node(b).orElseThrow().parentRef());
        SessionProjection.Projection projected = rebuilt.project(summaryRef);
        assertTrue(projected.ok(), projected.error());
        assertEquals(1, markerCount(projected.messages()));
        assertTrue(projected.messages().stream()
                .anyMatch(message -> message.content() != null && message.content().contains(SUMMARY)));
        SessionProjection.Projection targetProjected = rebuilt.project(b);
        assertEquals(0, markerCount(targetProjected.messages()));

        // 新 Agent 选中摘要节点后继续提问：请求里只出现一次摘要。
        RecordingLlm llm2 = new RecordingLlm();
        ToolRegistry registry2 = new ToolRegistry();
        registry2.setProjectPath(project.toString());
        Agent agent2 = new Agent(llm2, registry2);
        agent2.setConversationLedger(reopened);
        agent2.setHitlEnabledSupplier(() -> false);
        services.add(registry2.getSnapshotService());
        assertTrue(agent2.switchConversation(summaryRef).success());
        assertEquals(1, markerCount(agent2.getConversationHistory()));
        llm2.enqueue(List.of(answer("G done")));
        String turnId = "react-" + UUID.randomUUID();
        String nodeId = UUID.randomUUID().toString();
        Agent.TreeTurnStart start = agent2.startTreeTurn(turnId, nodeId);
        assertTrue(start.started(), start.reason());
        ExecutionOutcome[] holder = new ExecutionOutcome[1];
        SnapshotService.TreeTurnCapture<ExecutionOutcome> capture =
                registry2.getSnapshotService().runTreeTurn(turnId, "test", () -> {
                    holder[0] = agent2.runWithOutcome("G 继续");
                    return holder[0];
                });
        assertEquals(ExecutionOutcome.Reason.COMPLETED, holder[0].reason());
        SessionTreeIndex.SnapshotRef snapshot = new SessionTreeIndex.SnapshotRef(
                turnId, "", capture.complete() ? capture.postCommitId() : "",
                capture.complete(), "", false);
        Agent.TreeTurnCompletion completion = agent2.completeTreeTurn(start.sessionStart(), holder[0], snapshot);
        assertTrue(completion.committed(), completion.reason());
        assertEquals(summaryRef, SessionTreeIndex.load(reopened).node(completion.node())
                .orElseThrow().parentRef());
        assertEquals(1, markerCount(llm2.requests.get(llm2.requests.size() - 1)));
    }

    @Test
    void workspaceSummaryFlowRequiresSeparateConfirmAndRechecksFingerprint() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("p7"));
        Files.writeString(project.resolve("a.txt"), "base\n");
        Harness h = harness(project, "s-workspace", true);
        h.turn("A 写入 a", List.of(toolResponse(tool("w-a", "a.txt", "A\n")), answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B 写入 a", List.of(toolResponse(tool("w-b", "a.txt", "B\n")), answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = h.restore();
        String shortA = SessionTreeIndex.shortId(a.nodeId());
        int wsCallsBefore = h.llm.requests.size();

        // 1) 选择摘要意向 3（取消）：不问文件确认、不调用模型、不改文件。
        List<String> prompts = new ArrayList<>();
        TreeCommandHandler.Result cancelIntent = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> {
                    throw new AssertionError("选择取消摘要后不应再问文件确认");
                }, choices(prompts, BranchSummaries.Choice.CANCELLED));
        assertTrue(cancelIntent.output().contains("已取消"), cancelIntent.output());
        assertTrue(prompts.get(0).contains("相互独立"), prompts.get(0));
        assertEquals(wsCallsBefore, h.llm.requests.size());
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));
        assertEquals(b, h.index().selectedRef());

        // 2) 选 1 生成摘要，但文件确认拒绝：不调用摘要模型、不改文件。
        prompts.clear();
        AtomicInteger confirmCalls = new AtomicInteger();
        TreeCommandHandler.Result rejectFile = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> {
                    confirmCalls.incrementAndGet();
                    return false;
                }, choices(prompts, BranchSummaries.Choice.GENERATE));
        assertTrue(rejectFile.output().contains("已取消"), rejectFile.output());
        assertEquals(1, confirmCalls.get());
        assertEquals(wsCallsBefore, h.llm.requests.size());
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));
        assertEquals(b, h.index().selectedRef());

        // 3) 选 1 且文件确认：生成一次摘要、恢复文件，并把同一份摘要合入最终检查点。
        h.llm.enqueue(List.of(answer(SUMMARY)));
        prompts.clear();
        TreeCommandHandler.Result success = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> true,
                choices(prompts, BranchSummaries.Choice.GENERATE));
        assertTrue(success.selectionChanged(), success.output());
        assertTrue(success.output().contains("摘要子节点"), success.output());
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
        assertEquals(wsCallsBefore + 1, h.llm.requests.size());
        SessionTreeIndex after = h.index();
        SessionTreeIndex.NodeRef summaryRef = after.selectedRef();
        assertNotNull(summaryRef);
        SessionTreeIndex.Node summaryNode = after.node(summaryRef).orElseThrow();
        assertEquals("branch_summary", summaryNode.kind());
        assertEquals(a, summaryNode.parentRef());
        assertEquals(a, after.state().baselineNodeRef(), "文件基准仍是原目标节点");
        assertTrue(after.state().baselineValid());
        ConversationLedger.Entry checkpoint = latestTreeSwitch(h.ledger);
        assertEquals("workspace", checkpoint.metadata().get("mode"));
        @SuppressWarnings("unchecked")
        Map<String, Object> baseline = (Map<String, Object>) checkpoint.metadata().get("workspaceBaseline");
        assertEquals(a, SessionTreeIndex.NodeRef.fromMap(baseline.get("nodeRef")));
        @SuppressWarnings("unchecked")
        Map<String, Object> branchMeta = (Map<String, Object>) checkpoint.metadata().get("branchSummary");
        assertEquals(summaryRef.nodeId(), branchMeta.get("nodeId"));
        assertEquals(a, SessionTreeIndex.NodeRef.fromMap(branchMeta.get("targetRef")));
        assertEquals(b, SessionTreeIndex.NodeRef.fromMap(branchMeta.get("sourceRef")));
        assertEquals(1, markerCount(h.agent.getConversationHistory()));

        // 4) 在摘要节点下继续一轮写文件：摘要节点及其后代能正常参与后续文件恢复。
        h.turn("G 写入 a", List.of(toolResponse(tool("w-g", "a.txt", "G\n")), answer("G done")));
        SessionTreeIndex.NodeRef g = h.lastNode;
        assertEquals("G\n", Files.readString(project.resolve("a.txt")));
        TreeCommandHandler.Result backToA = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.DIRECT));
        assertTrue(backToA.selectionChanged(), backToA.output());
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
        assertEquals(a, h.index().selectedRef());
        assertEquals(a, h.index().state().baselineNodeRef());
        TreeCommandHandler.Result toG = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(g.nodeId()) + " --workspace", restore,
                prompt -> true,
                prompt -> {
                    throw new AssertionError("从祖先 A 切到后代 G 不应询问摘要");
                });
        assertTrue(toG.selectionChanged(), toG.output());
        assertEquals("G\n", Files.readString(project.resolve("a.txt")));
        assertEquals(g, h.index().selectedRef());
        assertEquals(g, h.index().state().baselineNodeRef());

        // 5) 再联动切换到 B；生成摘要期间文件被外部改动，锁内复核应拒绝，且不留下摘要节点。
        int nodesBeforeG = h.index().nodes().size();
        int requestsBeforeG = h.llm.requests.size();
        String shortB = SessionTreeIndex.shortId(b.nodeId());
        h.llm.enqueue(List.of(answer(SUMMARY)));
        h.llm.onChat = () -> {
            try {
                Files.writeString(project.resolve("a.txt"), "EXTERNAL\n");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        };
        TreeCommandHandler.Result external = TreeCommandHandler.handleSwitch(
                h.agent, shortB + " --workspace", restore, prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.GENERATE));
        h.llm.onChat = null;
        assertFalse(external.selectionChanged(), external.output());
        assertTrue(external.output().contains("联动恢复未完成")
                || external.output().contains("失败"), external.output());
        assertEquals("EXTERNAL\n", Files.readString(project.resolve("a.txt")));
        assertEquals(g, h.index().selectedRef());
        assertEquals(nodesBeforeG, h.index().nodes().size(), "失败后不应留下摘要节点");
        assertTrue(h.index().nodes().values().stream()
                .noneMatch(node -> "branch_summary".equals(node.kind())
                        && b.equals(node.parentRef())));
        assertEquals(requestsBeforeG + 1, h.llm.requests.size(), "摘要只生成一次，不在锁内重试");
    }

    /** 可复现的 A/B/C 演示：直接切换、带摘要切换、工作区冲突拒绝（全部使用假模型和临时项目）。 */
    @Test
    void demoDirectSummaryAndConflictRejection() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("demo-branch-summary"));
        Files.writeString(project.resolve("a.txt"), "base\n");
        Harness h = harness(project, "demo-branch-summary-session", true);
        h.turn("A 设计登录接口", List.of(toolResponse(tool("w-a", "a.txt", "A\n")), answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B 尝试 Session 登录", List.of(toolResponse(tool("w-b", "a.txt", "B\n")), answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = h.restore();
        // 回到 A 并恢复文件，确保下一轮 C 的轮前快照与 A 的轮后快照连续。
        TreeCommandHandler.Result backToA = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(a.nodeId()) + " --workspace", restore,
                prompt -> true);
        assertTrue(backToA.selectionChanged(), backToA.output());
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
        h.turn("C 实现 JWT 登录", List.of(toolResponse(tool("w-c", "a.txt", "C\n")), answer("C done")));
        SessionTreeIndex.NodeRef c = h.lastNode;

        // 1) 直接切换：空回车取默认 2，不调用摘要模型，只改对话。
        int callsBeforeDirect = h.llm.requests.size();
        TreeCommandHandler.Result direct = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(b.nodeId()), restore, prompt -> true,
                prompt -> BranchSummaries.chooseFromInput(line -> "", prompt));
        assertTrue(direct.selectionChanged(), direct.output());
        assertEquals(callsBeforeDirect, h.llm.requests.size());
        System.out.println("DEMO step=direct-switch node=" + SessionTreeIndex.shortId(b.nodeId())
                + " summaryModelCalls=" + (h.llm.requests.size() - callsBeforeDirect)
                + " markerCount=" + markerCount(h.agent.getConversationHistory())
                + " a.txt=" + Files.readString(project.resolve("a.txt")).trim());

        // 2) 工作区冲突拒绝：手改文件后预览整批拒绝，不询问摘要、不调用模型。
        Files.writeString(project.resolve("a.txt"), "USER_HAND_EDIT\n");
        AtomicInteger summaryPromptAsked = new AtomicInteger();
        int callsBeforeConflict = h.llm.requests.size();
        TreeCommandHandler.Result rejected = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(a.nodeId()) + " --workspace", restore,
                prompt -> true, prompt -> {
                    summaryPromptAsked.incrementAndGet();
                    return BranchSummaries.Choice.GENERATE;
                });
        assertFalse(rejected.selectionChanged(), rejected.output());
        assertTrue(rejected.output().contains("手动修改"), rejected.output());
        assertEquals(0, summaryPromptAsked.get());
        assertEquals(callsBeforeConflict, h.llm.requests.size());
        System.out.println("DEMO step=workspace-conflict-reject rejected=true"
                + " summaryPromptAsked=" + summaryPromptAsked.get()
                + " summaryModelCalls=" + (h.llm.requests.size() - callsBeforeConflict)
                + " a.txt=" + Files.readString(project.resolve("a.txt")).trim()
                + " output=" + rejected.output().replace('\n', '|'));

        // 恢复磁盘到文件基准 C，再演示带摘要切换 B -> C。
        Files.writeString(project.resolve("a.txt"), "C\n");
        h.llm.enqueue(List.of(answer(SUMMARY)));
        int callsBeforeSummary = h.llm.requests.size();
        TreeCommandHandler.Result summary = TreeCommandHandler.handleSwitch(
                h.agent, SessionTreeIndex.shortId(c.nodeId()), restore, prompt -> true,
                choices(new ArrayList<>(), BranchSummaries.Choice.GENERATE));
        assertTrue(summary.selectionChanged(), summary.output());
        SessionTreeIndex after = h.index();
        SessionTreeIndex.NodeRef summaryRef = after.selectedRef();
        SessionTreeIndex.Node summaryNode = after.node(summaryRef).orElseThrow();
        assertEquals("branch_summary", summaryNode.kind());
        assertEquals(c, summaryNode.parentRef());
        assertEquals(0, markerCount(after.project(c).messages()));
        System.out.println("DEMO step=summary-switch node=" + SessionTreeIndex.shortId(summaryRef.nodeId())
                + " kind=" + summaryNode.kind()
                + " parent=" + SessionTreeIndex.shortId(c.nodeId())
                + " summaryModelCalls=" + (h.llm.requests.size() - callsBeforeSummary)
                + " markerCount=" + markerCount(h.agent.getConversationHistory())
                + " targetViewMarkers=" + markerCount(after.project(c).messages())
                + " a.txt=" + Files.readString(project.resolve("a.txt")).trim());
    }

    @Test
    void summarizerTruncatesLongMaterialAndRejectsBadResponses() throws Exception {
        RecordingLlm llm = new RecordingLlm();
        BranchSummarizer summarizer = new BranchSummarizer(llm);
        SessionTreeIndex.NodeRef source = new SessionTreeIndex.NodeRef("s", "src");
        SessionTreeIndex.NodeRef target = new SessionTreeIndex.NodeRef("s", "tgt");

        // 超长材料：按轮次保留近期内容并标记截断。
        List<LlmClient.Message> many = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            many.add(LlmClient.Message.user("问题" + i + " " + "甲".repeat(11_000)));
            many.add(LlmClient.Message.assistant("回答" + i));
        }
        BranchSummaries.Material longMaterial = new BranchSummaries.Material(
                many, 8, false, source, target, "", false);
        llm.enqueue(List.of(answer(SUMMARY)));
        BranchSummarizer.Result ok = summarizer.generate(longMaterial, null);
        assertTrue(ok.ok(), ok.error());
        assertTrue(ok.truncated(), "超长材料应标记截断");
        List<LlmClient.Message> summaryMessages = llm.requests.get(0);
        String prompt = summaryMessages.get(summaryMessages.size() - 1).content();
        assertTrue(prompt.contains("已截断"), prompt.substring(0, Math.min(300, prompt.length())));
        assertTrue(prompt.contains("回答7"), "应保留最新轮次");
        assertTrue(prompt.length() < 80_000, "输入应有上限，实际 " + prompt.length());

        // 截断的输出、工具调用、空结果都算失败。
        BranchSummaries.Material small = new BranchSummaries.Material(
                List.of(LlmClient.Message.user("问题"), LlmClient.Message.assistant("回答")),
                1, false, source, target, "", false);
        llm.enqueue(List.of(new LlmClient.ChatResponse("assistant", "半截", null, null, 10, 2,
                0, null, false, "length")));
        BranchSummarizer.Result truncatedOut = summarizer.generate(small, null);
        assertFalse(truncatedOut.ok());
        assertTrue(truncatedOut.error().contains("截断"), truncatedOut.error());

        llm.enqueue(List.of(toolResponse(tool("t1", "x.txt", "x"))));
        BranchSummarizer.Result withTool = summarizer.generate(small, null);
        assertFalse(withTool.ok());
        assertTrue(withTool.error().contains("工具"), withTool.error());

        llm.enqueue(List.of(answer("   ")));
        BranchSummarizer.Result empty = summarizer.generate(small, null);
        assertFalse(empty.ok());
        assertTrue(empty.error().contains("空"), empty.error());

        llm.enqueue(List.of(new IOException("boom")));
        BranchSummarizer.Result io = summarizer.generate(small, null);
        assertFalse(io.ok());
        assertFalse(io.cancelled());
        assertTrue(io.error().contains("boom"), io.error());

        // 没有任何材料时直接失败，不调用模型。
        int before = llm.requests.size();
        BranchSummarizer.Result none = summarizer.generate(new BranchSummaries.Material(
                List.of(), 0, false, source, target, "", false), null);
        assertFalse(none.ok());
        assertEquals(before, llm.requests.size());

        // 成功时调用用量回调（沿用现有 Token 统计入口）；主动中断按取消处理。
        AtomicInteger usageCalls = new AtomicInteger();
        int[] usage = new int[2];
        llm.enqueue(List.of(answer("正常摘要")));
        BranchSummarizer.Result counted = summarizer.generate(small, response -> {
            usageCalls.incrementAndGet();
            usage[0] += response.inputTokens();
            usage[1] += response.outputTokens();
        });
        assertTrue(counted.ok(), counted.error());
        assertEquals(1, usageCalls.get());
        assertEquals(10, usage[0]);
        assertEquals(2, usage[1]);

        int requestsBeforeInterrupt = llm.requests.size();
        llm.enqueue(List.of(answer("不应被使用")));
        Thread.currentThread().interrupt();
        BranchSummarizer.Result interrupted;
        try {
            interrupted = summarizer.generate(small, null);
        } finally {
            Thread.interrupted();
        }
        assertTrue(interrupted.cancelled());
        assertFalse(interrupted.ok());
        assertEquals(requestsBeforeInterrupt, llm.requests.size());
    }

    private static ConversationLedger.Entry latestTreeSwitch(ConversationLedger ledger) throws IOException {
        ConversationLedger.Entry latest = null;
        for (ConversationLedger.Entry entry : ledger.readAll()) {
            if (ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                    && "tree_switch".equals(entry.source())) {
                latest = entry;
            }
        }
        return latest;
    }

    private static long maxSequence(ConversationLedger ledger) throws IOException {
        long max = 0L;
        for (ConversationLedger.Entry entry : ledger.readAll()) {
            max = Math.max(max, entry.sequence());
        }
        return max;
    }

    private static int markerCountFromRaw(List<Object> storedMessages) {
        int count = 0;
        for (Object raw : storedMessages) {
            if (raw instanceof Map<?, ?> map) {
                Object content = map.get("content");
                if (content instanceof String text && text.contains(BranchSummaries.SUMMARY_MARKER)) {
                    count++;
                }
            }
        }
        return count;
    }

    private static final class RecordingLlm implements LlmClient {
        private final Queue<Object> responses = new ArrayDeque<>();
        final List<List<Message>> requests = new ArrayList<>();
        final List<List<Tool>> toolLists = new ArrayList<>();
        int contextWindow = 128_000;
        Runnable onChat;

        void enqueue(List<?> items) {
            for (Object item : items) {
                responses.add(item);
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
            toolLists.add(tools);
            Runnable hook = onChat;
            if (hook != null) {
                hook.run();
            }
            Object next = responses.poll();
            if (next == null) {
                throw new IOException("缺少预设响应");
            }
            if (next instanceof IOException io) {
                throw io;
            }
            if (next instanceof RuntimeException runtime) {
                throw runtime;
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
            return contextWindow;
        }
    }
}
