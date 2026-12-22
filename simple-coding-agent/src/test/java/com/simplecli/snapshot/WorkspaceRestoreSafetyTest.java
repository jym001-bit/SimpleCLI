package com.simplecli.snapshot;

import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionTreeIndex;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceRestoreSafetyTest {
    @TempDir
    Path tempDir;

    private SessionTreeTestSupport.PropertySandbox props;
    private final List<SessionTreeTestSupport.Harness> harnesses = new ArrayList<>();

    @BeforeEach
    void setUp() {
        props = new SessionTreeTestSupport.PropertySandbox(tempDir);
        WorkspaceRestoreService.resetTestHooks();
    }

    @AfterEach
    void tearDown() {
        WorkspaceRestoreService.resetTestHooks();
        for (SessionTreeTestSupport.Harness harness : harnesses) {
            harness.close();
        }
        props.close();
    }

    private SessionTreeTestSupport.Harness harness(Path project, String sessionId) throws Exception {
        SessionTreeTestSupport.Harness harness = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), sessionId);
        harnesses.add(harness);
        return harness;
    }

    private static Path project(Path tempDir, String name) throws IOException {
        return Files.createDirectories(tempDir.resolve(name));
    }

    private WorkspaceRestoreService service(SessionTreeTestSupport.Harness harness) {
        return new WorkspaceRestoreService(harness.project, harness.snapshotService,
                tempDir.resolve("private"), 800, 400);
    }

    private void alignWorkspace(SessionTreeTestSupport.Harness harness,
                                SessionTreeIndex.NodeRef target) throws Exception {
        WorkspaceRestoreService restore = service(harness);
        WorkspaceRestorePlanner.Plan plan = restore.preview(harness.index(), target);
        assertTrue(plan.executable(), plan.previewText());
        WorkspaceRestoreService.ApplyResult applied = restore.apply(harness.agent, plan);
        assertTrue(applied.success(), applied.message());
    }

    @Test
    void handEditedWorkspaceRejectsWholePlanAndStalePreview() throws Exception {
        Path project = project(tempDir, "hand-edit");
        Files.writeString(project.resolve("a.txt"), "base\n");
        Files.writeString(project.resolve("b.txt"), "base-b\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-hand");
        h.writeTwoTurn("A", "a.txt", "A-a\n", "b.txt", "A-b\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTwoTurn("B", "a.txt", "B-a\n", "b.txt", "B-b\n");
        SessionTreeIndex.NodeRef b = h.lastNode;
        assertEquals("B-a\n", Files.readString(project.resolve("a.txt")));

        // 手改一个候选文件：整批拒绝，另一个文件也不能被改动。
        Files.writeString(project.resolve("a.txt"), "manual edit\n");
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestorePlanner.Plan blocked = restore.preview(h.index(), a);
        assertFalse(blocked.executable(), blocked.previewText());
        assertTrue(blocked.conflicts().stream().anyMatch(c -> c.contains("手动修改")),
                blocked.conflicts().toString());
        assertTrue(blocked.changes().isEmpty());
        WorkspaceRestoreService.ApplyResult rejected = restore.apply(h.agent, blocked);
        assertFalse(rejected.success());
        assertEquals("manual edit\n", Files.readString(project.resolve("a.txt")));
        assertEquals("B-b\n", Files.readString(project.resolve("b.txt")));
        assertEquals(b, h.index().selectedRef());
        assertEquals(b, h.index().state().baselineNodeRef());
        assertFalse(Files.exists(project.resolve(".simplecli/session-tree/pending"))
                && Files.list(project.resolve(".simplecli/session-tree/pending")).findAny().isPresent());

        // 恢复用户手改后得到可执行预览；预览后又改另一个文件，确认时必须因指纹/冲突失败。
        Files.writeString(project.resolve("a.txt"), "B-a\n");
        WorkspaceRestorePlanner.Plan executable = restore.preview(h.index(), a);
        assertTrue(executable.executable(), executable.previewText());
        Files.writeString(project.resolve("b.txt"), "manual after preview\n");
        WorkspaceRestoreService.ApplyResult stale = restore.apply(h.agent, executable);
        assertFalse(stale.success());
        assertEquals("B-a\n", Files.readString(project.resolve("a.txt")));
        assertEquals("manual after preview\n", Files.readString(project.resolve("b.txt")));
        assertEquals(b, h.index().selectedRef());
        assertEquals(b, h.index().state().baselineNodeRef());
        assertTrue(stale.message().contains("未修改任何文件") || stale.message().contains("已拒绝"),
                stale.message());
    }

    @Test
    void userDeletedUntrackedAndDirectoryConflictsRejectWholePlan() throws Exception {
        Path project = project(tempDir, "conflicts");
        SessionTreeTestSupport.Harness h = harness(project, "s-conflict");
        h.writeTwoTurn("base", "keep.txt", "keep\n", "common.txt", "base\n");
        SessionTreeIndex.NodeRef base = h.lastNode;
        h.writeTwoTurn("A", "new.txt", "A-new\n", "common.txt", "A-common\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        assertTrue(h.agent.switchConversation(base).success());
        alignWorkspace(h, base);
        h.writeTwoTurn("B", "other.txt", "B-other\n", "common.txt", "B-common\n");
        SessionTreeIndex.NodeRef b = h.lastNode;
        WorkspaceRestoreService restore = service(h);

        // 用户删除：基准和目标都存在但不同，工作区缺失 -> 拒绝。
        Files.delete(project.resolve("common.txt"));
        WorkspaceRestorePlanner.Plan deleted = restore.preview(h.index(), a);
        assertFalse(deleted.executable(), deleted.previewText());
        assertTrue(deleted.conflicts().stream().anyMatch(c -> c.contains("用户删除")
                || c.contains("已被用户删除")), deleted.conflicts().toString());
        assertTrue(deleted.changes().isEmpty());
        assertFalse(restore.apply(h.agent, deleted).success());
        assertFalse(Files.exists(project.resolve("common.txt")));
        assertFalse(Files.exists(project.resolve("new.txt")));
        assertEquals("B-other\n", Files.readString(project.resolve("other.txt")));
        Files.writeString(project.resolve("common.txt"), "B-common\n");

        // 目标要求删除的文件已经被用户删除（W 已等于 T）：无需写入，不算冲突。
        Files.delete(project.resolve("other.txt"));
        WorkspaceRestorePlanner.Plan alreadyDeleted = restore.preview(h.index(), a);
        assertTrue(alreadyDeleted.executable(), alreadyDeleted.previewText());
        assertFalse(alreadyDeleted.changes().stream().anyMatch(c -> c.path().equals("other.txt")));
        Files.writeString(project.resolve("other.txt"), "B-other\n");

        // 未跟踪文件占用目标新增路径 -> 拒绝覆盖。
        Files.writeString(project.resolve("new.txt"), "untracked user data\n");
        WorkspaceRestorePlanner.Plan untracked = restore.preview(h.index(), a);
        assertFalse(untracked.executable(), untracked.previewText());
        assertTrue(untracked.conflicts().stream().anyMatch(c -> c.contains("未跟踪")),
                untracked.conflicts().toString());
        assertFalse(restore.apply(h.agent, untracked).success());
        assertEquals("untracked user data\n", Files.readString(project.resolve("new.txt")));
        Files.delete(project.resolve("new.txt"));

        // 目录占用目标文件路径 -> 目录/文件冲突。
        Files.createDirectory(project.resolve("new.txt"));
        WorkspaceRestorePlanner.Plan directory = restore.preview(h.index(), a);
        assertFalse(directory.executable(), directory.previewText());
        assertTrue(directory.conflicts().stream().anyMatch(c -> c.contains("目录")),
                directory.conflicts().toString());
        Files.delete(project.resolve("new.txt"));

        // 清理所有人为冲突后，整个计划可以一次执行。
        WorkspaceRestorePlanner.Plan ok = restore.preview(h.index(), a);
        assertTrue(ok.executable(), ok.previewText());
        assertEquals(3, ok.changes().size());
        assertTrue(restore.apply(h.agent, ok).success());
        assertEquals("A-new\n", Files.readString(project.resolve("new.txt")));
        assertEquals("A-common\n", Files.readString(project.resolve("common.txt")));
        assertFalse(Files.exists(project.resolve("other.txt")));
        assertEquals("keep\n", Files.readString(project.resolve("keep.txt")));
        assertEquals(a, h.index().selectedRef());
        assertEquals(a, h.index().state().baselineNodeRef());
        assertTrue(h.index().state().baselineValid());
    }

    @Test
    void actualGitHeadIndexBranchConfigAndGitFileStayUntouched() throws Exception {
        Path project = project(tempDir, "real-git");
        Git git = Git.init().setDirectory(project.toFile()).call();
        try {
            Files.writeString(project.resolve("tracked.txt"), "tracked base\n");
            Files.writeString(project.resolve("staged.txt"), "staged base\n");
            git.add().addFilepattern("tracked.txt").addFilepattern("staged.txt").call();
            git.commit().setMessage("initial").setAuthor("tester", "tester@example.com")
                    .setCommitter("tester", "tester@example.com").call();
            Files.writeString(project.resolve("staged.txt"), "staged user change\n");
            git.add().addFilepattern("staged.txt").call();
            Repository repository = git.getRepository();
            ObjectId headBefore = repository.resolve("HEAD");
            String branchBefore = repository.getBranch();
            byte[] indexBefore = Files.readAllBytes(project.resolve(".git/index"));
            byte[] headFileBefore = Files.readAllBytes(project.resolve(".git/HEAD"));
            byte[] configBefore = Files.readAllBytes(project.resolve(".git/config"));
            byte[] stagedBefore = Files.readAllBytes(project.resolve("staged.txt"));

            SessionTreeTestSupport.Harness h = harness(project, "s-git");
            h.writeTurn("A", "tracked.txt", "tracked A\n");
            SessionTreeIndex.NodeRef a = h.lastNode;
            h.writeTurn("B", "tracked.txt", "tracked B\n");
            SessionTreeIndex.NodeRef b = h.lastNode;
            WorkspaceRestoreService restore = service(h);
            WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
            assertTrue(plan.executable(), plan.previewText());
            assertTrue(restore.apply(h.agent, plan).success());
            assertEquals("tracked A\n", Files.readString(project.resolve("tracked.txt")));

            assertEquals(headBefore, repository.resolve("HEAD"));
            assertEquals(branchBefore, repository.getBranch());
            assertArrayEquals(indexBefore, Files.readAllBytes(project.resolve(".git/index")));
            assertArrayEquals(headFileBefore, Files.readAllBytes(project.resolve(".git/HEAD")));
            assertArrayEquals(configBefore, Files.readAllBytes(project.resolve(".git/config")));
            assertArrayEquals(stagedBefore, Files.readAllBytes(project.resolve("staged.txt")));
            assertEquals("staged user change\n", Files.readString(project.resolve("staged.txt")));
        } finally {
            git.close();
        }

        // 空目录：捕获和恢复都不能在项目里创建 .git。
        Path emptyProject = project(tempDir, "empty-project");
        SessionTreeTestSupport.Harness empty = harness(emptyProject, "s-empty");
        empty.writeTurn("empty", "a.txt", "a\n");
        assertFalse(Files.exists(emptyProject.resolve(".git")));

        // worktree 风格的 .git 文件（gitdir 指针）字节不能被改写。
        Path pointerProject = project(tempDir, "pointer-project");
        byte[] pointer = "gitdir: ../some-external-worktree-gitdir\n"
                .getBytes(StandardCharsets.UTF_8);
        Files.write(pointerProject.resolve(".git"), pointer);
        SessionTreeTestSupport.Harness pointerHarness = harness(pointerProject, "s-pointer");
        pointerHarness.writeTurn("pointer", "a.txt", "a\n");
        assertArrayEquals(pointer, Files.readAllBytes(pointerProject.resolve(".git")));
    }

    @Test
    void protectedAndConfiguredExcludedFilesAreNotCapturedOrRestored() throws Exception {
        props.set("simplecli.snapshot.excludes", "secret.txt");
        Path project = project(tempDir, "protected");
        Files.writeString(project.resolve(".env"), "API_KEY=base-secret\n");
        Files.writeString(project.resolve("secret.txt"), "secret base\n");
        Files.writeString(project.resolve("a.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-protected");
        h.writeTurn("A", "a.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "a.txt", "B\n");
        // 手工修改受保护/排除文件；它们不应进入快照树或恢复清单。
        Files.createDirectories(project.resolve(".simplecli"));
        Files.writeString(project.resolve(".env"), "API_KEY=current-secret\n");
        Files.writeString(project.resolve("secret.txt"), "secret current\n");
        Files.writeString(project.resolve(".simplecli/config.json"), "{\"user\":true}\n");

        WorkspaceRestoreService restore = service(h);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        assertFalse(plan.changes().stream().anyMatch(c -> c.path().equals(".env")));
        assertFalse(plan.changes().stream().anyMatch(c -> c.path().equals("secret.txt")));
        assertTrue(restore.apply(h.agent, plan).success());
        assertEquals("A\n", Files.readString(project.resolve("a.txt")));
        assertEquals("API_KEY=current-secret\n", Files.readString(project.resolve(".env")));
        assertEquals("secret current\n", Files.readString(project.resolve("secret.txt")));
        assertEquals("{\"user\":true}\n", Files.readString(project.resolve(".simplecli/config.json")));

        // 检查独立仓库快照树也没有收录受保护路径。
        SideGitManager.SnapshotTree tree = h.snapshotService.manager().readSnapshotTree(
                plan.targetSnapshot().postCommitId(), SnapshotPhase.POST_TURN,
                plan.targetSnapshot().turnId());
        assertNotNull(tree.entry("a.txt"));
        assertFalse(tree.entries().keySet().stream().anyMatch(p -> p.equals(".env")
                || p.equals("secret.txt") || p.startsWith(".simplecli/") || p.startsWith(".git/")));
    }

    @Test
    void crlfAndBinaryContentRoundTripExactlyAndPathPolicyRejectsUnsafePaths() throws Exception {
        Path project = project(tempDir, "binary");
        Files.writeString(project.resolve("data.bin"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-binary");
        String bytesAsText = "line1\r\nline2\r\n\u0000\u0001\u00ff";
        byte[] expected = bytesAsText.getBytes(StandardCharsets.UTF_8);
        h.turn("A", List.of(
                SessionTreeTestSupport.toolResponse(SessionTreeTestSupport.tool(
                        "w-bin", "write_file", SessionTreeTestSupport.writeArgs("data.bin", bytesAsText))),
                SessionTreeTestSupport.answer("A done")));
        SessionTreeIndex.NodeRef a = h.lastNode;
        assertArrayEquals(expected, Files.readAllBytes(project.resolve("data.bin")));
        h.turn("B", List.of(
                SessionTreeTestSupport.toolResponse(SessionTreeTestSupport.tool(
                        "w-bin2", "write_file", SessionTreeTestSupport.writeArgs("data.bin", "B\r\n"))),
                SessionTreeTestSupport.answer("B done")));
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        assertTrue(restore.apply(h.agent, plan).success());
        assertArrayEquals(expected, Files.readAllBytes(project.resolve("data.bin")));

        assertFalse(SnapshotPathPolicy.validateRelativePath("../escape.txt").isEmpty());
        assertFalse(SnapshotPathPolicy.validateRelativePath("a/../../escape").isEmpty());
        assertFalse(SnapshotPathPolicy.validateRelativePath("/etc/passwd").isEmpty());
        assertFalse(SnapshotPathPolicy.validateRelativePath("C:/temp/x").isEmpty());
        assertFalse(SnapshotPathPolicy.validateRelativePath("a\\b.txt").isEmpty());
        assertFalse(SnapshotPathPolicy.validateRelativePath("a//b.txt").isEmpty());
        assertFalse(SnapshotPathPolicy.validateRelativePath("CON.txt").isEmpty());
        assertFalse(SnapshotPathPolicy.validateRelativePath("trailing.").isEmpty());
        assertTrue(SnapshotPathPolicy.validateRelativePath("src/main/File.java").isEmpty());
        assertTrue(SnapshotPathPolicy.isProtected(".git/config"));
        assertTrue(SnapshotPathPolicy.isProtected("nested/.git/HEAD"));
        assertTrue(SnapshotPathPolicy.isProtected(".simplecli/write.lock"));
        assertTrue(SnapshotPathPolicy.isProtected(".env.local"));
        assertTrue(SnapshotPathPolicy.isProtected("keys/server.pem"));
        assertTrue(SnapshotPathPolicy.isProtected("id_rsa.pub"));
        assertFalse(SnapshotPathPolicy.isProtected("src/SecretManager.java"));
        try {
            SnapshotPathPolicy.resolveSafe(project, "../outside.txt");
            throw new AssertionError("should reject traversal");
        } catch (IOException expectedFailure) {
            assertTrue(expectedFailure.getMessage().contains("不安全") || expectedFailure.getMessage().contains("路径"));
        }
    }

    @Test
    void symlinkCaseAliasAndDirectorySymlinkAreRejected() throws Exception {
        Path project = project(tempDir, "links");
        Path outside = project(tempDir, "outside");
        Files.writeString(outside.resolve("victim.txt"), "outside\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-links");
        h.writeTwoTurn("base", "keep.txt", "base\n", "common.txt", "base\n");
        SessionTreeIndex.NodeRef base = h.lastNode;
        h.writeTurn("A", "common.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        assertTrue(h.agent.switchConversation(base).success());
        alignWorkspace(h, base);
        h.writeTurn("B", "common.txt", "B\n");
        WorkspaceRestoreService restore = service(h);

        // 大小写别名：目标计划写 common.txt，但磁盘上存在 Common.txt。
        Path alias = project.resolve("Common.txt");
        Files.move(project.resolve("common.txt"), project.resolve("case-rename.tmp"));
        Files.move(project.resolve("case-rename.tmp"), alias);
        WorkspaceRestorePlanner.Plan casePlan = restore.preview(h.index(), a);
        assertFalse(casePlan.executable(), casePlan.previewText());
        assertTrue(casePlan.conflicts().stream().anyMatch(c -> c.contains("大小写")),
                casePlan.conflicts().toString());
        Files.move(alias, project.resolve("common.txt"));

        boolean symlinkSupported = true;
        Path link = project.resolve("linkdir");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            symlinkSupported = false;
        }
        if (symlinkSupported) {
            // 父目录是符号链接/目录联接时，即便工具尝试写入也必须拒绝。
            try {
                SnapshotPathPolicy.resolveSafe(project, "linkdir/victim.txt");
                throw new AssertionError("should reject symlink parent");
            } catch (IOException expectedFailure) {
                assertTrue(expectedFailure.getMessage().contains("符号链接")
                        || expectedFailure.getMessage().contains("目录联接"), expectedFailure.getMessage());
            }
            Files.delete(link);
        }
    }

    @Test
    void pathPolicyExcludesNestedGitMetadataAndNeverTouchesUserGitAfterRestore() throws Exception {
        Path project = project(tempDir, "nested-git");
        Path nested = Files.createDirectories(project.resolve("sub"));
        Files.writeString(nested.resolve(".git"), "gitdir: ../real\n");
        Files.writeString(project.resolve("a.txt"), "base\n");
        SessionTreeTestSupport.Harness h = harness(project, "s-nested");
        h.writeTurn("A", "a.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "a.txt", "B\n");
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        assertTrue(restore.apply(h.agent, plan).success());
        assertEquals("gitdir: ../real\n", Files.readString(nested.resolve(".git")));
    }
}
