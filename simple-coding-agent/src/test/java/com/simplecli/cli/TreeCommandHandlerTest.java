package com.simplecli.cli;

import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionProjection;
import com.simplecli.history.SessionResume;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.llm.LlmClient;
import com.simplecli.snapshot.SnapshotService;
import com.simplecli.snapshot.WorkspaceRestoreService;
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
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TreeCommandHandlerTest {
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
        set("simplecli.restore.lock.timeout.ms", "1000");
        set("simplecli.restore.idle.timeout.ms", "500");
    }

    @AfterEach
    void tearDown() {
        for (SnapshotService service : services) {
            service.close();
        }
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
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                    java.util.Map.of("path", path, "content", content));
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
        FakeLlm llm = new FakeLlm();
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
        final FakeLlm llm;
        final Agent agent;
        final SnapshotService snapshotService;
        SessionTreeIndex.NodeRef lastNode;

        Harness(Path project, ConversationLedger ledger, FakeLlm llm, Agent agent,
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
    }

    @Test
    void demoTempProjectTreeABidirectionalSwitchAndConflictRejection() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("demo-abc"));
        Files.writeString(project.resolve("a.txt"), "base\n");
        Harness h = harness(project, "demo-abc-session", true);

        h.turn("A 写入 a", List.of(
                toolResponse(tool("w-a", "a.txt", "A\n")), answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B 写入 a 和 b", List.of(
                toolResponse(tool("w-b-a", "a.txt", "B\n"), tool("w-b-b", "b.txt", "B-extra\n")),
                answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = new WorkspaceRestoreService(
                project, h.snapshotService, tempDir.resolve("private"), 1200, 600);
        String shortA = SessionTreeIndex.shortId(a.nodeId());
        String shortB = SessionTreeIndex.shortId(b.nodeId());

        AtomicReference<String> preview = new AtomicReference<>();
        TreeCommandHandler.Result toA = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> {
                    preview.set(prompt);
                    return true;
                });
        assertTrue(toA.selectionChanged(), toA.output());
        System.out.println("DEMO step=switch-B-to-A node=" + shortA
                + " a.txt=" + Files.readString(project.resolve("a.txt")).trim()
                + " b.txt.exists=" + Files.exists(project.resolve("b.txt"))
                + " previewContainsBody=" + preview.get().contains("A\n"));
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
        assertFalse(Files.exists(project.resolve("b.txt")));

        h.turn("C 写入 a 和 c", List.of(
                toolResponse(tool("w-c-a", "a.txt", "C\n"), tool("w-c-c", "c.txt", "C-only\n")),
                answer("C done")));
        SessionTreeIndex.NodeRef c = h.lastNode;
        String shortC = SessionTreeIndex.shortId(c.nodeId());
        assertEquals(a, h.index().node(c).orElseThrow().parentRef());
        System.out.println("DEMO_TREE_BEGIN");
        System.out.println(TreeCommandHandler.handleTree(h.agent, null).output());
        System.out.println("DEMO_TREE_END");

        TreeCommandHandler.Result toB = TreeCommandHandler.handleSwitch(
                h.agent, shortB + " --workspace", restore, prompt -> true);
        assertTrue(toB.selectionChanged(), toB.output());
        System.out.println("DEMO step=switch-C-to-B node=" + shortB
                + " a.txt=" + Files.readString(project.resolve("a.txt")).trim()
                + " b.txt=" + Files.readString(project.resolve("b.txt")).trim()
                + " c.txt.exists=" + Files.exists(project.resolve("c.txt")));
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));
        assertEquals("B-extra\n", Files.readString(project.resolve("b.txt")));
        assertFalse(Files.exists(project.resolve("c.txt")));

        TreeCommandHandler.Result toC = TreeCommandHandler.handleSwitch(
                h.agent, shortC + " --workspace", restore, prompt -> true);
        assertTrue(toC.selectionChanged(), toC.output());
        System.out.println("DEMO step=switch-B-to-C node=" + shortC
                + " a.txt=" + Files.readString(project.resolve("a.txt")).trim()
                + " c.txt=" + Files.readString(project.resolve("c.txt")).trim()
                + " b.txt.exists=" + Files.exists(project.resolve("b.txt")));
        assertEquals("C\n", Files.readString(project.resolve("a.txt")));
        assertEquals("C-only\n", Files.readString(project.resolve("c.txt")));
        assertFalse(Files.exists(project.resolve("b.txt")));

        // 故意手改目标文件，再请求切到 A：整批拒绝，不改任何文件、不询问确认。
        Files.writeString(project.resolve("a.txt"), "USER_HAND_EDIT\n");
        AtomicBoolean asked = new AtomicBoolean(false);
        TreeCommandHandler.Result rejected = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> {
                    asked.set(true);
                    return true;
                });
        assertFalse(asked.get(), "存在冲突时不应弹出确认");
        assertFalse(rejected.selectionChanged(), rejected.output());
        assertTrue(rejected.output().contains("手动修改"), rejected.output());
        assertEquals("USER_HAND_EDIT\n", Files.readString(project.resolve("a.txt")));
        assertEquals("C-only\n", Files.readString(project.resolve("c.txt")));
        assertFalse(Files.exists(project.resolve("b.txt")));
        assertEquals(c, h.index().selectedRef());
        System.out.println("DEMO step=hand-edit-conflict rejected=true output="
                + rejected.output().replace('\n', '|')
                + " a.txt=" + Files.readString(project.resolve("a.txt")).trim()
                + " c.txt=" + Files.readString(project.resolve("c.txt")).trim()
                + " selected=" + SessionTreeIndex.shortId(h.index().selectedRef().nodeId()));
    }

    @Test
    void treeViewShowsSanitizedTitlesBoundedOutputAndNodeDetail() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("render"));
        Harness h = harness(project, "s-render", false);
        String nastyTitle = "修复\u001b[31m红色\u001b[0m\n注入标题 " + "很长".repeat(40);
        h.turn(nastyTitle, List.of(answer("A answer")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("实现 B", List.of(answer("B answer")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertTrue(h.agent.switchConversation(a).success());
        h.turn("实现 C", List.of(answer("C answer")));
        SessionTreeIndex.NodeRef c = h.lastNode;

        TreeCommandHandler.Result tree = TreeCommandHandler.handleTree(h.agent, null);
        assertFalse(tree.selectionChanged());
        assertTrue(tree.output().contains("会话树"), tree.output());
        assertTrue(tree.output().contains("当前对话"), tree.output());
        assertTrue(tree.output().contains("仅对话"), tree.output());
        assertFalse(tree.output().contains("\u001b"), "标题必须清理终端控制字符");
        assertFalse(tree.output().contains("\n注入标题"), "标题必须清理换行");
        assertTrue(tree.output().contains("…"), "过长标题必须截断");
        assertTrue(tree.output().contains(SessionTreeIndex.shortId(a.nodeId())));
        assertTrue(tree.output().contains(SessionTreeIndex.shortId(b.nodeId())));
        assertTrue(tree.output().contains(SessionTreeIndex.shortId(c.nodeId())));

        TreeCommandHandler.Result detail =
                TreeCommandHandler.handleTree(h.agent, SessionTreeIndex.shortId(b.nodeId()));
        assertTrue(detail.output().contains("完整节点 ID: " + b.nodeId()), detail.output());
        assertTrue(detail.output().contains("父节点: " + SessionTreeIndex.shortId(a.nodeId())),
                detail.output());
        assertTrue(detail.output().contains("仅对话"), detail.output());

        assertTrue(TreeCommandHandler.handleTree(h.agent, "不存在的节点").output().contains("❌"));
        assertTrue(TreeCommandHandler.handleTree(h.agent, "--bad").output().contains("未知选项"));
        assertTrue(TreeCommandHandler.handleTree(h.agent, "a b").output().contains("用法"));
        assertTrue(TreeCommandHandler.handleTree(h.agent, "   ").output().contains("会话树"));

        // 大树有界显示，不因深树递归溢出。
        Harness large = harness(Files.createDirectories(tempDir.resolve("large-render")),
                "s-large-render", false);
        for (int i = 0; i < 95; i++) {
            large.turn("节点 " + i, List.of(answer("answer " + i)));
        }
        String rendered = TreeCommandHandler.renderTree(large.index());
        long nodeLines = rendered.lines().filter(line -> line.contains("└─ ") || line.contains("├─ ")).count();
        assertTrue(nodeLines <= 80, "显示节点行应有上限，实际 " + nodeLines);
        assertTrue(rendered.contains("未显示") || rendered.contains("显示有上限"), rendered);
    }

    @Test
    void switchValidatesArgumentsAndWorkspaceRequiresLocalConfirmation() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("switch"));
        Files.writeString(project.resolve("a.txt"), "base\n");
        Harness h = harness(project, "s-switch", true);
        h.turn("A", List.of(toolResponse(tool("w-a", "a.txt", "SECRET_A_BODY\n")), answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("B", List.of(toolResponse(tool("w-b", "a.txt", "B\n")), answer("B done")));
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = new WorkspaceRestoreService(
                project, h.snapshotService, tempDir.resolve("private"), 1000, 500);
        String shortA = SessionTreeIndex.shortId(a.nodeId());
        String shortB = SessionTreeIndex.shortId(b.nodeId());

        assertTrue(TreeCommandHandler.handleSwitch(h.agent, "", restore, p -> true)
                .output().contains("用法"));
        assertTrue(TreeCommandHandler.handleSwitch(h.agent, "--workspace", restore, p -> true)
                .output().contains("缺少目标节点"));
        assertTrue(TreeCommandHandler.handleSwitch(h.agent, shortA + " --workspace extra",
                restore, p -> true).output().contains("参数过多"));
        assertTrue(TreeCommandHandler.handleSwitch(h.agent, shortA + " --bad",
                restore, p -> true).output().contains("未知选项"));
        assertTrue(TreeCommandHandler.handleSwitch(h.agent, shortA + " " + shortB,
                restore, p -> true).output().contains("只能指定一个"));
        assertTrue(TreeCommandHandler.handleSwitch(h.agent, shortA + " --workspace --workspace",
                restore, p -> true).output().contains("参数过多"));
        assertTrue(TreeCommandHandler.handleSwitch(h.agent, "--workspace --workspace",
                restore, p -> true).output().contains("重复选项"));

        // 无终端：必须拒绝联动，不改文件、不改对话、不改基准。
        Files.writeString(project.resolve("a.txt"), "B\n");
        TreeCommandHandler.Result noTerminal = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, null);
        assertFalse(noTerminal.selectionChanged());
        assertTrue(noTerminal.output().contains("本地交互终端"), noTerminal.output());
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));
        assertEquals(b, h.index().selectedRef());
        assertEquals(b, h.index().state().baselineNodeRef());

        // 默认取消（false）和确认回调抛异常都不能执行，且提示词不含正文。
        AtomicReference<String> promptSeen = new AtomicReference<>();
        TreeCommandHandler.Result cancelled = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> {
                    promptSeen.set(prompt);
                    return false;
                });
        assertTrue(cancelled.output().contains("已取消"), cancelled.output());
        assertTrue(promptSeen.get().contains("a.txt"), promptSeen.get());
        assertFalse(promptSeen.get().contains("SECRET_A_BODY"), "预览不能输出文件正文");
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));
        assertEquals(b, h.index().selectedRef());
        TreeCommandHandler.Result thrown = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> {
                    throw new IllegalStateException("terminal closed");
                });
        assertTrue(thrown.output().contains("已取消"), thrown.output());
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));
        assertEquals(b, h.index().selectedRef());

        // 仅对话切换：不写文件，只改选中指针，文件基准不变。
        TreeCommandHandler.Result conversation = TreeCommandHandler.handleSwitch(
                h.agent, shortA, restore, prompt -> true);
        assertTrue(conversation.selectionChanged(), conversation.output());
        assertTrue(conversation.output().contains("工作区未修改"), conversation.output());
        assertTrue(conversation.output().contains("最近核对的文件基准"), conversation.output());
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));
        assertEquals(a, h.index().selectedRef());
        assertEquals(b, h.index().state().baselineNodeRef());

        // 已选中 A 时再 /switch A --workspace：允许单独对齐文件。
        AtomicBoolean confirmed = new AtomicBoolean(false);
        TreeCommandHandler.Result workspace = TreeCommandHandler.handleSwitch(
                h.agent, shortA + " --workspace", restore, prompt -> {
                    confirmed.set(true);
                    return true;
                });
        assertTrue(confirmed.get());
        assertTrue(workspace.selectionChanged(), workspace.output());
        assertTrue(workspace.output().contains("已联动恢复"), workspace.output());
        assertEquals("SECRET_A_BODY\n", Files.readString(project.resolve("a.txt")));
        assertEquals(a, h.index().selectedRef());
        assertEquals(a, h.index().state().baselineNodeRef());
        assertTrue(h.index().state().baselineValid());

        // 确认后的视图切换不继承旧的“全部批准”状态由 InteractiveCliSession 清空；
        // 这里验证再次仅对话切回 B 后不会自动改文件。
        TreeCommandHandler.Result back = TreeCommandHandler.handleSwitch(
                h.agent, shortB, restore, prompt -> {
                    throw new AssertionError("仅对话切换不应询问确认");
                });
        assertTrue(back.selectionChanged());
        assertEquals("SECRET_A_BODY\n", Files.readString(project.resolve("a.txt")));
        assertEquals(b, h.index().selectedRef());
    }

    private static final class FakeLlm implements LlmClient {
        private final Queue<Object> responses = new ArrayDeque<>();

        void enqueue(List<ChatResponse> items) {
            responses.addAll(items);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            Object next = responses.poll();
            if (next == null) {
                throw new IOException("缺少预设响应");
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
            return 128_000;
        }
    }
}
