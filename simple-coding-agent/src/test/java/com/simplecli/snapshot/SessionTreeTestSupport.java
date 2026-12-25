package com.simplecli.snapshot;

import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionResume;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.llm.LlmClient;
import com.simplecli.tool.ToolRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 会话树与工作区恢复测试共用的临时目录、假模型和属性隔离夹具。 */
public final class SessionTreeTestSupport {
    private SessionTreeTestSupport() {
    }

    public static final class PropertySandbox implements AutoCloseable {
        private final List<String[]> saved = new ArrayList<>();

        public PropertySandbox(Path tempDir) {
            set("simplecli.snapshot.dir", tempDir.resolve("snapshots").toString());
            set("simplecli.snapshot.enabled", "true");
            set("simplecli.snapshot.max", "50");
            set("simplecli.snapshot.excludes", "");
            set("simplecli.memory.dir", tempDir.resolve("memory").toString());
            set("simplecli.sessionTree.dir", tempDir.resolve("private").toString());
            set("simplecli.restore.lock.timeout.ms", "1500");
            set("simplecli.restore.idle.timeout.ms", "800");
        }

        public void set(String key, String value) {
            String old = System.getProperty(key);
            saved.add(new String[]{key, old});
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        }

        @Override
        public void close() {
            for (int i = saved.size() - 1; i >= 0; i--) {
                String key = saved.get(i)[0];
                String old = saved.get(i)[1];
                if (old == null) {
                    System.clearProperty(key);
                } else {
                    System.setProperty(key, old);
                }
            }
            saved.clear();
        }
    }

    public static String writeArgs(String path, String content) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper =
                    new com.fasterxml.jackson.databind.ObjectMapper();
            java.util.Map<String, Object> args = new java.util.LinkedHashMap<>();
            args.put("path", path);
            args.put("content", content);
            return mapper.writeValueAsString(args);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static LlmClient.ToolCall tool(String id, String name, String args) {
        return new LlmClient.ToolCall(id, new LlmClient.ToolCall.Function(name, args));
    }

    public static LlmClient.ChatResponse toolResponse(LlmClient.ToolCall... calls) {
        return new LlmClient.ChatResponse("assistant", "", null, List.of(calls), 10, 2);
    }

    public static LlmClient.ChatResponse answer(String text) {
        return new LlmClient.ChatResponse("assistant", text, null, null, 10, 2);
    }

    public static final class FakeLlm implements LlmClient {
        private final Queue<Object> responses = new ArrayDeque<>();
        public final List<List<Message>> requests = new ArrayList<>();

        public void enqueue(List<ChatResponse> items) {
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

    public static final class Harness implements AutoCloseable {
        public final Path project;
        public final Path historyDir;
        public final String sessionId;
        public final ConversationLedger ledger;
        public final FakeLlm llm = new FakeLlm();
        public final Agent agent;
        public final SnapshotService snapshotService;
        public SessionTreeIndex.NodeRef lastNode;
        public String lastTurnId;

        public Harness(Path project, Path historyDir, String sessionId) throws Exception {
            this(project, historyDir, sessionId, null);
        }

        public Harness(Path project, Path historyDir, String sessionId, SnapshotService customSnapshot)
                throws Exception {
            this.project = project;
            this.historyDir = historyDir;
            this.sessionId = sessionId;
            Files.createDirectories(historyDir);
            Files.createDirectories(project);
            this.ledger = ConversationLedger.open(historyDir, sessionId);
            SessionResume.recordSessionStart(ledger, project.toString());
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(project.toString());
            if (customSnapshot != null) {
                registry.setSnapshotService(customSnapshot);
            }
            this.agent = new Agent(llm, registry);
            this.agent.setConversationLedger(ledger);
            this.agent.setHitlEnabledSupplier(() -> false);
            this.snapshotService = registry.getSnapshotService();
        }

        public SessionTreeIndex index() throws IOException {
            return SessionTreeIndex.load(ledger);
        }

        public SessionTreeIndex.NodeRef turn(String input, List<LlmClient.ChatResponse> responses)
                throws Exception {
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
                    capture.pre() != null && capture.pre().captured() ? capture.preCommitId() : "",
                    capture.complete() ? capture.postCommitId() : "",
                    capture.complete(), capture.complete() ? "" : capture.missingReason(), false);
            Agent.TreeTurnCompletion completion = agent.completeTreeTurn(
                    start.sessionStart(), holder[0], snapshot);
            assertTrue(completion.committed(), completion.reason());
            lastNode = completion.node();
            lastTurnId = turnId;
            return lastNode;
        }

        public SessionTreeIndex.NodeRef writeTurn(String input, String path, String content) throws Exception {
            return turn(input, List.of(
                    toolResponse(tool("w-" + UUID.randomUUID(), "write_file", writeArgs(path, content))),
                    answer(input + " finished")));
        }

        SessionTreeIndex.NodeRef writeTwoTurn(String input, String path1, String content1,
                                              String path2, String content2) throws Exception {
            return turn(input, List.of(
                    toolResponse(
                            tool("w-" + UUID.randomUUID(), "write_file", writeArgs(path1, content1)),
                            tool("c-" + UUID.randomUUID(), "write_file", writeArgs(path2, content2))),
                    answer(input + " finished")));
        }

        @Override
        public void close() {
            try {
                snapshotService.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public static String read(Path project, String relative) throws IOException {
        return Files.readString(project.resolve(relative), StandardCharsets.UTF_8);
    }

    public static byte[] readBytes(Path project, String relative) throws IOException {
        return Files.readAllBytes(project.resolve(relative));
    }

    public static String sha256(byte[] bytes) {
        return WorkspaceRestorePlanner.sha256(bytes);
    }
}
