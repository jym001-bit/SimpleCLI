package com.simplecli.snapshot;

import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionResume;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.history.SessionProjection;
import com.simplecli.llm.LlmClient;
import com.simplecli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionTreeWorkspaceIntegrationTest {
    @TempDir
    Path tempDir;

    private String oldSnapshotDir;
    private String oldSnapshotEnabled;
    private String oldMemoryDir;
    private String oldTreeDir;
    private String oldLockTimeout;

    @BeforeEach
    void isolateProperties() {
        oldSnapshotDir = System.getProperty("simplecli.snapshot.dir");
        oldSnapshotEnabled = System.getProperty("simplecli.snapshot.enabled");
        oldMemoryDir = System.getProperty("simplecli.memory.dir");
        oldTreeDir = System.getProperty("simplecli.sessionTree.dir");
        oldLockTimeout = System.getProperty("simplecli.restore.lock.timeout.ms");
        System.setProperty("simplecli.snapshot.dir", tempDir.resolve("snapshots").toString());
        System.setProperty("simplecli.snapshot.enabled", "true");
        System.setProperty("simplecli.memory.dir", tempDir.resolve("memory").toString());
        System.setProperty("simplecli.sessionTree.dir", tempDir.resolve("private").toString());
        System.setProperty("simplecli.restore.lock.timeout.ms", "1500");
    }

    @AfterEach
    void restoreProperties() {
        restore("simplecli.snapshot.dir", oldSnapshotDir);
        restore("simplecli.snapshot.enabled", oldSnapshotEnabled);
        restore("simplecli.memory.dir", oldMemoryDir);
        restore("simplecli.sessionTree.dir", oldTreeDir);
        restore("simplecli.restore.lock.timeout.ms", oldLockTimeout);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    void bidirectionalWorkspaceSwitchModifiesCreatesAndDeletesTrustedFiles() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(project.resolve("a.txt"), "base\n", StandardCharsets.UTF_8);
        Harness h = harness(project, "s-basic");

        LlmClient.ToolCall writeA = tool("w-a", "write_file",
                "{\"path\":\"a.txt\",\"content\":\"A content\\n\"}");
        h.turn("turn A", List.of(
                new LlmClient.ChatResponse("assistant", "", null, List.of(writeA), 10, 2),
                new LlmClient.ChatResponse("assistant", "A finished", null, null, 10, 2)));
        SessionTreeIndex.NodeRef a = h.lastNode;
        assertEquals("A content\n", Files.readString(project.resolve("a.txt")));
        assertTrue(h.index().state().baselineValid());

        LlmClient.ToolCall writeB = tool("w-b", "write_file",
                "{\"path\":\"a.txt\",\"content\":\"B content\\n\"}");
        LlmClient.ToolCall createB = tool("c-b", "write_file",
                "{\"path\":\"b.txt\",\"content\":\"B extra\\n\"}");
        h.turn("turn B", List.of(
                new LlmClient.ChatResponse("assistant", "", null, List.of(writeB, createB), 10, 2),
                new LlmClient.ChatResponse("assistant", "B finished", null, null, 10, 2)));
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertEquals("B content\n", Files.readString(project.resolve("a.txt")));
        assertEquals("B extra\n", Files.readString(project.resolve("b.txt")));

        // 仅对话切换不能改磁盘和修改时间，也不能改变文件基准。
        FileTime aMtime = Files.getLastModifiedTime(project.resolve("a.txt"));
        FileTime bMtime = Files.getLastModifiedTime(project.resolve("b.txt"));
        assertTrue(h.agent.switchConversation(a).success());
        assertEquals("B content\n", Files.readString(project.resolve("a.txt")));
        assertEquals("B extra\n", Files.readString(project.resolve("b.txt")));
        assertEquals(aMtime, Files.getLastModifiedTime(project.resolve("a.txt")));
        assertEquals(bMtime, Files.getLastModifiedTime(project.resolve("b.txt")));
        SessionTreeIndex.TreeState afterConversationSwitch = h.index().state();
        assertTrue(afterConversationSwitch.baselineValid());
        assertEquals(b, afterConversationSwitch.baselineNodeRef());

        WorkspaceRestoreService service = new WorkspaceRestoreService(
                project, h.snapshotService, tempDir.resolve("private"), 1500, 800);
        WorkspaceRestorePlanner.Plan planA = service.preview(h.index(), a);
        assertTrue(planA.executable(), planA.previewText());
        assertEquals("B content\n", Files.readString(project.resolve("a.txt")));
        assertEquals("B extra\n", Files.readString(project.resolve("b.txt")));
        assertTrue(planA.changes().stream().anyMatch(c -> c.path().equals("a.txt")
                && c.action() == WorkspaceRestorePlanner.Action.MODIFY));
        assertTrue(planA.changes().stream().anyMatch(c -> c.path().equals("b.txt")
                && c.action() == WorkspaceRestorePlanner.Action.DELETE));
        assertTrue(planA.previewText().contains("b.txt"));
        assertTrue(planA.previewText().contains("B content") == false, "预览不能输出文件正文");

        WorkspaceRestoreService.ApplyResult appliedA = service.apply(h.agent, planA);
        assertTrue(appliedA.success(), appliedA.message());
        assertEquals("A content\n", Files.readString(project.resolve("a.txt")));
        assertFalse(Files.exists(project.resolve("b.txt")));
        SessionTreeIndex afterA = h.index();
        assertEquals(a, afterA.selectedRef());
        assertEquals(a, afterA.state().baselineNodeRef());
        assertTrue(afterA.state().baselineValid());

        // 反过来从 A 恢复到 B：恢复 a、重新创建 b。
        WorkspaceRestorePlanner.Plan planB = service.preview(h.index(), b);
        assertTrue(planB.executable(), planB.previewText());
        WorkspaceRestoreService.ApplyResult appliedB = service.apply(h.agent, planB);
        assertTrue(appliedB.success(), appliedB.message());
        assertEquals("B content\n", Files.readString(project.resolve("a.txt")));
        assertEquals("B extra\n", Files.readString(project.resolve("b.txt")));
        SessionTreeIndex afterB = h.index();
        assertEquals(b, afterB.selectedRef());
        assertEquals(b, afterB.state().baselineNodeRef());
        assertFalse(Files.exists(project.resolve(".simplecli/session-tree/pending"))
                && Files.list(project.resolve(".simplecli/session-tree/pending")).findAny().isPresent());
    }

    private LlmClient.ToolCall tool(String id, String name, String args) {
        return new LlmClient.ToolCall(id, new LlmClient.ToolCall.Function(name, args));
    }

    private Harness harness(Path project, String sessionId) throws Exception {
        Path history = tempDir.resolve("history");
        ConversationLedger ledger = ConversationLedger.open(history, sessionId);
        SessionResume.recordSessionStart(ledger, project.toString());
        FakeLlm llm = new FakeLlm();
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        Agent agent = new Agent(llm, registry);
        agent.setConversationLedger(ledger);
        agent.setHitlEnabledSupplier(() -> false);
        return new Harness(ledger, llm, agent, registry.getSnapshotService());
    }

    private final class Harness {
        final ConversationLedger ledger;
        final FakeLlm llm;
        final Agent agent;
        final SnapshotService snapshotService;
        SessionTreeIndex.NodeRef lastNode;

        Harness(ConversationLedger ledger, FakeLlm llm, Agent agent, SnapshotService snapshotService) {
            this.ledger = ledger;
            this.llm = llm;
            this.agent = agent;
            this.snapshotService = snapshotService;
        }

        SessionTreeIndex index() throws IOException {
            return SessionTreeIndex.load(ledger);
        }

        void turn(String input, List<LlmClient.ChatResponse> responses) throws Exception {
            llm.enqueue(responses);
            String turnId = "react-" + UUID.randomUUID();
            String nodeId = UUID.randomUUID().toString();
            Agent.TreeTurnStart start = agent.startTreeTurn(turnId, nodeId);
            assertTrue(start.started(), start.reason());
            ExecutionOutcome[] holder = new ExecutionOutcome[1];
            SnapshotService.TreeTurnCapture<ExecutionOutcome> capture = snapshotService.runTreeTurn(
                    turnId, "test\ninput=" + input, () -> {
                        holder[0] = agent.runWithOutcome(input);
                        return holder[0];
                    });
            assertEquals(ExecutionOutcome.Reason.COMPLETED,
                    holder[0] == null ? null : holder[0].reason(),
                    holder[0] == null ? "no outcome" : holder[0].displayContent());
            SessionTreeIndex.SnapshotRef snapshot = new SessionTreeIndex.SnapshotRef(
                    turnId,
                    capture.complete() ? capture.preCommitId() : "",
                    capture.complete() ? capture.postCommitId() : "",
                    capture.complete(), capture.complete() ? "" : capture.missingReason(), false);
            Agent.TreeTurnCompletion completion = agent.completeTreeTurn(
                    start.sessionStart(), holder[0], snapshot);
            assertTrue(completion.committed(), completion.reason());
            lastNode = completion.node();
        }
    }

    private static final class FakeLlm implements LlmClient {
        private final Queue<Object> responses = new ArrayDeque<>();
        private final List<List<Message>> requests = new ArrayList<>();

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
            requests.add(List.copyOf(messages));
            Object next = responses.poll();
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
            return 128_000;
        }
    }
}
