package com.simplecli.history;

import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.context.CompactionSettings;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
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
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionTreeProjectionTest {
    @TempDir
    Path tempDir;

    private String oldMemoryDir;

    @BeforeEach
    void isolateMemory() {
        oldMemoryDir = System.getProperty("simplecli.memory.dir");
        System.setProperty("simplecli.memory.dir", tempDir.resolve("user-memory").toString());
    }

    @AfterEach
    void restoreMemory() {
        if (oldMemoryDir == null) {
            System.clearProperty("simplecli.memory.dir");
        } else {
            System.setProperty("simplecli.memory.dir", oldMemoryDir);
        }
    }

    @Test
    void branchIsolationAndConversationSwitchViews() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "tree-session");
        h.turn("确定缓存接口", "A answer");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.turn("实现 Redis", "B answer");
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertEquals(a, h.index().node(b).orElseThrow().parentRef());

        assertTrue(h.agent.switchConversation(a).success());
        assertTrue(historyMessages(h.agent).stream().anyMatch(m -> "A answer".equals(m.content())));
        assertFalse(historyMessages(h.agent).stream().anyMatch(m -> "B answer".equals(m.content())));

        h.turn("实现 Caffeine", "C answer");
        SessionTreeIndex.NodeRef c = h.lastNode;
        assertEquals(a, h.index().node(c).orElseThrow().parentRef());
        assertEquals(3, h.index().nodes().size());

        List<LlmClient.Message> cRequest = h.llm.lastRequest();
        assertTrue(cRequest.stream().anyMatch(m -> "A answer".equals(m.content())));
        assertTrue(cRequest.stream().anyMatch(m -> "实现 Caffeine".equals(m.content())));
        assertFalse(cRequest.stream().anyMatch(m -> "B answer".equals(m.content())));
        assertFalse(cRequest.stream().anyMatch(m -> "实现 Redis".equals(m.content())));

        assertTrue(h.agent.switchConversation(b).success());
        List<LlmClient.Message> bView = historyMessages(h.agent);
        assertTrue(bView.stream().anyMatch(m -> "B answer".equals(m.content())));
        assertFalse(bView.stream().anyMatch(m -> "C answer".equals(m.content())));
        assertFalse(bView.stream().anyMatch(m -> "实现 Caffeine".equals(m.content())));
        h.turn("B 继续", "B follow-up");
        SessionTreeIndex.NodeRef b2 = h.lastNode;
        assertEquals(b, h.index().node(b2).orElseThrow().parentRef());
        List<LlmClient.Message> bRequest = h.llm.lastRequest();
        assertTrue(bRequest.stream().anyMatch(m -> "B answer".equals(m.content())));
        assertTrue(bRequest.stream().anyMatch(m -> "B 继续".equals(m.content())));
        assertFalse(bRequest.stream().anyMatch(m -> m.content() != null
                && (m.content().contains("C answer") || m.content().contains("实现 Caffeine")
                || m.content().contains("C follow-up"))),
                "B 分支的新请求不能看到 C 分支的文本或摘要");
        assertEquals(4, h.index().nodes().size());

        assertTrue(h.agent.switchConversation(c).success());
        List<LlmClient.Message> cView = historyMessages(h.agent);
        assertTrue(cView.stream().anyMatch(m -> "C answer".equals(m.content())));
        assertFalse(cView.stream().anyMatch(m -> "B answer".equals(m.content())));
        assertFalse(cView.stream().anyMatch(m -> "B follow-up".equals(m.content())));

        h.turn("在 C 上继续", "C follow-up");
        SessionTreeIndex.NodeRef c2 = h.lastNode;
        assertEquals(c, h.index().node(c2).orElseThrow().parentRef());
        assertEquals(5, h.index().nodes().size());
        assertTrue(h.agent.switchConversation(b2).success());
        assertTrue(historyMessages(h.agent).stream().anyMatch(m -> "B answer".equals(m.content())));
        assertTrue(historyMessages(h.agent).stream().anyMatch(m -> "B follow-up".equals(m.content())));
        assertFalse(historyMessages(h.agent).stream().anyMatch(m -> "C follow-up".equals(m.content())));
    }

    @Test
    void toolProtocolPairingAndFinalReasoningAreNormalized() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "tools-session");
        LlmClient.ToolCall call = new LlmClient.ToolCall("call-1",
                new LlmClient.ToolCall.Function("read_file", "{\"path\":\"README.md\"}"));
        h.turnWithResponses("读取 README", List.of(
                new LlmClient.ChatResponse("assistant", "先读文件", "tool reasoning",
                        List.of(call), 10, 2),
                new LlmClient.ChatResponse("assistant", "B tool answer", "final reasoning",
                        null, 12, 3)));
        SessionTreeIndex.NodeRef b = h.lastNode;
        SessionProjection.Projection projection = h.index().project(b);
        assertTrue(projection.ok(), projection.error());
        List<LlmClient.Message> messages = projection.messages();
        assertEquals("tool reasoning",
                messages.stream().filter(m -> "assistant".equals(m.role())
                                && m.toolCalls() != null && !m.toolCalls().isEmpty())
                        .findFirst().orElseThrow().reasoningContent());
        assertTrue(messages.stream().anyMatch(m -> "tool".equals(m.role())
                && "call-1".equals(m.toolCallId())));
        LlmClient.Message finalMessage = messages.stream()
                .filter(m -> "assistant".equals(m.role())
                        && (m.toolCalls() == null || m.toolCalls().isEmpty()))
                .findFirst().orElseThrow();
        assertNull(finalMessage.reasoningContent(), "最终回答的推理内容不能进入恢复视图");
        assertEquals("B tool answer", finalMessage.content());
        assertEquals("读取 README".substring(0, 1) + "取 README", projection.title());

        // 原始日志里仍保存最终回答的推理原文。
        assertTrue(Files.readString(h.ledger.file(), StandardCharsets.UTF_8).contains("final reasoning"));
    }

    @Test
    void failedTurnDoesNotPublishAndNextTurnRebasesWithStrictCheckpoint() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "failure-session");
        h.turn("第一轮", "A answer");
        SessionTreeIndex.NodeRef a = h.lastNode;

        h.llm.enqueueFailure(new IOException("model offline"));
        Agent.TreeTurnStart failedStart = h.agent.startTreeTurn("turn-failed", UUID.randomUUID().toString());
        assertTrue(failedStart.started());
        ExecutionOutcome failed = h.agent.runWithOutcome("会失败的问题");
        assertFalse(failed.reason() == ExecutionOutcome.Reason.COMPLETED);
        Agent.TreeTurnCompletion failedCompletion = h.agent.completeTreeTurn(
                failedStart.sessionStart(), failed, null);
        assertFalse(failedCompletion.committed());
        SessionTreeIndex afterFailure = h.index();
        assertEquals(1, afterFailure.nodes().size());
        assertEquals(a, afterFailure.selectedRef());

        h.turn("第二轮", "B answer");
        SessionTreeIndex index = h.index();
        assertEquals(2, index.nodes().size());
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertEquals(a, index.node(b).orElseThrow().parentRef());
        SessionProjection.Projection projection = index.project(b);
        assertTrue(projection.ok(), projection.error());
        List<LlmClient.Message> expected = historyMessages(h.agent).stream()
                .map(SessionProjection::normalizeOne).toList();
        assertEquals(expected, projection.messages(),
                "失败轮次留在内存里的消息必须由下一轮检查点完整重建");
        assertTrue(Files.readString(h.ledger.file(), StandardCharsets.UTF_8)
                .contains("\"source\":\"turn_checkpoint\""));
    }

    @Test
    void clearDoesNotResurrectAndNewTurnStartsNewRoot() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "clear-session");
        h.turn("旧问题", "old answer");
        SessionTreeIndex.NodeRef old = h.lastNode;
        h.agent.clearHistory();
        SessionTreeIndex cleared = h.index();
        assertNull(cleared.selectedRef());
        assertTrue(cleared.selectedRef() == null);
        h.turn("新问题", "new answer");
        SessionTreeIndex index = h.index();
        SessionTreeIndex.NodeRef root = h.lastNode;
        assertNull(index.node(root).orElseThrow().parentRef());
        assertEquals(2, index.nodes().size());
        assertTrue(index.project(old).ok());
        assertEquals("old answer", index.project(old).messages().stream()
                .filter(m -> "assistant".equals(m.role())).findFirst().orElseThrow().content());
        assertFalse(index.project(root).messages().stream()
                .anyMatch(m -> "old answer".equals(m.content())));
    }

    @Test
    void legacyLogImportsAsSingleReadOnlyRootWithoutGitBinding() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        ConversationLedger ledger = ConversationLedger.open(history, "legacy-session");
        SessionResume.recordSessionStart(ledger, project.toString());
        ledger.appendMessage("react", "agent", "session_attach",
                LlmClient.Message.system("system prompt"));
        ledger.appendMessage("react", "agent", "user_input", LlmClient.Message.user("旧问题"));
        ledger.appendMessage("react", "agent", "llm_response",
                LlmClient.Message.assistant("旧推理", "旧回答"));
        // 没有完成回答的尾轮应保持原有截断规则。
        ledger.appendMessage("react", "agent", "user_input", LlmClient.Message.user("未完成问题"));

        SessionTreeIndex index = SessionTreeIndex.load(ledger);
        assertEquals(1, index.nodes().size());
        SessionTreeIndex.Node legacy = index.nodes().values().iterator().next();
        assertTrue(legacy.legacyRoot());
        assertFalse(legacy.snapshot().hasPost());
        SessionProjection.Projection projection = index.project(legacy.ref());
        assertTrue(projection.ok(), projection.error());
        assertEquals(2, projection.messages().size());
        assertEquals("旧回答", projection.messages().get(1).content());
        assertFalse(projection.messages().stream().anyMatch(m -> "未完成问题".equals(m.content())));
    }

    @Test
    void tailCorruptionRecoversButMiddleBadLineFails() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "corrupt-session");
        h.turn("第一轮", "A answer");
        SessionTreeIndex.NodeRef a = h.lastNode;
        Files.writeString(h.ledger.file(), "{\"schemaVersion\":1,\"sequence\":999,\"event\":",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        SessionTreeIndex tail = SessionTreeIndex.load(h.ledger);
        assertTrue(tail.tailTruncated());
        assertTrue(tail.project(a).ok());

        // 中间插坏行再跟一条有效记录，必须整体拒绝而不是跳过坏行。
        List<String> lines = new ArrayList<>(Files.readAllLines(h.ledger.file(), StandardCharsets.UTF_8));
        lines.add(lines.size() - 1, "{broken-middle-line");
        Files.write(h.ledger.file(), lines, StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> SessionTreeIndex.load(h.ledger));
    }

    @Test
    void manualCompactionIdleNodeInheritsSnapshotWithoutRecapturing() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "compact-session");
        h.agent.setCompactionSettings(new CompactionSettings(true, true, 16_384, 40));
        String summary = """
                ## 当前目标与成功条件
                继续当前会话。
                ## 用户要求与已确认决定
                保留用户要求。
                ## 已完成工作及证据
                已完成第一轮。
                ## 未解决问题与下一步
                继续回答。
                """;
        h.turn("第一轮 " + "x".repeat(1_500), "A answer");
        SessionTreeIndex.NodeRef a = h.lastNode;
        // 直接补一份带快照的提交节点，便于验证继承标记。
        SessionTreeIndex.SnapshotRef snapshot = new SessionTreeIndex.SnapshotRef("turn-a",
                "1111111111111111111111111111111111111111",
                "2222222222222222222222222222222222222222", true, "", false);
        SessionTreeIndex.NodeRef b = h.commitSnapshotTurn("第二轮", "B answer", snapshot);

        h.llm.enqueueReply(new LlmClient.ChatResponse("assistant", summary, null, null, 10, 2));
        Agent.CompactionResult compact = h.agent.compactHistoryNow();
        assertTrue(compact.compacted(), compact.error());
        SessionTreeIndex index = h.index();
        SessionTreeIndex.NodeRef compactionNode = index.selectedRef();
        assertNotNull(compactionNode);
        SessionTreeIndex.Node node = index.node(compactionNode).orElseThrow();
        assertEquals("compaction", node.kind());
        assertEquals(b, node.parentRef());
        assertTrue(node.inheritedSnapshot());
        assertFalse(node.snapshot().captured(), "空闲压缩节点不能冒充重新捕获快照");
        assertTrue(node.snapshot().hasPost());
        SessionProjection.Projection compressed = index.project(compactionNode);
        assertTrue(compressed.ok(), compressed.error());
        assertTrue(compressed.messages().stream()
                .anyMatch(m -> m.content().contains("继续当前会话")));
        // 父节点和兄弟分支保持原视图，不被压缩摘要污染。
        assertFalse(index.project(b).messages().stream()
                .anyMatch(m -> m.content().contains("继续当前会话")));
        assertFalse(index.project(a).messages().stream()
                .anyMatch(m -> m.content().contains("继续当前会话")));

        h.turn("压缩后继续", "C answer");
        SessionTreeIndex finalIndex = h.index();
        assertEquals(compactionNode, finalIndex.node(h.lastNode).orElseThrow().parentRef());
        assertTrue(finalIndex.project(h.lastNode).ok());
    }

    @Test
    void crossRestartResumeUsesFixedBoundAndS3CanReachSourceBranches() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness s1 = harness(history, project, "s1-session");
        s1.turn("确定缓存接口", "A answer");
        SessionTreeIndex.NodeRef a1 = s1.lastNode;
        s1.turn("实现 Redis", "B answer");
        SessionTreeIndex.NodeRef b1 = s1.lastNode;
        assertTrue(s1.agent.switchConversation(a1).success());
        // 切换后立即退出：只靠日志恢复 A 的选择。
        SessionTreeIndex reloaded = SessionTreeIndex.load(s1.ledger);
        assertEquals(a1, reloaded.selectedRef());

        Harness s2 = harness(history, project, "s2-session");
        byte[] s1BeforeS2 = Files.readAllBytes(s1.ledger.file());
        TreeSession.ResumePlan plan2 = s2.agent.prepareTreeResume("s1-session");
        assertTrue(plan2.projection() != null && plan2.projection().ok(), plan2.message());
        TreeSession.SwitchCheckpoint resumed2 = s2.agent.applyTreeResume(plan2);
        assertTrue(resumed2.success(), resumed2.reason());
        assertEquals("A answer", historyMessages(s2.agent).stream()
                .filter(m -> "assistant".equals(m.role())).findFirst().orElseThrow().content());
        s2.turn("实现 Caffeine", "D answer");
        SessionTreeIndex.NodeRef d2 = s2.lastNode;
        assertEquals(a1, s2.index().node(d2).orElseThrow().parentRef());
        assertArrayEquals(s1BeforeS2, Files.readAllBytes(s1.ledger.file()),
                "S2 的恢复和后续轮次不能改写 S1 来源日志");

        // S1 在 S2 resume 之后继续追加内容，不能改变 S2 已固定的读取上界。
        s1.turn("S1 后续新分支", "E answer");
        SessionTreeIndex.NodeRef e1 = s1.lastNode;
        SessionTreeIndex s2Index = s2.index();
        assertFalse(s2Index.nodes().containsKey(e1));
        assertTrue(s2Index.nodes().containsKey(a1));
        assertTrue(s2Index.nodes().containsKey(b1));
        assertTrue(s2Index.nodes().containsKey(d2));

        // S3 resume S2 后仍能访问 S1 的兄弟分支 B。
        byte[] s2BeforeS3 = Files.readAllBytes(s2.ledger.file());
        Harness s3 = harness(history, project, "s3-session");
        TreeSession.ResumePlan plan3 = s3.agent.prepareTreeResume("s2-session");
        assertTrue(plan3.projection() != null && plan3.projection().ok(), plan3.message());
        assertTrue(s3.agent.applyTreeResume(plan3).success());
        assertArrayEquals(s2BeforeS3, Files.readAllBytes(s2.ledger.file()),
                "S3 的恢复不能改写 S2 来源日志");
        assertTrue(historyMessages(s3.agent).stream()
                .anyMatch(m -> "D answer".equals(m.content())));
        SessionTreeIndex s3Index = s3.index();
        assertEquals(d2, s3Index.selectedRef());
        assertTrue(s3Index.nodes().containsKey(b1), "S3 必须能访问 S1 的兄弟分支 B");
        assertFalse(s3Index.nodes().containsKey(e1), "后续追加仍被固定上界隔离");
        assertTrue(s3.agent.switchConversation(b1).success());
        assertTrue(historyMessages(s3.agent).stream()
                .anyMatch(m -> "B answer".equals(m.content())));
        assertFalse(historyMessages(s3.agent).stream()
                .anyMatch(m -> "D answer".equals(m.content())));
    }

    @Test
    void missingSourceKeepsLocalDescendantsAndDetachedView() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness s1 = harness(history, project, "gone-source");
        s1.turn("源问题", "source answer");
        SessionTreeIndex.NodeRef a1 = s1.lastNode;

        Harness s2 = harness(history, project, "kept-local");
        TreeSession.ResumePlan plan = s2.agent.prepareTreeResume("gone-source");
        assertTrue(plan.projection().ok(), plan.message());
        assertTrue(s2.agent.applyTreeResume(plan).success());
        s2.turn("本地后续", "local answer");
        SessionTreeIndex.NodeRef d2 = s2.lastNode;

        Files.delete(s1.ledger.file());
        SessionTreeIndex index = SessionTreeIndex.load(s2.ledger);
        assertTrue(index.available());
        assertTrue(index.unavailableSessions().containsKey("gone-source"));
        SessionTreeIndex.Node local = index.node(d2).orElseThrow();
        assertTrue(local.usable());
        SessionProjection.Projection projection = index.project(d2);
        assertTrue(projection.ok(), projection.error());
        assertTrue(projection.historyIncomplete());
        assertTrue(projection.messages().stream().anyMatch(m -> "source answer".equals(m.content())));
        assertTrue(projection.messages().stream().anyMatch(m -> "local answer".equals(m.content())));
        assertFalse(index.nodes().containsKey(a1));

        // 重建出的 detached 当前选择视图仍可用于恢复当前对话，但不能再关联未知快照。
        SessionProjection.Projection detached = index.project(a1);
        assertTrue(detached.ok(), detached.error());
        assertTrue(detached.detached());
        assertTrue(detached.messages().stream().anyMatch(m -> "source answer".equals(m.content())));
    }

    @Test
    void duplicateNodeIdsAndCyclesAreRejectedWithoutBreakingHealthyBranch() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "invalid-session");
        h.turn("健康问题", "healthy answer");
        SessionTreeIndex.NodeRef safe = h.lastNode;
        h.turn("将被重复节点 ID 污染的问题", "duplicate target answer");
        SessionTreeIndex.NodeRef healthy = h.lastNode;

        // 手工追加一个指向自身且重复使用健康节点 ID 的伪提交。
        ConversationLedger ledger = h.ledger;
        long seq = ledger.nextSequence();
        java.util.Map<String, Object> duplicate = new java.util.LinkedHashMap<>();
        duplicate.put("treeVersion", 1);
        duplicate.put("nodeId", healthy.nodeId());
        duplicate.put("turnId", "fake-turn");
        duplicate.put("kind", "turn");
        duplicate.put("startSequence", seq - 1);
        duplicate.put("snapshot", SessionTreeIndex.SnapshotRef.empty("无快照").toMap());
        duplicate.put("parentRef", Map.of("sessionId", "invalid-session", "nodeId", "self-cycle"));
        duplicate.put("inheritedSnapshot", false);
        ledger.appendEventStrict(ConversationLedger.TURN_COMMITTED_EVENT,
                "react", "agent", "tree", duplicate);
        java.util.Map<String, Object> selfCycle = new java.util.LinkedHashMap<>();
        selfCycle.put("treeVersion", 1);
        selfCycle.put("nodeId", "self-cycle");
        selfCycle.put("turnId", "cycle-turn");
        selfCycle.put("kind", "turn");
        selfCycle.put("startSequence", seq);
        selfCycle.put("parentRef", Map.of("sessionId", "invalid-session", "nodeId", "self-cycle"));
        selfCycle.put("snapshot", SessionTreeIndex.SnapshotRef.empty("无快照").toMap());
        selfCycle.put("inheritedSnapshot", false);
        ledger.appendEventStrict(ConversationLedger.TURN_COMMITTED_EVENT,
                "react", "agent", "tree", selfCycle);

        SessionTreeIndex index = SessionTreeIndex.load(ledger);
        SessionTreeIndex.NodeRef duplicateRef =
                new SessionTreeIndex.NodeRef("invalid-session", healthy.nodeId());
        assertFalse(index.node(duplicateRef).orElseThrow().usable());
        SessionTreeIndex.NodeRef cycleRef =
                new SessionTreeIndex.NodeRef("invalid-session", "self-cycle");
        assertFalse(index.node(cycleRef).orElseThrow().usable());
        assertThrows(SessionTreeIndex.TreeResolutionException.class,
                () -> index.resolve("self-cycle"));
        assertTrue(index.project(safe).ok(), "无效节点不能拖垮健康分支");
        assertEquals(safe, index.resolve(SessionTreeIndex.shortId(safe.nodeId())));
    }

    @Test
    void ambiguousShortIdAndCrossProjectOrNonCliSourcesAreRejected() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "strict-session");
        h.turn("健康问题", "healthy answer");
        SessionTreeIndex.NodeRef healthy = h.lastNode;
        h.turnWithNodeId("歧义一", "ambiguous one", "abcd0001-0000-0000-0000-000000000001");
        SessionTreeIndex.NodeRef one = h.lastNode;
        h.turnWithNodeId("歧义二", "ambiguous two", "abcd0002-0000-0000-0000-000000000002");
        SessionTreeIndex.NodeRef two = h.lastNode;
        SessionTreeIndex index = h.index();
        assertEquals(3, index.nodes().size());
        assertFalse(index.shortId(one).equals(index.shortId(two)));
        assertFalse(index.shortId(one).toLowerCase().equals("abcd"));
        SessionTreeIndex.TreeResolutionException ambiguous = assertThrows(
                SessionTreeIndex.TreeResolutionException.class, () -> index.resolve("abcd"));
        assertTrue(ambiguous.getMessage().contains("歧义"), ambiguous.getMessage());
        assertEquals(one, index.resolve(index.shortId(one)));
        assertEquals(two, index.resolve(index.shortId(two)));
        assertTrue(index.project(healthy).ok());

        // 跨项目来源：即使文件存在且格式正确，也不能导入当前项目。
        Path otherProject = Files.createDirectories(tempDir.resolve("other-project"));
        Harness other = harness(history, otherProject, "other-project-session");
        other.turn("另一个项目", "other answer");
        byte[] otherBytes = Files.readAllBytes(other.ledger.file());
        byte[] currentBytes = Files.readAllBytes(h.ledger.file());
        TreeSession.ResumePlan cross = h.agent.prepareTreeResume("other-project-session");
        assertFalse(cross.projection().ok(), "不能导入其他项目的会话");
        assertFalse(h.agent.applyTreeResume(cross).success());
        assertArrayEquals(otherBytes, Files.readAllBytes(other.ledger.file()));
        assertArrayEquals(currentBytes, Files.readAllBytes(h.ledger.file()));

        // 非 CLI 渠道：微信/TUI 等记录不能作为 CLI 来源恢复，也不能产生树节点。
        Path nonCliHistory = Files.createDirectories(tempDir.resolve("non-cli-history"));
        ConversationLedger wechat = ConversationLedger.open(nonCliHistory, "wechat-session");
        wechat.appendEventStrict(ConversationLedger.SESSION_START_EVENT, "react", "wechat", "startup",
                Map.of("channel", "wechat", "projectPath", project.toString()));
        wechat.appendMessage("react", "agent", "user_input", LlmClient.Message.user("微信问题"));
        wechat.appendMessage("react", "agent", "llm_response",
                LlmClient.Message.assistant("微信回答"));
        Harness fresh = harness(nonCliHistory, project, "cli-fresh");
        TreeSession.ResumePlan wechatPlan = fresh.agent.prepareTreeResume("wechat-session");
        assertFalse(wechatPlan.projection().ok(), "不能恢复非 CLI 渠道会话");
        assertFalse(fresh.agent.applyTreeResume(wechatPlan).success());
        assertTrue(SessionResume.load(nonCliHistory, project.toString(), "cli-fresh",
                "wechat-session").isEmpty());
        assertTrue(fresh.index().nodes().isEmpty());
    }

    @Test
    void cancelledAndBudgetExhaustedTurnsDoNotPublishNodes() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Path history = tempDir.resolve("history");
        Harness h = harness(history, project, "interrupted-session");
        h.turn("第一轮", "A answer");
        SessionTreeIndex.NodeRef a = h.lastNode;

        // 取消：不提交节点。
        String cancelNode = UUID.randomUUID().toString();
        Agent.TreeTurnStart cancelStart = h.agent.startTreeTurn("turn-cancel", cancelNode);
        assertTrue(cancelStart.started(), cancelStart.reason());
        CancellationToken token = CancellationContext.startRun();
        token.cancel();
        ExecutionOutcome cancelled;
        try (var ignored = CancellationContext.bind(token)) {
            cancelled = h.agent.runWithOutcome("会被取消的问题");
        } finally {
            CancellationContext.clear(token);
        }
        assertEquals(ExecutionOutcome.Reason.CANCELLED, cancelled.reason());
        Agent.TreeTurnCompletion cancelCompletion = h.agent.completeTreeTurn(
                cancelStart.sessionStart(), cancelled, null);
        assertFalse(cancelCompletion.committed());
        SessionTreeIndex afterCancel = h.index();
        assertEquals(1, afterCancel.nodes().size());
        assertFalse(afterCancel.nodes().containsKey(
                new SessionTreeIndex.NodeRef("interrupted-session", cancelNode)));
        assertEquals(a, afterCancel.selectedRef());
        assertTrue(afterCancel.project(a).ok());

        // 预算耗尽：工具轮已计入 token 后触发预算终止，也不能提交可恢复文件节点。
        String key = "simplecli.react.token.budget";
        String old = System.getProperty(key);
        System.setProperty(key, "1");
        String budgetNode = UUID.randomUUID().toString();
        try {
            h.llm.enqueue(List.of(
                    new LlmClient.ChatResponse("assistant", "", null,
                            List.of(new LlmClient.ToolCall("budget-call",
                                    new LlmClient.ToolCall.Function("read_file", "{\"path\":\"a.txt\"}"))),
                            10, 2),
                    new LlmClient.ChatResponse("assistant", "预算收尾", null, null, 10, 2)));
            Agent.TreeTurnStart budgetStart = h.agent.startTreeTurn("turn-budget", budgetNode);
            assertTrue(budgetStart.started(), budgetStart.reason());
            ExecutionOutcome budgetOutcome = h.agent.runWithOutcome("预算受限的问题");
            assertEquals(ExecutionOutcome.Reason.TOKEN_BUDGET_EXCEEDED, budgetOutcome.reason(),
                    budgetOutcome.displayContent());
            Agent.TreeTurnCompletion budgetCompletion = h.agent.completeTreeTurn(
                    budgetStart.sessionStart(), budgetOutcome, null);
            assertFalse(budgetCompletion.committed());
        } finally {
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
        SessionTreeIndex afterBudget = h.index();
        assertEquals(1, afterBudget.nodes().size());
        assertFalse(afterBudget.nodes().containsKey(
                new SessionTreeIndex.NodeRef("interrupted-session", budgetNode)));
        assertEquals(a, afterBudget.selectedRef());
    }

    @Test
    void disabledLedgerStillAllowsOrdinaryChat() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        FakeLlm llm = new FakeLlm();
        Agent agent = new Agent(llm, new StubToolRegistry(project));
        agent.setConversationLedger(ConversationLedger.disabled());
        Agent.TreeTurnStart start = agent.startTreeTurn("turn-1", UUID.randomUUID().toString());
        assertFalse(start.started());
        assertTrue(start.reason().contains("关闭"));
        llm.enqueueReply(new LlmClient.ChatResponse("assistant", "普通回答", null, null, 10, 2));
        assertTrue(agent.run("你好").contains("普通回答"));
        assertTrue(agent.getTreeSession().dirty() || !agent.getTreeSession().available());
    }

    private Harness harness(Path historyRoot, Path project, String sessionId) throws Exception {
        ConversationLedger ledger = ConversationLedger.open(historyRoot, sessionId);
        SessionResume.recordSessionStart(ledger, project.toString());
        FakeLlm llm = new FakeLlm();
        Agent agent = new Agent(llm, new StubToolRegistry(project));
        agent.setConversationLedger(ledger);
        return new Harness(ledger, llm, agent);
    }

    private static List<LlmClient.Message> historyMessages(Agent agent) {
        return agent.getConversationHistory().stream()
                .filter(m -> !"system".equals(m.role()))
                .map(SessionProjection::normalizeOne)
                .toList();
    }

    private final class Harness {
        final ConversationLedger ledger;
        final FakeLlm llm;
        final Agent agent;
        SessionTreeIndex.NodeRef lastNode;

        Harness(ConversationLedger ledger, FakeLlm llm, Agent agent) {
            this.ledger = ledger;
            this.llm = llm;
            this.agent = agent;
        }

        SessionTreeIndex index() throws IOException {
            return SessionTreeIndex.load(ledger);
        }

        void turn(String input, String answer) throws Exception {
            turnWithResponses(input, List.of(new LlmClient.ChatResponse(
                    "assistant", answer, null, null, 10, 2)));
        }

        void turnWithNodeId(String input, String answer, String nodeId) throws Exception {
            llm.enqueue(List.of(new LlmClient.ChatResponse(
                    "assistant", answer, null, null, 10, 2)));
            Agent.TreeTurnStart start = agent.startTreeTurn("turn-" + nodeId, nodeId);
            assertTrue(start.started(), start.reason());
            ExecutionOutcome outcome = agent.runWithOutcome(input);
            assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(),
                    outcome.displayContent());
            Agent.TreeTurnCompletion completion = agent.completeTreeTurn(
                    start.sessionStart(), outcome, null);
            assertTrue(completion.committed(), completion.reason());
            lastNode = completion.node();
        }

        void turnWithResponses(String input, List<LlmClient.ChatResponse> responses)
                throws Exception {
            llm.enqueue(responses);
            String turnId = "react-" + UUID.randomUUID();
            String nodeId = UUID.randomUUID().toString();
            Agent.TreeTurnStart start = agent.startTreeTurn(turnId, nodeId);
            assertTrue(start.started(), start.reason());
            ExecutionOutcome outcome = agent.runWithOutcome(input);
            assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason(),
                    outcome.displayContent());
            Agent.TreeTurnCompletion completion = agent.completeTreeTurn(
                    start.sessionStart(), outcome, null);
            assertTrue(completion.committed(), completion.reason());
            lastNode = completion.node();
        }

        SessionTreeIndex.NodeRef commitSnapshotTurn(String input, String answer,
                                                    SessionTreeIndex.SnapshotRef snapshot)
                throws Exception {
            llm.enqueueReply(new LlmClient.ChatResponse("assistant", answer, null, null, 10, 2));
            String turnId = snapshot.turnId();
            String nodeId = UUID.randomUUID().toString();
            Agent.TreeTurnStart start = agent.startTreeTurn(turnId, nodeId);
            assertTrue(start.started(), start.reason());
            ExecutionOutcome outcome = agent.runWithOutcome(input);
            assertEquals(ExecutionOutcome.Reason.COMPLETED, outcome.reason());
            Agent.TreeTurnCompletion completion = agent.completeTreeTurn(
                    start.sessionStart(), outcome, snapshot);
            assertTrue(completion.committed(), completion.reason());
            lastNode = completion.node();
            return lastNode;
        }
    }

    private static final class StubToolRegistry extends ToolRegistry {
        StubToolRegistry(Path project) {
            super();
            setProjectPath(project.toString());
        }

        @Override
        public List<ToolExecutionResult> executeTools(List<ToolInvocation> invocations) {
            List<ToolExecutionResult> results = new ArrayList<>();
            for (ToolInvocation invocation : invocations) {
                results.add(new ToolExecutionResult(invocation.id(), invocation.name(),
                        invocation.argumentsJson(), "raw tool result", 1L, false, List.of()));
            }
            return results;
        }
    }

    private static final class FakeLlm implements LlmClient {
        private final Queue<Object> responses = new ArrayDeque<>();
        private final List<List<Message>> requests = new ArrayList<>();

        void enqueue(List<ChatResponse> items) {
            responses.addAll(items);
        }

        void enqueueReply(ChatResponse item) {
            responses.add(item);
        }

        void enqueueFailure(IOException failure) {
            responses.add(failure);
        }

        List<Message> lastRequest() {
            return requests.get(requests.size() - 1);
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
