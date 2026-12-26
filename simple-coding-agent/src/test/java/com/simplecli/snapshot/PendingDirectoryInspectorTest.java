package com.simplecli.snapshot;

import com.simplecli.history.SessionTreeIndex;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 任务 B 验收：待恢复目录只读检查统一组件（B01–B06，CLI/后台磁盘判断）。 */
class PendingDirectoryInspectorTest {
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

    private Path project(String name) throws IOException {
        return Files.createDirectories(tempDir.resolve(name));
    }

    private SessionTreeTestSupport.Harness harness(Path project, String sessionId) throws Exception {
        SessionTreeTestSupport.Harness harness = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), sessionId);
        harnesses.add(harness);
        return harness;
    }

    private WorkspaceRestoreService service(SessionTreeTestSupport.Harness h) {
        return new WorkspaceRestoreService(h.project, h.snapshotService,
                tempDir.resolve("private"), 1500, 800);
    }

    private static Path pendingDir(Path project) {
        return project.resolve(".simplecli/session-tree/pending");
    }

    private String interruptedPending(Path project, String sessionId) throws Exception {
        Files.writeString(project.resolve("b.txt"), "base\n", StandardCharsets.UTF_8);
        SessionTreeTestSupport.Harness h = harness(project, sessionId);
        h.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "b.txt", "B\n");
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        AtomicReference<String> opId = new AtomicReference<>();
        WorkspaceRestoreService.testAfterFileAppliedHook = (op, path) -> {
            opId.set(op);
            throw new WorkspaceRestoreService.SimulatedCrash("interrupt after apply");
        };
        try {
            assertThrows(WorkspaceRestoreService.SimulatedCrash.class, () -> restore.apply(h.agent, plan));
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertNotNull(opId.get());
        assertTrue(Files.exists(pendingDir(project).resolve(opId.get() + ".json")));
        return opId.get();
    }

    private static PendingDirectoryInspector.Inspection inspect(Path project) {
        return new PendingDirectoryInspector(project).inspect();
    }

    /** 与真实文件系统一致的包内适配器，供确定性注入包装。 */
    private static PendingDirectoryInspector.FileAccess realAccess() {
        return new PendingDirectoryInspector.FileAccess() {
            @Override
            public BasicFileAttributes readAttributes(Path path) throws IOException {
                return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            }

            @Override
            public boolean isSymlinkOrReparse(Path path) {
                return SnapshotPathPolicy.isSymlinkOrReparse(path);
            }

            @Override
            public DirectoryStream<Path> newDirectoryStream(Path path) throws IOException {
                return Files.newDirectoryStream(path);
            }
        };
    }

    private static BasicFileAttributes asSymbolicLink(BasicFileAttributes real) {
        return new BasicFileAttributes() {
            @Override
            public FileTime lastModifiedTime() {
                return real.lastModifiedTime();
            }

            @Override
            public FileTime lastAccessTime() {
                return real.lastAccessTime();
            }

            @Override
            public FileTime creationTime() {
                return real.creationTime();
            }

            @Override
            public boolean isRegularFile() {
                return false;
            }

            @Override
            public boolean isDirectory() {
                return false;
            }

            @Override
            public boolean isSymbolicLink() {
                return true;
            }

            @Override
            public boolean isOther() {
                return false;
            }

            @Override
            public long size() {
                return 0L;
            }

            @Override
            public Object fileKey() {
                return null;
            }
        };
    }

    /** 创建真实目录链接/联接：先尝试符号链接，Windows 下退回无管理员也可用的目录联接（Junction）。 */
    private static boolean createDirectoryLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return Files.exists(link, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException | SecurityException first) {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                return false;
            }
            try {
                String script = "New-Item -ItemType Junction -Path '"
                        + link.toAbsolutePath().toString().replace("'", "''") + "' -Target '"
                        + target.toAbsolutePath().toString().replace("'", "''") + "' | Out-Null";
                Process process = new ProcessBuilder("powershell", "-NoProfile", "-Command", script)
                        .redirectErrorStream(true).start();
                boolean finished = process.waitFor(20, TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    return false;
                }
                return process.exitValue() == 0 && Files.exists(link, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException | InterruptedException unsupported) {
                if (unsupported instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }
        }
    }

    /** 构造某一层被链接目录替换的项目：level 0=.simplecli, 1=session-tree, 2=pending。 */
    private Path linkedProjectWithTarget(int level, Path target) throws IOException {
        Path project = project("link-" + level + "-" + System.nanoTime());
        Path simplecli = project.resolve(".simplecli");
        Path sessionTree = simplecli.resolve("session-tree");
        Path pending = sessionTree.resolve("pending");
        Path linkPath;
        switch (level) {
            case 0 -> {
                Files.createDirectories(project);
                linkPath = simplecli;
            }
            case 1 -> {
                Files.createDirectories(simplecli);
                linkPath = sessionTree;
            }
            case 2 -> {
                Files.createDirectories(sessionTree);
                linkPath = pending;
            }
            default -> throw new IllegalArgumentException("level " + level);
        }
        assertTrue(createDirectoryLink(linkPath, target), "无法在临时目录创建目录链接/联接: " + linkPath);
        return project;
    }

    private Path nonEmptyLinkTarget(String name) throws IOException {
        Path target = Files.createDirectories(tempDir.resolve("targets").resolve(name));
        Files.createDirectories(target.resolve("session-tree").resolve("pending"));
        Files.createDirectories(target.resolve("pending"));
        Files.writeString(target.resolve("pending").resolve("leaked.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(target.resolve("session-tree").resolve("pending").resolve("leaked.json"),
                "{}", StandardCharsets.UTF_8);
        Files.writeString(target.resolve("leaked.json"), "{}", StandardCharsets.UTF_8);
        return target;
    }

    // B01：各级缺失、正常空目录 -> CLI / 后台磁盘判断一致，不创建任何目录。
    @Test
    void b01MissingAndEmptyDirectoriesAreConsistentAndCreateNothing() throws Exception {
        // 1) 完全缺失 .simplecli。
        Path absent = project("b01-absent");
        PendingDirectoryInspector.Inspection absentInspection = inspect(absent);
        assertEquals(PendingDirectoryInspector.DirectoryStatus.NOT_CREATED, absentInspection.status());
        assertTrue(absentInspection.complete());
        assertTrue(absentInspection.diskAllowed());
        assertTrue(absentInspection.recordFiles().isEmpty());
        assertTrue(absentInspection.abnormalEntries().isEmpty());
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(absent));
        SessionTreeTestSupport.Harness absentHarness = harness(absent, "s-b01-absent");
        WorkspaceRestoreService absentService = service(absentHarness);
        assertEquals(WorkspaceRestoreService.PendingScanState.CLEAN,
                absentService.listPendingOverview().state());
        assertFalse(Files.exists(absent.resolve(".simplecli")), "只读检查不得创建目录");

        // 2) .simplecli 存在、session-tree 缺失。
        Path partial = project("b01-partial");
        Files.createDirectories(partial.resolve(".simplecli"));
        PendingDirectoryInspector.Inspection partialInspection = inspect(partial);
        assertEquals(PendingDirectoryInspector.DirectoryStatus.NOT_CREATED, partialInspection.status());
        assertTrue(partialInspection.diskAllowed());
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(partial));
        SessionTreeTestSupport.Harness partialHarness = harness(partial, "s-b01-partial");
        assertEquals(WorkspaceRestoreService.PendingScanState.CLEAN,
                service(partialHarness).listPendingOverview().state());
        assertFalse(Files.exists(partial.resolve(".simplecli/session-tree")), "缺失层级不得被创建");

        // 3) 三层都为普通目录且完整枚举为空。
        Path empty = project("b01-empty");
        Files.createDirectories(pendingDir(empty));
        PendingDirectoryInspector.Inspection emptyInspection = inspect(empty);
        assertEquals(PendingDirectoryInspector.DirectoryStatus.EMPTY, emptyInspection.status());
        assertTrue(emptyInspection.complete());
        assertTrue(emptyInspection.diskAllowed());
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(empty));
        SessionTreeTestSupport.Harness emptyHarness = harness(empty, "s-b01-empty");
        assertEquals(WorkspaceRestoreService.PendingScanState.CLEAN,
                service(emptyHarness).listPendingOverview().state());
        try (var entries = Files.list(pendingDir(empty))) {
            assertEquals(0, entries.count(), "只读检查不得创建临时文件或记录");
        }
    }

    // B02（共享判定与 CLI）：三层路径分别替换成普通文件 -> 全部拒绝并指出具体层级。
    @Test
    void b02RegularFileAtEachLevelRejectedWithLevelName() throws Exception {
        String[] labels = {".simplecli", ".simplecli/session-tree", ".simplecli/session-tree/pending"};
        for (int level = 0; level < 3; level++) {
            Path project = project("b02-level-" + level);
            Path simplecli = project.resolve(".simplecli");
            Path sessionTree = simplecli.resolve("session-tree");
            Path pending = sessionTree.resolve("pending");
            switch (level) {
                case 0 -> Files.writeString(simplecli, "not a directory\n", StandardCharsets.UTF_8);
                case 1 -> {
                    Files.createDirectories(simplecli);
                    Files.writeString(sessionTree, "not a directory\n", StandardCharsets.UTF_8);
                }
                default -> {
                    Files.createDirectories(sessionTree);
                    Files.writeString(pending, "not a directory\n", StandardCharsets.UTF_8);
                }
            }
            PendingDirectoryInspector.Inspection inspection = inspect(project);
            assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status(),
                    "level=" + level);
            assertFalse(inspection.complete());
            assertFalse(inspection.diskAllowed());
            assertTrue(inspection.failureDiagnostic().contains(labels[level]),
                    inspection.failureDiagnostic());
            String denial = WorkspaceActivityAccess.diskAdmissionDeniedReason(project);
            assertNotNull(denial, "level=" + level);
            assertTrue(denial.contains("无法确认"), denial);
            String cliDiagnostic = cliFailureDiagnostic(project, "s-b02-" + level);
            assertFalse(cliDiagnostic.isBlank(), "level=" + level);
        }
    }

    private String cliFailureDiagnostic(Path project, String sessionId) throws Exception {
        SessionTreeTestSupport.Harness h = harness(project, sessionId);
        WorkspaceRestoreService.PendingScan scan = service(h).listPendingOverview();
        assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, scan.state());
        assertFalse(scan.diagnostics().isEmpty());
        return String.join("; ", scan.diagnostics());
    }

    // B03：真实目录联接（Windows Junction，或平台允许的目录符号链接）三层全部拒绝，且不读取目标记录。
    @Test
    void b03RealDirectoryLinksAtEachLevelRejectedWithoutReadingTarget() throws Exception {
        for (int level = 0; level < 3; level++) {
            for (boolean nonEmpty : new boolean[]{false, true}) {
                Path target = nonEmpty
                        ? nonEmptyLinkTarget("nonempty-" + level + "-" + System.nanoTime())
                        : Files.createDirectories(tempDir.resolve("targets").resolve(
                        "empty-" + level + "-" + System.nanoTime()));
                Path project = linkedProjectWithTarget(level, target);
                Path linkPath = level == 0 ? project.resolve(".simplecli")
                        : level == 1 ? project.resolve(".simplecli/session-tree")
                        : project.resolve(".simplecli/session-tree/pending");
                Assumptions.assumeTrue(Files.isSymbolicLink(linkPath)
                                || SnapshotPathPolicy.isSymlinkOrReparse(linkPath),
                        "平台未能创建真实链接/联接（未构造出链接层级）");

                PendingDirectoryInspector.Inspection inspection = inspect(project);
                assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status(),
                        "level=" + level + " nonEmpty=" + nonEmpty);
                assertFalse(inspection.complete());
                assertEquals(0, inspection.recordFiles().size(), "链接目标记录不得被读取为记录文件");
                assertEquals(0, inspection.abnormalEntries().size());
                assertTrue(inspection.failureDiagnostic().contains("链接") || inspection.failureDiagnostic().contains("联接"),
                        inspection.failureDiagnostic());
                String expectedLevel = level == 0 ? ".simplecli"
                        : level == 1 ? ".simplecli/session-tree" : ".simplecli/session-tree/pending";
                assertTrue(inspection.failureDiagnostic().contains(expectedLevel),
                        "诊断应指出具体层级: " + inspection.failureDiagnostic());
                String denial = WorkspaceActivityAccess.diskAdmissionDeniedReason(project);
                assertNotNull(denial);

                SessionTreeTestSupport.Harness h = harness(project, "s-b03-" + level + "-" + nonEmpty);
                WorkspaceRestoreService.PendingScan scan = service(h).listPendingOverview();
                assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, scan.state());
                assertTrue(scan.records().isEmpty(), "不得顺着链接读取目标记录");
                for (String diagnostic : scan.diagnostics()) {
                    assertFalse(diagnostic.contains("leaked"), "诊断不得暴露链接目标里的记录名: " + diagnostic);
                    assertFalse(diagnostic.contains(tempDir.toString()), "诊断不得输出绝对路径: " + diagnostic);
                }
                if (nonEmpty) {
                    assertTrue(Files.exists(target.resolve("leaked.json")),
                            "不得清理或删除链接目标中的记录");
                    assertTrue(Files.exists(target.resolve("pending").resolve("leaked.json")),
                            "不得清理或删除链接目标中的记录");
                }
            }
        }
    }

    // B03 补充：真实符号链接指向不存在目标（受权限限制时明确跳过，由注入属性用例覆盖同一分支）。
    @Test
    void b03SymlinkToMissingTargetRejectedWhenPlatformSupports() throws Exception {
        Path firstProject = project("b03-symlink-probe");
        Path firstLink = firstProject.resolve(".simplecli");
        Path missing = tempDir.resolve("does-not-exist-target");
        try {
            Files.createSymbolicLink(firstLink, missing);
        } catch (IOException | UnsupportedOperationException | SecurityException unsupported) {
            Assumptions.assumeTrue(false, "当前环境无法创建符号链接（权限/平台限制）: " + unsupported);
        }
        // 首次已在 .simplecli 层创建成功，继续验证三层。
        checkMissingTargetLink(0, firstProject, missing);
        for (int level = 1; level < 3; level++) {
            Path project = project("b03-symlink-" + level);
            Path linkPath = level == 1 ? project.resolve(".simplecli/session-tree")
                    : project.resolve(".simplecli/session-tree/pending");
            if (level == 1) {
                Files.createDirectories(project.resolve(".simplecli"));
            } else {
                Files.createDirectories(project.resolve(".simplecli/session-tree"));
            }
            Files.createSymbolicLink(linkPath, missing);
            checkMissingTargetLink(level, project, missing);
        }
    }

    private void checkMissingTargetLink(int level, Path project, Path missing) throws Exception {
        assertFalse(Files.exists(missing), "链接目标应不存在");
        PendingDirectoryInspector.Inspection inspection = inspect(project);
        assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status(),
                "level=" + level);
        assertTrue(inspection.failureDiagnostic().contains("链接"), inspection.failureDiagnostic());
        String denial = WorkspaceActivityAccess.diskAdmissionDeniedReason(project);
        assertNotNull(denial);
        String cliDiagnostic = cliFailureDiagnostic(project, "s-b03-missing-" + level);
        assertFalse(cliDiagnostic.isBlank());
    }

    // B03 确定性覆盖：注入属性适配器把任意一层报告为符号链接属性（不依赖系统建链接权限）。
    @Test
    void b03InjectedSymbolicLinkAttributeAtEachLevelRejected() throws Exception {
        PendingDirectoryInspector.FileAccess base = realAccess();
        for (int level = 0; level < 3; level++) {
            Path project = project("b03-injected-" + level);
            Files.createDirectories(pendingDir(project));
            Path levelPath = level == 0 ? project.resolve(".simplecli")
                    : level == 1 ? project.resolve(".simplecli/session-tree") : pendingDir(project);
            PendingDirectoryInspector.testFileAccess = new PendingDirectoryInspector.FileAccess() {
                @Override
                public BasicFileAttributes readAttributes(Path path) throws IOException {
                    BasicFileAttributes attributes = base.readAttributes(path);
                    return path.equals(levelPath) ? asSymbolicLink(attributes) : attributes;
                }

                @Override
                public boolean isSymlinkOrReparse(Path path) {
                    return base.isSymlinkOrReparse(path);
                }

                @Override
                public DirectoryStream<Path> newDirectoryStream(Path path) throws IOException {
                    return base.newDirectoryStream(path);
                }
            };
            try {
                PendingDirectoryInspector.Inspection inspection = inspect(project);
                assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status(),
                        "注入符号链接属性层 level=" + level);
                assertFalse(inspection.complete());
                assertTrue(inspection.failureDiagnostic().contains("链接")
                                || inspection.failureDiagnostic().contains("联接"),
                        inspection.failureDiagnostic());
                String denial = WorkspaceActivityAccess.diskAdmissionDeniedReason(project);
                assertNotNull(denial);
                assertTrue(denial.contains("无法确认"), denial);
                SessionTreeTestSupport.Harness h = harness(project, "s-b03-inj-" + level);
                assertEquals(WorkspaceRestoreService.PendingScanState.FAILED,
                        service(h).listPendingOverview().state());
            } finally {
                PendingDirectoryInspector.resetTestHooks();
            }
        }
    }

    // B04：合法 JSON、损坏 JSON、异常条目（链接/目录/不可读）、非 JSON 残留：无静默放行，健康记录可诊断，不自动删除。
    @Test
    void b04HealthyCorruptAbnormalAndResidualEntriesDiagnosedWithoutDeletion() throws Exception {
        Path project = project("b04");
        String goodId = interruptedPending(project, "s-b04");
        Path pending = pendingDir(project);
        Path goodFile = pending.resolve(goodId + ".json");
        Path backupDir = Path.of(new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(Files.readString(goodFile, StandardCharsets.UTF_8)).path("privateBackupDir").asText(""));
        assertTrue(Files.exists(backupDir), "前置：有效记录的私有备份应存在");
        Files.writeString(pending.resolve("broken.json"), "{not valid json", StandardCharsets.UTF_8);
        Path dirEntry = Files.createDirectories(pending.resolve("dir.json"));
        Path residual = pending.resolve("orphan.tmp");
        Files.writeString(residual, "temp residue\n", StandardCharsets.UTF_8);
        Path linkedEntry = pending.resolve("linked.json");
        Files.writeString(linkedEntry, "{}", StandardCharsets.UTF_8);
        Path unreadableEntry = pending.resolve("unreadable.json");
        Files.writeString(unreadableEntry, "{}", StandardCharsets.UTF_8);

        PendingDirectoryInspector.FileAccess base = realAccess();
        PendingDirectoryInspector.testFileAccess = new PendingDirectoryInspector.FileAccess() {
            @Override
            public BasicFileAttributes readAttributes(Path path) throws IOException {
                if (path.equals(unreadableEntry)) {
                    throw new IOException("entry attr denied by test");
                }
                return base.readAttributes(path);
            }

            @Override
            public boolean isSymlinkOrReparse(Path path) {
                if (path.equals(linkedEntry)) {
                    return true;
                }
                return base.isSymlinkOrReparse(path);
            }

            @Override
            public DirectoryStream<Path> newDirectoryStream(Path path) throws IOException {
                return base.newDirectoryStream(path);
            }
        };
        try {
            PendingDirectoryInspector.Inspection inspection = inspect(project);
            assertEquals(PendingDirectoryInspector.DirectoryStatus.ENTRIES_PRESENT, inspection.status());
            assertTrue(inspection.complete());
            assertFalse(inspection.diskAllowed());
            assertTrue(inspection.recordFiles().contains(goodFile), "健康记录应保留在已验证文件列表");
            assertTrue(inspection.recordFiles().contains(pending.resolve("broken.json")),
                    "损坏 JSON 在目录层仍是普通 JSON 记录，由 CLI 业务解析判定损坏");
            assertFalse(inspection.recordFiles().contains(linkedEntry));
            assertFalse(inspection.recordFiles().contains(unreadableEntry));
            assertFalse(inspection.recordFiles().contains(residual));
            assertEquals(4, inspection.abnormalEntries().size(), inspection.abnormalEntries().toString());
            assertTrue(inspection.abnormalEntries().stream()
                    .anyMatch(e -> e.name().equals("linked.json") && e.kind().equals("link")));
            assertTrue(inspection.abnormalEntries().stream()
                    .anyMatch(e -> e.name().equals("dir.json") && e.kind().equals("not-regular-file")));
            assertTrue(inspection.abnormalEntries().stream()
                    .anyMatch(e -> e.name().equals("unreadable.json") && e.kind().equals("unreadable")));
            assertTrue(inspection.abnormalEntries().stream()
                    .anyMatch(e -> e.name().equals("orphan.tmp") && e.kind().equals("unexpected-name")));
            assertTrue(inspection.diagnostics().stream()
                    .anyMatch(text -> text.contains("linked") && text.contains("不安全链接")));
            assertTrue(inspection.diagnostics().stream()
                    .anyMatch(text -> text.contains("orphan.tmp") && text.contains("非 JSON")));
            String denial = WorkspaceActivityAccess.diskAdmissionDeniedReason(project);
            assertNotNull(denial);
            assertTrue(denial.contains(goodId + ".json"), denial);
            assertTrue(denial.contains("orphan.tmp"), denial);

            SessionTreeTestSupport.Harness h = harness(project, "s-b04-2");
            WorkspaceRestoreService restore = service(h);
            WorkspaceRestoreService.PendingScan scan = restore.listPendingOverview();
            assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, scan.state());
            assertTrue(scan.records().stream().anyMatch(r -> r.operationId().equals(goodId)
                            && r.sourceStatus().equals("UNCOMMITTED")),
                    "健康记录应可诊断: " + scan);
            assertTrue(scan.unresolvedOperationIds().contains("broken"));
            assertTrue(scan.unresolvedOperationIds().contains("linked"));
            assertTrue(scan.unresolvedOperationIds().contains("unreadable"));
            assertTrue(scan.unresolvedOperationIds().contains("orphan.tmp"));
            assertTrue(scan.unresolvedOperationIds().contains("dir"));
            assertTrue(scan.diagnostics().stream().anyMatch(text -> text.contains("broken")),
                    scan.diagnostics().toString());
            assertTrue(scan.diagnostics().stream().anyMatch(text -> text.contains("orphan.tmp")
                    && text.contains("非 JSON")));
            // 不自动删除任何未知/异常条目、健康记录或备份；项目文件不被改动。
            assertTrue(Files.exists(goodFile));
            assertTrue(Files.exists(pending.resolve("broken.json")));
            assertTrue(Files.isDirectory(dirEntry));
            assertTrue(Files.exists(residual));
            assertTrue(Files.exists(linkedEntry));
            assertTrue(Files.exists(unreadableEntry));
            assertTrue(Files.exists(backupDir));
            assertEquals("A\n", Files.readString(project.resolve("b.txt")));
            assertFalse(Files.readString(residual).isEmpty());
        } finally {
            PendingDirectoryInspector.resetTestHooks();
        }

        // 仅存在非 JSON 残留也必须保守拒绝，CLI 给出诊断，不得悄悄删除或放行。
        Path residueOnly = project("b04-residue-only");
        Path residuePending = Files.createDirectories(pendingDir(residueOnly));
        Path onlyResidue = residuePending.resolve("upload.json.tmp");
        Files.writeString(onlyResidue, "partial", StandardCharsets.UTF_8);
        PendingDirectoryInspector.Inspection residueInspection = inspect(residueOnly);
        assertEquals(PendingDirectoryInspector.DirectoryStatus.ENTRIES_PRESENT,
                residueInspection.status());
        assertFalse(residueInspection.diskAllowed());
        assertTrue(residueInspection.abnormalEntries().stream()
                .anyMatch(e -> e.kind().equals("unexpected-name")));
        assertNotNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(residueOnly));
        SessionTreeTestSupport.Harness resin = harness(residueOnly, "s-b04-residue");
        WorkspaceRestoreService.PendingScan resinScan = service(resin).listPendingOverview();
        assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, resinScan.state());
        assertTrue(resinScan.unresolvedOperationIds().contains("upload.json.tmp"));
        assertTrue(Files.exists(onlyResidue), "不得自动删除非 JSON 残留");
    }

    // B05：逐级属性异常、打开失败、枚举中途失败、关闭失败都不是空目录；已有阻塞不被清除。
    @Test
    void b05AttributeOpenEnumerationAndCloseFailuresAreUnverifiableAndKeepBlocking() throws Exception {
        PendingDirectoryInspector.FileAccess base = realAccess();
        String[] labels = {".simplecli", ".simplecli/session-tree", ".simplecli/session-tree/pending"};

        // 1) 逐级属性读取失败（注入文件访问适配器覆盖真实操作系统同一分支）。
        for (int level = 0; level < 3; level++) {
            Path project = project("b05-attr-" + level);
            Files.createDirectories(pendingDir(project));
            Path levelPath = level == 0 ? project.resolve(".simplecli")
                    : level == 1 ? project.resolve(".simplecli/session-tree") : pendingDir(project);
            PendingDirectoryInspector.testFileAccess = new PendingDirectoryInspector.FileAccess() {
                @Override
                public BasicFileAttributes readAttributes(Path path) throws IOException {
                    if (path.equals(levelPath)) {
                        throw new IOException("attribute read denied by test");
                    }
                    return base.readAttributes(path);
                }

                @Override
                public boolean isSymlinkOrReparse(Path path) {
                    return base.isSymlinkOrReparse(path);
                }

                @Override
                public DirectoryStream<Path> newDirectoryStream(Path path) throws IOException {
                    return base.newDirectoryStream(path);
                }
            };
            try {
                PendingDirectoryInspector.Inspection inspection = inspect(project);
                assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status(),
                        "level=" + level);
                assertFalse(inspection.complete());
                assertTrue(inspection.failureDiagnostic().contains(labels[level]),
                        inspection.failureDiagnostic());
                String denial = WorkspaceActivityAccess.diskAdmissionDeniedReason(project);
                assertNotNull(denial, "属性失败不得当成空目录: level=" + level);
                assertTrue(denial.contains("无法确认"), denial);
                assertEquals(WorkspaceRestoreService.PendingScanState.FAILED,
                        service(harness(project, "s-b05-attr-" + level)).listPendingOverview().state());
            } finally {
                PendingDirectoryInspector.resetTestHooks();
            }
        }

        // 2) 打开待恢复目录失败。
        Path openFailProject = project("b05-open");
        Files.createDirectories(pendingDir(openFailProject));
        PendingDirectoryInspector.testFileAccess = new PendingDirectoryInspector.FileAccess() {
            @Override
            public BasicFileAttributes readAttributes(Path path) throws IOException {
                return base.readAttributes(path);
            }

            @Override
            public boolean isSymlinkOrReparse(Path path) {
                return base.isSymlinkOrReparse(path);
            }

            @Override
            public DirectoryStream<Path> newDirectoryStream(Path path) throws IOException {
                throw new IOException("directory open denied by test");
            }
        };
        try {
            PendingDirectoryInspector.Inspection inspection = inspect(openFailProject);
            assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status());
            assertTrue(inspection.failureDiagnostic().contains("打开待恢复记录目录失败"),
                    inspection.failureDiagnostic());
            assertNotNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(openFailProject));
            assertEquals(WorkspaceRestoreService.PendingScanState.FAILED,
                    service(harness(openFailProject, "s-b05-open")).listPendingOverview().state());
        } finally {
            PendingDirectoryInspector.resetTestHooks();
        }

        // 3) 枚举中途失败（已有健康条目也不能根据部分结果解除保护）。
        Path midProject = project("b05-mid");
        Path midPending = Files.createDirectories(pendingDir(midProject));
        Files.writeString(midPending.resolve("a.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(midPending.resolve("b.json"), "{}", StandardCharsets.UTF_8);
        WorkspaceRestoreService.testPendingEnumerationEntryHook = entry -> {
            // 每次扫描（含后续磁盘判定/CLI 扫描）遇到第二条都失败，模拟持续中途故障。
            if (entry.getFileName().toString().equals("b.json")) {
                throw new DirectoryIteratorException(new IOException("mid enumeration failure by test"));
            }
        };
        try {
            PendingDirectoryInspector.Inspection inspection = inspect(midProject);
            assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status());
            assertFalse(inspection.complete());
            assertTrue(inspection.recordFiles().isEmpty());
            assertTrue(inspection.failureDiagnostic().contains("枚举待恢复记录中途失败"),
                    inspection.failureDiagnostic());
            String denial = WorkspaceActivityAccess.diskAdmissionDeniedReason(midProject);
            assertNotNull(denial);
            assertTrue(denial.contains("无法确认"), denial);
            SessionTreeTestSupport.Harness h = harness(midProject, "s-b05-mid");
            WorkspaceRestoreService.PendingScan scan = service(h).listPendingOverview();
            assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, scan.state());
            assertFalse(scan.diagnostics().isEmpty());
            assertTrue(Files.exists(midPending.resolve("a.json")));
            assertTrue(Files.exists(midPending.resolve("b.json")));
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }

        // 4) 枚举流关闭失败也不能当成功。
        Path closeProject = project("b05-close");
        Path closePending = Files.createDirectories(pendingDir(closeProject));
        Files.writeString(closePending.resolve("a.json"), "{}", StandardCharsets.UTF_8);
        PendingDirectoryInspector.testFileAccess = new PendingDirectoryInspector.FileAccess() {
            @Override
            public BasicFileAttributes readAttributes(Path path) throws IOException {
                return base.readAttributes(path);
            }

            @Override
            public boolean isSymlinkOrReparse(Path path) {
                return base.isSymlinkOrReparse(path);
            }

            @Override
            public DirectoryStream<Path> newDirectoryStream(Path path) {
                return new DirectoryStream<>() {
                    @Override
                    public Iterator<Path> iterator() {
                        return List.of(closePending.resolve("a.json")).iterator();
                    }

                    @Override
                    public void close() throws IOException {
                        throw new IOException("directory close denied by test");
                    }
                };
            }
        };
        try {
            PendingDirectoryInspector.Inspection inspection = inspect(closeProject);
            assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status());
            assertFalse(inspection.complete());
            assertTrue(inspection.failureDiagnostic().contains("close denied by test"),
                    inspection.failureDiagnostic());
            assertNotNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(closeProject));
        } finally {
            PendingDirectoryInspector.resetTestHooks();
        }

        // 5) 复用旧测试钩子：目录列举前故障注入也真实命中新路径。
        Path hookProject = project("b05-hook");
        Files.createDirectories(pendingDir(hookProject));
        WorkspaceRestoreService.testPendingListingFailureHook = () -> new IOException("listing hook denied");
        try {
            PendingDirectoryInspector.Inspection inspection = inspect(hookProject);
            assertEquals(PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE, inspection.status());
            assertTrue(inspection.failureDiagnostic().contains("listing hook denied"),
                    inspection.failureDiagnostic());
            assertNotNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(hookProject));
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }

        // 6) 扫描失败设置阻塞，已有阻塞不被一次空结果清除；修复后重扫才恢复 CLEAN。
        Path blockProject = project("b05-block");
        Files.createDirectories(pendingDir(blockProject));
        SessionTreeTestSupport.Harness h = harness(blockProject, "s-b05-block");
        WorkspaceRestoreService restore = service(h);
        WorkspaceActivity activity = WorkspaceActivity.forRoot(blockProject);
        restore.scanPendingOnStartup(h.agent);
        assertEquals(WorkspaceActivity.ScanState.CLEAN, activity.scanState());
        assertEquals("", activity.pendingBlockReason());
        PendingDirectoryInspector.testFileAccess = new PendingDirectoryInspector.FileAccess() {
            @Override
            public BasicFileAttributes readAttributes(Path path) throws IOException {
                if (path.equals(pendingDir(blockProject))) {
                    throw new IOException("attribute denied after clean scan");
                }
                return base.readAttributes(path);
            }

            @Override
            public boolean isSymlinkOrReparse(Path path) {
                return base.isSymlinkOrReparse(path);
            }

            @Override
            public DirectoryStream<Path> newDirectoryStream(Path path) throws IOException {
                return base.newDirectoryStream(path);
            }
        };
        try {
            restore.scanPendingOnStartup(h.agent);
        } finally {
            PendingDirectoryInspector.resetTestHooks();
        }
        assertEquals(WorkspaceActivity.ScanState.FAILED, activity.scanState());
        assertFalse(activity.pendingBlockReason().isBlank(), "失败不得被当成空目录清除保护");
        assertNotNull(WorkspaceActivityAccess.admissionDeniedReason(blockProject));
        restore.scanPendingOnStartup(h.agent);
        assertEquals(WorkspaceActivity.ScanState.CLEAN, activity.scanState());
        assertEquals("", activity.pendingBlockReason());
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(blockProject));
    }

    // B06（CLI/磁盘）：运行期新增记录让对应项目暂停，另一个根不受影响；完成处理后重扫恢复。
    @Test
    void b06RuntimeNewRecordRescanAndTwoProjectRootsIsolated() throws Exception {
        Path first = project("b06-first");
        Path second = project("b06-second");
        assertEquals(PendingDirectoryInspector.DirectoryStatus.NOT_CREATED, inspect(first).status());
        assertEquals(PendingDirectoryInspector.DirectoryStatus.NOT_CREATED, inspect(second).status());
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(first));
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(second));

        String opId = interruptedPending(first, "s-b06");
        PendingDirectoryInspector.Inspection firstInspection = inspect(first);
        assertEquals(PendingDirectoryInspector.DirectoryStatus.ENTRIES_PRESENT, firstInspection.status());
        assertTrue(firstInspection.recordFiles().stream()
                .anyMatch(path -> path.getFileName().toString().equals(opId + ".json")));
        String firstDenial = WorkspaceActivityAccess.diskAdmissionDeniedReason(first);
        assertNotNull(firstDenial);
        assertTrue(firstDenial.contains(opId + ".json"), firstDenial);
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(second),
                "第二个独立项目根不得被误阻塞");
        assertEquals(PendingDirectoryInspector.DirectoryStatus.NOT_CREATED, inspect(second).status());
        assertFalse(Files.exists(second.resolve(".simplecli")), "只读判断不得为另一个根创建目录");

        SessionTreeTestSupport.Harness firstHarness = harness(first, "s-b06-scan-1");
        WorkspaceRestoreService firstRestore = service(firstHarness);
        firstRestore.scanPendingOnStartup(firstHarness.agent);
        assertEquals(WorkspaceActivity.ScanState.PENDING,
                WorkspaceActivity.forRoot(first).scanState());
        assertFalse(WorkspaceActivity.forRoot(first).pendingBlockReason().isBlank());

        SessionTreeTestSupport.Harness secondHarness = harness(second, "s-b06-scan-2");
        WorkspaceRestoreService secondRestore = service(secondHarness);
        secondRestore.scanPendingOnStartup(secondHarness.agent);
        assertEquals(WorkspaceActivity.ScanState.CLEAN,
                WorkspaceActivity.forRoot(second).scanState());
        assertEquals("", WorkspaceActivity.forRoot(second).pendingBlockReason());

        // 完成处理后重扫：确认撤销清理记录，再扫描恢复 CLEAN。
        SessionTreeTestSupport.Harness undoHarness = harness(first, "s-b06-undo");
        WorkspaceRestoreService undoRestore = service(undoHarness);
        WorkspaceRestoreService.UndoPreview preview = undoRestore.previewUndo(opId);
        assertTrue(preview.allowed(), preview.render());
        WorkspaceRestoreService.ApplyResult undo = undoRestore.recoverPendingWithUndo(
                undoHarness.agent, opId, preview.confirmation());
        assertTrue(undo.success(), undo.message());
        assertTrue(Files.readString(first.resolve("b.txt")).equals("B\n"));
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(first));
        assertEquals(PendingDirectoryInspector.DirectoryStatus.EMPTY, inspect(first).status());

        undoRestore.scanPendingOnStartup(undoHarness.agent);
        assertEquals(WorkspaceActivity.ScanState.CLEAN,
                WorkspaceActivity.forRoot(first).scanState());
        assertEquals("", WorkspaceActivity.forRoot(first).pendingBlockReason());
        secondRestore.scanPendingOnStartup(secondHarness.agent);
        assertEquals(WorkspaceActivity.ScanState.CLEAN,
                WorkspaceActivity.forRoot(second).scanState());
        assertNull(WorkspaceActivityAccess.diskAdmissionDeniedReason(second));
    }
}
