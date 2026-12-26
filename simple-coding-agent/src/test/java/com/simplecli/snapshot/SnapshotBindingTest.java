package com.simplecli.snapshot;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.history.SessionTreeIndex;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnapshotBindingTest {
    @TempDir
    Path tempDir;

    private SessionTreeTestSupport.PropertySandbox props;
    private final List<SessionTreeTestSupport.Harness> harnesses = new ArrayList<>();
    private final List<AutoCloseable> services = new ArrayList<>();

    @BeforeEach
    void setUp() {
        props = new SessionTreeTestSupport.PropertySandbox(tempDir);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (AutoCloseable closeable : services) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
        for (SessionTreeTestSupport.Harness harness : harnesses) {
            harness.close();
        }
        props.close();
    }

    private SnapshotConfig config(String name, boolean enabled, int max) {
        return new SnapshotConfig(enabled, tempDir.resolve(name), max,
                List.of(".git", "target", "node_modules"));
    }

    private SnapshotService service(SideGitManager manager) {
        SnapshotService service = new SnapshotService(manager);
        services.add(service);
        return service;
    }

    @Test
    void exactLookupIsIndependentOfMaxSnapshotsAndCleanupDoesNotReinitialize() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("exact"));
        SideGitManager manager = new SideGitManager(project, config("snap-exact", true, 1));
        SnapshotService service = service(manager);
        SnapshotService.TreeTurnCapture<String> first = service.runTreeTurn("turn-one", "first", () -> {
            Files.writeString(project.resolve("a.txt"), "one\n");
            return "first-value";
        });
        assertTrue(first.complete(), first.missingReason());
        assertEquals("first-value", first.value());
        String pre = first.preCommitId();
        String post = first.postCommitId();
        assertEquals(40, pre.length());
        assertEquals(40, post.length());
        assertNotEquals(pre, post);
        assertTrue(pre.matches("[0-9a-f]{40}"));
        assertTrue(post.matches("[0-9a-f]{40}"));
        assertEquals(SnapshotPhase.PRE_TURN, first.pre().snapshot().phase());
        assertEquals(SnapshotPhase.POST_TURN, first.post().snapshot().phase());
        assertEquals("turn-one", first.pre().snapshot().turnId());
        assertEquals("turn-one", first.post().snapshot().turnId());

        // 列表上限只影响列表显示，不影响按完整提交 ID 精确查询。
        List<TurnSnapshot> listed = manager.listSnapshots(0);
        assertEquals(1, listed.size());
        assertEquals(post, listed.get(0).commitId());
        assertTrue(manager.findSnapshotExact(pre, SnapshotPhase.PRE_TURN, "turn-one").isPresent());
        assertTrue(manager.findSnapshotExact(post, SnapshotPhase.POST_TURN, "turn-one").isPresent());
        assertTrue(manager.findSnapshotExact(post, SnapshotPhase.PRE_TURN, "turn-one").isEmpty());
        assertTrue(manager.findSnapshotExact(post, SnapshotPhase.POST_TURN, "turn-two").isEmpty());
        assertTrue(manager.findSnapshotExact("HEAD", SnapshotPhase.POST_TURN, "turn-one").isEmpty());
        assertTrue(manager.findSnapshotExact(post.substring(0, 10), SnapshotPhase.POST_TURN, "turn-one")
                .isEmpty());
        assertTrue(manager.findSnapshotExact(post.toUpperCase(), SnapshotPhase.POST_TURN, "turn-one")
                .isEmpty());
        assertTrue(manager.findSnapshotExact("0000000000000000000000000000000000000000",
                SnapshotPhase.POST_TURN, "turn-one").isEmpty());

        // 清理只删除独立仓库；只读精确查询不能再初始化目录或改写 exclude。
        assertTrue(service.clean().contains("⚠"));
        String cleanedMessage = service.cleanConfirmed();
        assertTrue(cleanedMessage.contains("已清理"), cleanedMessage);
        assertFalse(Files.exists(manager.gitDir()), cleanedMessage);
        assertTrue(manager.findSnapshotExact(post, SnapshotPhase.POST_TURN, "turn-one").isEmpty());
        assertFalse(Files.exists(manager.gitDir()), "只读查询不得重新初始化快照仓库");
        assertTrue(manager.findSnapshotExact(pre, SnapshotPhase.PRE_TURN, "turn-one").isEmpty());
        assertFalse(Files.exists(manager.gitDir()));
    }

    @Test
    void disabledSnapshotsStillPublishConversationNodeButCannotRestoreFiles() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("disabled"));
        SnapshotService disabled = service(new SideGitManager(project, config("snap-disabled", false, 50)));
        SessionTreeTestSupport.Harness h = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), "s-disabled", disabled);
        harnesses.add(h);
        SessionTreeIndex.NodeRef node = h.writeTurn("disabled turn", "a.txt", "A\n");
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
        SessionTreeIndex.Node nodeRecord = h.index().node(node).orElseThrow();
        assertFalse(nodeRecord.snapshot().captured());
        assertTrue(nodeRecord.snapshot().missingReason().contains("关闭"), nodeRecord.snapshot().missingReason());
        assertTrue(h.index().state().baselineValid() == false);
        assertTrue(h.agent.switchConversation(node).success());
        WorkspaceRestoreService restore = new WorkspaceRestoreService(
                project, disabled, tempDir.resolve("private"), 500, 300);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), node);
        assertFalse(plan.executable());
        assertTrue(plan.fatalError().contains("基准") || plan.fatalError().contains("快照"),
                plan.fatalError());
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
    }

    @Test
    void captureFailureKeepsNodeConversationOnlyWithReason() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("capture-fail"));
        SideGitManager failing = new SideGitManager(project, config("snap-fail", true, 50)) {
            @Override
            public synchronized TurnSnapshot postTurnSnapshot(String turnId, String summary)
                    throws IOException, GitAPIException {
                throw new IOException("simulated post capture failure");
            }
        };
        SnapshotService service = service(failing);
        SessionTreeTestSupport.Harness h = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), "s-fail", service);
        harnesses.add(h);
        SessionTreeIndex.NodeRef node = h.writeTurn("failing turn", "a.txt", "A\n");
        SessionTreeIndex.Node record = h.index().node(node).orElseThrow();
        assertFalse(record.snapshot().captured());
        assertTrue(record.snapshot().missingReason().contains("轮后快照不可用"),
                record.snapshot().missingReason());
        assertTrue(record.snapshot().preCommitId().length() == 40);
        assertEquals("", record.snapshot().postCommitId());
        assertTrue(h.agent.switchConversation(node).success());
        WorkspaceRestoreService restore = new WorkspaceRestoreService(
                project, service, tempDir.resolve("private"), 500, 300);
        assertFalse(restore.preview(h.index(), node).executable());
    }

    @Test
    void secondTreeTurnWaitsForFirstPostCaptureAndIdsNeverCrossBind() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("serialized"));
        CountDownLatch firstPostEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstPost = new CountDownLatch(1);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        SideGitManager blocking = new SideGitManager(project, config("snap-serial", true, 50)) {
            @Override
            public synchronized TurnSnapshot preTurnSnapshot(String turnId, String summary)
                    throws IOException, GitAPIException {
                events.add("pre:" + turnId);
                return super.preTurnSnapshot(turnId, summary);
            }

            @Override
            public synchronized TurnSnapshot postTurnSnapshot(String turnId, String summary)
                    throws IOException, GitAPIException {
                TurnSnapshot snapshot = super.postTurnSnapshot(turnId, summary);
                events.add("post:" + turnId);
                if ("turn-blocked".equals(turnId)) {
                    firstPostEntered.countDown();
                    try {
                        assertTrue(releaseFirstPost.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                return snapshot;
            }
        };
        SnapshotService service = service(blocking);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch secondSupplierEntered = new CountDownLatch(1);
            Future<SnapshotService.TreeTurnCapture<String>> firstFuture = executor.submit(() ->
                    service.runTreeTurn("turn-blocked", "first", () -> {
                        Files.writeString(project.resolve("a.txt"), "one\n");
                        return "one";
                    }));
            assertTrue(firstPostEntered.await(5, TimeUnit.SECONDS));
            Future<SnapshotService.TreeTurnCapture<String>> secondFuture = executor.submit(() ->
                    service.runTreeTurn("turn-second", "second", () -> {
                        secondSupplierEntered.countDown();
                        Files.writeString(project.resolve("a.txt"), "two\n");
                        return "two";
                    }));
            Thread.sleep(200);
            assertFalse(secondSupplierEntered.await(50, TimeUnit.MILLISECONDS),
                    "上一轮轮后捕获未退出时，下一轮不得开始 PRE/模型执行");
            releaseFirstPost.countDown();
            SnapshotService.TreeTurnCapture<String> first = firstFuture.get(10, TimeUnit.SECONDS);
            SnapshotService.TreeTurnCapture<String> second = secondFuture.get(10, TimeUnit.SECONDS);
            assertTrue(first.complete(), first.missingReason());
            assertTrue(second.complete(), second.missingReason());
            assertEquals("one", first.value());
            assertEquals("two", second.value());
            assertNotEquals(first.preCommitId(), second.preCommitId());
            assertNotEquals(first.postCommitId(), second.postCommitId());
            assertEquals(List.of("pre:turn-blocked", "post:turn-blocked",
                    "pre:turn-second", "post:turn-second"), events);
            Optional<TurnSnapshot> firstPost = blocking.findSnapshotExact(
                    first.postCommitId(), SnapshotPhase.POST_TURN, "turn-blocked");
            Optional<TurnSnapshot> secondPre = blocking.findSnapshotExact(
                    second.preCommitId(), SnapshotPhase.PRE_TURN, "turn-second");
            assertTrue(firstPost.isPresent());
            assertTrue(secondPre.isPresent());
            assertTrue(blocking.findSnapshotExact(first.postCommitId(),
                    SnapshotPhase.POST_TURN, "turn-second").isEmpty());
            assertTrue(blocking.findSnapshotExact(second.preCommitId(),
                    SnapshotPhase.PRE_TURN, "turn-blocked").isEmpty());
            // 第一轮 POST 应看到 one，第二轮 POST 看到 two，不能错绑。
            SideGitManager.SnapshotTree firstTree = blocking.readSnapshotTree(
                    first.postCommitId(), SnapshotPhase.POST_TURN, "turn-blocked");
            SideGitManager.SnapshotTree secondTree = blocking.readSnapshotTree(
                    second.postCommitId(), SnapshotPhase.POST_TURN, "turn-second");
            assertEquals(WorkspaceRestorePlanner.sha256("one\n".getBytes()),
                    firstTree.entry("a.txt").sha256());
            assertEquals(WorkspaceRestorePlanner.sha256("two\n".getBytes()),
                    secondTree.entry("a.txt").sha256());
        } finally {
            releaseFirstPost.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void cleanedSnapshotsKeepConversationNodesSwitchableButRejectWorkspaceRestore() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("cleaned"));
        SessionTreeTestSupport.Harness h = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), "s-cleaned");
        harnesses.add(h);
        SessionTreeIndex.NodeRef a = h.writeTurn("A", "a.txt", "A\n");
        SessionTreeIndex.NodeRef b = h.writeTurn("B", "a.txt", "B\n");
        String cleaned = h.snapshotService.cleanConfirmed();
        assertTrue(cleaned.contains("已清理"), cleaned);
        assertFalse(Files.exists(h.snapshotService.manager().gitDir()), cleaned);
        // 对话树节点和切换仍然可用。
        assertTrue(h.agent.switchConversation(a).success());
        assertEquals(a, h.index().selectedRef());
        assertEquals("B\n", Files.readString(project.resolve("a.txt")));
        WorkspaceRestoreService restore = new WorkspaceRestoreService(
                project, h.snapshotService, tempDir.resolve("private"), 500, 300);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertFalse(plan.executable());
        assertTrue(plan.conflicts().stream().anyMatch(c -> c.contains("缺失或无法读取必要快照")),
                plan.conflicts().toString());
        assertFalse(Files.exists(h.snapshotService.manager().gitDir()));
    }
}
