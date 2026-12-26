package com.simplecli.snapshot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.simplecli.history.SessionTreeIndex;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工作区恢复可靠性改造 R01–R04、R07、R09、R10、R14 的服务层验收。 */
class WorkspaceRecoveryHardeningTest {
    private static final ObjectMapper JSON = new ObjectMapper();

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

    private WorkspaceRestoreService service(SessionTreeTestSupport.Harness h) {
        return new WorkspaceRestoreService(h.project, h.snapshotService,
                tempDir.resolve("private"), 1500, 800);
    }

    private Path project(String name) throws IOException {
        return Files.createDirectories(tempDir.resolve(name));
    }

    private static Path pendingFile(Path project, String opId) {
        return project.resolve(".simplecli/session-tree/pending").resolve(opId + ".json");
    }

    /**
     * 用真实 apply + 故障注入制造一条中断后的待恢复记录（UNCOMMITTED）。
     * twoChanges=true 时涉及 b.txt 与新增 c.txt，False 时只涉及 b.txt。
     */
    private String interruptedPending(Path project, String sessionId, boolean twoChanges) throws Exception {
        Files.writeString(project.resolve("b.txt"), "base\n", StandardCharsets.UTF_8);
        SessionTreeTestSupport.Harness h = harness(project, sessionId);
        h.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = h.lastNode;
        if (twoChanges) {
            h.writeTwoTurn("B", "b.txt", "B\n", "c.txt", "B-c\n");
        } else {
            h.writeTurn("B", "b.txt", "B\n");
        }
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        AtomicReference<String> opId = new AtomicReference<>();
        AtomicInteger appliedCount = new AtomicInteger();
        WorkspaceRestoreService.testAfterFileAppliedHook = (op, path) -> {
            opId.set(op);
            int target = twoChanges ? 2 : 1;
            if (appliedCount.incrementAndGet() == target) {
                throw new WorkspaceRestoreService.SimulatedCrash("interrupt after applied file");
            }
        };
        try {
            assertThrows(WorkspaceRestoreService.SimulatedCrash.class, () -> restore.apply(h.agent, plan));
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertNotNull(opId.get());
        assertTrue(Files.exists(pendingFile(project, opId.get())));
        return opId.get();
    }

    private static ObjectNode readJson(Path file) throws IOException {
        return (ObjectNode) JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
    }

    private static void writeJson(Path file, ObjectNode node) throws IOException {
        Files.writeString(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node),
                StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static String backupDirOf(Path pendingFile) throws IOException {
        return readJson(pendingFile).path("privateBackupDir").asText("");
    }

    // R01：目录不存在/空目录 CLEAN，有效未决记录 PENDING。
    @Test
    void r01ScanDistinguishesAbsentEmptyAndValidPending() throws Exception {
        Path absent = project("r01-absent");
        SessionTreeTestSupport.Harness hAbsent = harness(absent, "s-r01-absent");
        WorkspaceRestoreService rAbsent = service(hAbsent);
        assertEquals(WorkspaceRestoreService.PendingScanState.CLEAN,
                rAbsent.listPendingOverview().state());
        assertFalse(Files.exists(absent.resolve(".simplecli")));

        Path empty = project("r01-empty");
        Files.createDirectories(empty.resolve(".simplecli/session-tree/pending"));
        SessionTreeTestSupport.Harness hEmpty = harness(empty, "s-r01-empty");
        WorkspaceRestoreService rEmpty = service(hEmpty);
        assertEquals(WorkspaceRestoreService.PendingScanState.CLEAN,
                rEmpty.listPendingOverview().state());

        Path pending = project("r01-pending");
        String opId = interruptedPending(pending, "s-r01-pending", false);
        SessionTreeTestSupport.Harness hPending = harness(pending, "s-r01-pending-2");
        WorkspaceRestoreService rPending = service(hPending);
        WorkspaceRestoreService.PendingScan scan = rPending.listPendingOverview();
        assertEquals(WorkspaceRestoreService.PendingScanState.PENDING, scan.state());
        assertTrue(scan.pendingOperationIds().contains(opId));
        assertTrue(scan.unresolvedOperationIds().isEmpty());
    }

    // R02：枚举前拒绝、枚举中途失败、父目录类型不符均为 FAILED，保留/设置保护。
    @Test
    void r02ScanFailuresNeverClearProtection() throws Exception {
        Path project = project("r02");
        SessionTreeTestSupport.Harness h = harness(project, "s-r02");
        WorkspaceRestoreService restore = service(h);
        WorkspaceActivity activity = WorkspaceActivity.forRoot(project);

        restore.scanPendingOnStartup(h.agent);
        assertEquals(WorkspaceActivity.ScanState.CLEAN, activity.scanState());
        assertEquals("", activity.pendingBlockReason());

        // 枚举前拒绝访问：即使之前为 CLEAN 也要主动设置阻塞。
        WorkspaceRestoreService.testPendingListingFailureHook = () -> new IOException("denied by test");
        try {
            WorkspaceRestoreService.ScanResult result = restore.scanPendingOnStartup(h.agent);
            assertFalse(result.hasPending());
            assertTrue(result.output().contains("无法读取") || result.output().contains("扫描不完整"),
                    result.output());
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertEquals(WorkspaceActivity.ScanState.FAILED, activity.scanState());
        assertFalse(activity.pendingBlockReason().isBlank());
        assertFalse(activity.taskAdmissionDeniedReason().isBlank());

        // 父目录类型不符（session-tree 是普通文件）。
        Path badParent = project("r02-parent");
        Files.createDirectories(badParent.resolve(".simplecli"));
        Files.writeString(badParent.resolve(".simplecli/session-tree"), "not a directory\n");
        SessionTreeTestSupport.Harness hParent = harness(badParent, "s-r02-parent");
        WorkspaceRestoreService.PendingScan parentScan = service(hParent).listPendingOverview();
        assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, parentScan.state());
        assertFalse(parentScan.diagnostics().isEmpty());

        // 枚举一半抛 DirectoryIteratorException。
        Path mid = project("r02-mid");
        Path midPendingDir = Files.createDirectories(mid.resolve(".simplecli/session-tree/pending"));
        Files.writeString(midPendingDir.resolve("a.json"), "{}");
        Files.writeString(midPendingDir.resolve("b.json"), "{}");
        SessionTreeTestSupport.Harness hMid = harness(mid, "s-r02-mid");
        AtomicInteger seen = new AtomicInteger();
        WorkspaceRestoreService.testPendingEnumerationEntryHook = entry -> {
            if (seen.incrementAndGet() == 2) {
                throw new DirectoryIteratorException(new IOException("mid enumeration failure"));
            }
        };
        WorkspaceRestoreService.PendingScan midScan;
        try {
            midScan = service(hMid).listPendingOverview();
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, midScan.state());
        assertFalse(midScan.diagnostics().isEmpty());

        // 已存在的保护不能被一次空结果覆盖：有效记录 -> PENDING 阻塞，随后枚举失败仍保持阻塞。
        Path protectedProject = project("r02-protected");
        String opId = interruptedPending(protectedProject, "s-r02-protected", false);
        SessionTreeTestSupport.Harness hProtected = harness(protectedProject, "s-r02-protected-2");
        WorkspaceRestoreService restoreProtected = service(hProtected);
        WorkspaceActivity protectedActivity = WorkspaceActivity.forRoot(protectedProject);
        restoreProtected.scanPendingOnStartup(hProtected.agent);
        assertEquals(WorkspaceActivity.ScanState.PENDING, protectedActivity.scanState());
        String reasonBefore = protectedActivity.pendingBlockReason();
        assertFalse(reasonBefore.isBlank());
        WorkspaceRestoreService.testPendingListingFailureHook = () -> new IOException("denied again");
        try {
            restoreProtected.scanPendingOnStartup(hProtected.agent);
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertEquals(WorkspaceActivity.ScanState.FAILED, protectedActivity.scanState());
        assertFalse(protectedActivity.pendingBlockReason().isBlank());
        assertTrue(Files.exists(pendingFile(protectedProject, opId)));
    }

    // R03：损坏 JSON、未知版本、错误项目、ID 不符、有效与损坏混合。
    @Test
    void r03MixedCorruptRecordsKeepHealthyEntriesAndEvidence() throws Exception {
        Path project = project("r03");
        String goodId = interruptedPending(project, "s-r03", false);
        Path goodFile = pendingFile(project, goodId);
        String backupDir = backupDirOf(goodFile);
        ObjectNode goodJson = readJson(goodFile);
        Path pendingDir = goodFile.getParent();

        Files.writeString(pendingDir.resolve("corrupt-record.json"), "{not valid json", StandardCharsets.UTF_8);

        ObjectNode schemaBad = goodJson.deepCopy();
        schemaBad.put("operationId", "schema-bad");
        schemaBad.put("schema", "session-tree-workspace-restore-v99");
        writeJson(pendingDir.resolve("schema-bad.json"), schemaBad);

        ObjectNode wrongProject = goodJson.deepCopy();
        wrongProject.put("operationId", "wrong-project");
        wrongProject.put("projectRoot", tempDir.resolve("another-project").toString());
        writeJson(pendingDir.resolve("wrong-project.json"), wrongProject);

        ObjectNode idMismatch = goodJson.deepCopy();
        idMismatch.put("operationId", "different-id");
        writeJson(pendingDir.resolve("id-mismatch.json"), idMismatch);

        SessionTreeTestSupport.Harness h = harness(project, "s-r03-2");
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestoreService.PendingScan scan = restore.listPendingOverview();
        assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, scan.state());
        assertTrue(scan.records().stream().anyMatch(r -> r.operationId().equals(goodId)
                && r.sourceStatus().equals("UNCOMMITTED")), scan.toString());
        assertTrue(scan.unresolvedOperationIds().contains("corrupt-record"));
        assertTrue(scan.unresolvedOperationIds().contains("schema-bad"));
        assertTrue(scan.unresolvedOperationIds().contains("wrong-project"));
        assertTrue(scan.unresolvedOperationIds().contains("id-mismatch"));

        WorkspaceRestoreService.ScanResult startup = restore.scanPendingOnStartup(h.agent);
        assertEquals(WorkspaceActivity.ScanState.FAILED,
                WorkspaceActivity.forRoot(project).scanState());
        assertFalse(startup.unresolvedOperationIds().isEmpty());
        // 健康条目仍可只读查看，且不显示记录正文。
        String inspect = restore.inspectPendingRecord(goodId);
        assertTrue(inspect.contains("b.txt"), inspect);
        assertTrue(inspect.contains("UNCOMMITTED"), inspect);
        assertFalse(inspect.contains("\"changes\""));
        String corruptInspect = restore.inspectPendingRecord("corrupt-record");
        assertTrue(corruptInspect.startsWith("❌"), corruptInspect);
        // 扫描不损坏/清理任何记录与备份。
        assertTrue(Files.exists(pendingDir.resolve("corrupt-record.json")));
        assertTrue(Files.exists(pendingDir.resolve("schema-bad.json")));
        assertTrue(Files.exists(pendingDir.resolve("wrong-project.json")));
        assertTrue(Files.exists(pendingDir.resolve("id-mismatch.json")));
        assertTrue(Files.exists(Path.of(backupDir)), backupDir);
        assertEquals("A\n", Files.readString(project.resolve("b.txt")));
    }

    // R04：来源日志不可读、提交结果不确定、备份缺失 -> 撤销拒绝，文件和节点不变。
    @Test
    void r04UnknownSourceAndMissingBackupBlockUndo() throws Exception {
        // 来源日志缺失（不可读）。
        Path p1 = project("r04-log");
        String op1 = interruptedPending(p1, "s-r04-log", false);
        Files.delete(tempDir.resolve("history").resolve("raw").resolve("s-r04-log.jsonl"));
        assertUndoBlocked(p1, op1, "s-r04-log-2", "UNKNOWN");

        // 提交结果不确定（记录状态 commit_uncertain）。
        Path p2 = project("r04-commit-uncertain");
        String op2 = interruptedPending(p2, "s-r04-uncertain", false);
        Path file2 = pendingFile(p2, op2);
        ObjectNode node2 = readJson(file2);
        node2.put("status", "commit_uncertain");
        writeJson(file2, node2);
        assertUndoBlocked(p2, op2, "s-r04-uncertain-2", "不确定");

        // 备份缺失。
        Path p3 = project("r04-backup");
        String op3 = interruptedPending(p3, "s-r04-backup", false);
        deleteRecursively(Path.of(backupDirOf(pendingFile(p3, op3))));
        assertUndoBlocked(p3, op3, "s-r04-backup-2", "备份不可用");
    }

    private void assertUndoBlocked(Path project, String opId, String newSession, String expected)
            throws Exception {
        SessionTreeTestSupport.Harness h = harness(project, newSession);
        WorkspaceRestoreService restore = service(h);
        SessionTreeIndex.NodeRef selectedBefore = h.index().selectedRef();
        byte[] diskBefore = Files.readAllBytes(project.resolve("b.txt"));
        WorkspaceRestoreService.UndoPreview preview = restore.previewUndo(opId);
        assertFalse(preview.allowed(), preview.render());
        assertTrue(preview.blockReason().contains(expected), preview.blockReason());
        WorkspaceRestoreService.ApplyResult result =
                restore.recoverPendingWithUndo(h.agent, opId, true);
        assertFalse(result.success(), result.message());
        assertEquals("A\n", new String(diskBefore, StandardCharsets.UTF_8));
        assertTrue(java.util.Arrays.equals(diskBefore, Files.readAllBytes(project.resolve("b.txt"))));
        assertEquals(selectedBefore, h.index().selectedRef());
        assertTrue(Files.exists(pendingFile(project, opId)));
    }

    // R07：预览后文件或记录变化 -> 锁内复验过期，不应用旧确认。
    @Test
    void r07StalePreviewRejectedWhenFileOrRecordChanges() throws Exception {
        Path p1 = project("r07-file");
        String op1 = interruptedPending(p1, "s-r07-file", false);
        SessionTreeTestSupport.Harness h1 = harness(p1, "s-r07-file-2");
        WorkspaceRestoreService restore1 = service(h1);
        WorkspaceRestoreService.UndoPreview preview1 = restore1.previewUndo(op1);
        assertTrue(preview1.allowed(), preview1.render());
        Files.writeString(p1.resolve("b.txt"), "user modified after preview\n", StandardCharsets.UTF_8);
        WorkspaceRestoreService.ApplyResult stale1 = restore1.recoverPendingWithUndo(
                h1.agent, op1, preview1.confirmation());
        assertFalse(stale1.success(), stale1.message());
        assertTrue(stale1.message().contains("预览已过期"), stale1.message());
        assertEquals("user modified after preview\n", Files.readString(p1.resolve("b.txt")));
        assertTrue(Files.exists(pendingFile(p1, op1)));

        Path p2 = project("r07-record");
        String op2 = interruptedPending(p2, "s-r07-record", false);
        SessionTreeTestSupport.Harness h2 = harness(p2, "s-r07-record-2");
        WorkspaceRestoreService restore2 = service(h2);
        WorkspaceRestoreService.UndoPreview preview2 = restore2.previewUndo(op2);
        assertTrue(preview2.allowed(), preview2.render());
        ObjectNode node = readJson(pendingFile(p2, op2));
        node.put("reason", "changed by another instance");
        writeJson(pendingFile(p2, op2), node);
        WorkspaceRestoreService.ApplyResult stale2 = restore2.recoverPendingWithUndo(
                h2.agent, op2, preview2.confirmation());
        assertFalse(stale2.success(), stale2.message());
        assertTrue(stale2.message().contains("预览已过期"), stale2.message());
        assertEquals("A\n", Files.readString(p2.resolve("b.txt")));
        assertTrue(Files.exists(pendingFile(p2, op2)));
    }

    // R09：已提交/已中止只做幂等清理；状态与磁盘不符时保留证据，不反向撤销。
    @Test
    void r09CommittedAbortedAndMismatchSettlementRules() throws Exception {
        // 已提交：清理记录与备份，不反向改文件；已知操作重复请求幂等。
        Path committed = project("r09-committed");
        Files.writeString(committed.resolve("b.txt"), "base\n");
        SessionTreeTestSupport.Harness hc = harness(committed, "s-r09-committed");
        hc.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = hc.lastNode;
        hc.writeTurn("B", "b.txt", "B\n");
        WorkspaceRestoreService rc = service(hc);
        WorkspaceRestorePlanner.Plan planC = rc.preview(hc.index(), a);
        assertTrue(planC.executable(), planC.previewText());
        AtomicReference<String> opCommitted = new AtomicReference<>();
        WorkspaceRestoreService.testAfterCommitHook = op -> {
            opCommitted.set(op);
            throw new WorkspaceRestoreService.SimulatedCrash("crash after commit");
        };
        assertThrows(WorkspaceRestoreService.SimulatedCrash.class, () -> rc.apply(hc.agent, planC));
        WorkspaceRestoreService.resetTestHooks();
        String committedId = opCommitted.get();
        String committedBackup = backupDirOf(pendingFile(committed, committedId));
        SessionTreeTestSupport.Harness hc2 = harness(committed, "s-r09-committed-2");
        WorkspaceRestoreService rc2 = service(hc2);
        WorkspaceRestoreService.ScanResult scanC = rc2.scanPendingOnStartup(hc2.agent);
        assertTrue(scanC.output().contains("已提交"), scanC.output());
        assertFalse(Files.exists(pendingFile(committed, committedId)));
        assertFalse(Files.exists(Path.of(committedBackup)));
        assertEquals("A\n", Files.readString(committed.resolve("b.txt")));
        WorkspaceRestoreService.ApplyResult repeatUndo =
                rc2.recoverPendingWithUndo(hc2.agent, committedId, true);
        assertTrue(repeatUndo.success(), repeatUndo.message());
        assertEquals("A\n", Files.readString(committed.resolve("b.txt")));

        // 已提交但磁盘被改动：保留证据并拒绝自动撤销。
        Path mismatch = project("r09-mismatch");
        Files.writeString(mismatch.resolve("b.txt"), "base\n");
        SessionTreeTestSupport.Harness hm = harness(mismatch, "s-r09-mismatch");
        hm.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef am = hm.lastNode;
        hm.writeTurn("B", "b.txt", "B\n");
        WorkspaceRestoreService rm = service(hm);
        WorkspaceRestorePlanner.Plan planM = rm.preview(hm.index(), am);
        AtomicReference<String> opMismatch = new AtomicReference<>();
        WorkspaceRestoreService.testAfterCommitHook = op -> {
            opMismatch.set(op);
            throw new WorkspaceRestoreService.SimulatedCrash("crash after commit");
        };
        assertThrows(WorkspaceRestoreService.SimulatedCrash.class, () -> rm.apply(hm.agent, planM));
        WorkspaceRestoreService.resetTestHooks();
        String mismatchId = opMismatch.get();
        Files.writeString(mismatch.resolve("b.txt"), "tampered after commit\n", StandardCharsets.UTF_8);
        SessionTreeTestSupport.Harness hm2 = harness(mismatch, "s-r09-mismatch-2");
        WorkspaceRestoreService rm2 = service(hm2);
        WorkspaceRestoreService.PendingScan mismatchScan = rm2.listPendingOverview();
        assertEquals(WorkspaceRestoreService.PendingScanState.FAILED, mismatchScan.state());
        assertTrue(mismatchScan.unresolvedOperationIds().contains(mismatchId));
        WorkspaceRestoreService.ApplyResult refused =
                rm2.recoverPendingWithUndo(hm2.agent, mismatchId, true);
        assertFalse(refused.success(), refused.message());
        assertTrue(refused.message().contains("不一致"), refused.message());
        assertEquals("tampered after commit\n", Files.readString(mismatch.resolve("b.txt")));
        assertTrue(Files.exists(pendingFile(mismatch, mismatchId)));

        // 已中止且磁盘符合原状：启动扫描只做幂等清理。
        Path aborted = project("r09-aborted");
        String abortId = interruptedPending(aborted, "s-r09-aborted", false);
        com.simplecli.history.ConversationLedger sourceLedger = com.simplecli.history.ConversationLedger.open(
                tempDir.resolve("history"), "s-r09-aborted");
        assertEquals(com.simplecli.history.TreeSession.OperationLookup.FOUND,
                new com.simplecli.history.TreeSession(sourceLedger, aborted)
                        .appendWorkspaceRestoreAborted(abortId, "test abort"));
        // 中断后磁盘为 after(A)，中止清理要求磁盘等于 before(B)。
        Files.writeString(aborted.resolve("b.txt"), "B\n", StandardCharsets.UTF_8);
        String abortedBackup = backupDirOf(pendingFile(aborted, abortId));
        SessionTreeTestSupport.Harness ha = harness(aborted, "s-r09-aborted-2");
        WorkspaceRestoreService ra = service(ha);
        WorkspaceRestoreService.ScanResult scanA = ra.scanPendingOnStartup(ha.agent);
        assertTrue(scanA.output().contains("已中止"), scanA.output());
        assertFalse(Files.exists(pendingFile(aborted, abortId)));
        assertFalse(Files.exists(Path.of(abortedBackup)));
        assertEquals("B\n", Files.readString(aborted.resolve("b.txt")));
    }

    // R10：两条待处理记录，先处理一条仍阻塞；失败修复重扫，全部确认后才放行。
    @Test
    void r10TwoPendingRecordsStayBlockedUntilAllSettled() throws Exception {
        Path project = project("r10");
        String op1 = interruptedPending(project, "s-r10", false);
        Path file1 = pendingFile(project, op1);
        ObjectNode first = readJson(file1);
        String op2 = "op-second";
        ObjectNode second = first.deepCopy();
        second.put("operationId", op2);
        Path backup1 = Path.of(backupDirOf(file1));
        Path backup2 = backup1.resolveSibling("backup-" + op2);
        copyDir(backup1, backup2);
        second.put("privateBackupDir", backup2.toString());
        second.put("createdAtMillis", second.path("createdAtMillis").asLong() + 1);
        writeJson(file1.getParent().resolve(op2 + ".json"), second);

        SessionTreeTestSupport.Harness h = harness(project, "s-r10-2");
        WorkspaceRestoreService restore = service(h);
        WorkspaceActivity activity = WorkspaceActivity.forRoot(project);
        restore.scanPendingOnStartup(h.agent);
        assertEquals(WorkspaceActivity.ScanState.PENDING, activity.scanState());
        assertFalse(activity.pendingBlockReason().isBlank());

        WorkspaceRestoreService.UndoPreview preview1 = restore.previewUndo(op1);
        assertTrue(preview1.allowed(), preview1.render());
        WorkspaceRestoreService.ApplyResult undo1 =
                restore.recoverPendingWithUndo(h.agent, op1, preview1.confirmation());
        assertTrue(undo1.success(), undo1.message());
        assertEquals("B\n", Files.readString(project.resolve("b.txt")));
        assertFalse(Files.exists(file1));
        assertTrue(Files.exists(file1.getParent().resolve(op2 + ".json")));
        assertEquals(WorkspaceRestoreService.PendingScanState.PENDING,
                restore.listPendingOverview().state());
        assertFalse(activity.pendingBlockReason().isBlank(),
                "第一条结束后仍有第二条待处理，必须继续阻塞");

        // 第二条损坏 -> FAILED 阻塞；修复后 rescan 变回 PENDING；确认处理后才 CLEAN。
        Path file2 = file1.getParent().resolve(op2 + ".json");
        byte[] validSecond = Files.readAllBytes(file2);
        Files.writeString(file2, "{broken", StandardCharsets.UTF_8);
        restore.scanPendingOnStartup(h.agent);
        assertEquals(WorkspaceActivity.ScanState.FAILED, activity.scanState());
        assertFalse(activity.pendingBlockReason().isBlank());

        Files.write(file2, validSecond);
        restore.scanPendingOnStartup(h.agent);
        assertEquals(WorkspaceActivity.ScanState.PENDING, activity.scanState());
        assertFalse(activity.pendingBlockReason().isBlank());

        WorkspaceRestoreService.UndoPreview preview2 = restore.previewUndo(op2);
        assertTrue(preview2.allowed(), preview2.render());
        WorkspaceRestoreService.ApplyResult undo2 =
                restore.recoverPendingWithUndo(h.agent, op2, preview2.confirmation());
        assertTrue(undo2.success(), undo2.message());
        assertFalse(Files.exists(file2));
        assertEquals("", activity.pendingBlockReason());
        assertEquals(WorkspaceActivity.ScanState.CLEAN, activity.scanState());
        assertNull(WorkspaceActivityAccess.admissionDeniedReason(project));
    }

    // R14：补偿途中再次中断、第三方改写、清理失败都保留证据；重启幂等且不覆盖。
    @Test
    void r14UndoInterruptExternalRewriteAndCleanupFailurePreserveEvidence() throws Exception {
        // 补偿途中再次中断：第一次恢复一个文件后崩溃；新会话继续，不重复改已复原文件。
        Path interrupted = project("r14-undo-crash");
        String undoOp = interruptedPending(interrupted, "s-r14-crash", true);
        SessionTreeTestSupport.Harness h = harness(interrupted, "s-r14-crash-2");
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestoreService.UndoPreview preview = restore.previewUndo(undoOp);
        assertTrue(preview.allowed(), preview.render());
        AtomicInteger hooks = new AtomicInteger();
        WorkspaceRestoreService.testBeforeUndoFileHook = path -> {
            if (hooks.incrementAndGet() == 2) {
                throw new WorkspaceRestoreService.SimulatedCrash("interrupt during undo");
            }
        };
        try {
            assertThrows(WorkspaceRestoreService.SimulatedCrash.class,
                    () -> restore.recoverPendingWithUndo(h.agent, undoOp, preview.confirmation()));
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertTrue(Files.exists(pendingFile(interrupted, undoOp)));
        assertEquals("B-c\n", Files.readString(interrupted.resolve("c.txt")), "先撤销的路径应已恢复原字节");
        assertEquals("A\n", Files.readString(interrupted.resolve("b.txt")), "后一个路径仍为中断后的值");

        SessionTreeTestSupport.Harness h2 = harness(interrupted, "s-r14-crash-3");
        WorkspaceRestoreService restore2 = service(h2);
        WorkspaceRestoreService.UndoPreview preview2 = restore2.previewUndo(undoOp);
        assertTrue(preview2.allowed(), preview2.render());
        assertTrue(preview2.render().contains("跳过") || preview2.render().contains("已符合原状"),
                preview2.render());
        WorkspaceRestoreService.ApplyResult resumed =
                restore2.recoverPendingWithUndo(h2.agent, undoOp, preview2.confirmation());
        assertTrue(resumed.success(), resumed.message());
        assertEquals("B\n", Files.readString(interrupted.resolve("b.txt")));
        assertEquals("B-c\n", Files.readString(interrupted.resolve("c.txt")));
        assertFalse(Files.exists(pendingFile(interrupted, undoOp)));

        // 第三方改写：撤销拒绝覆盖外部内容。
        Path external = project("r14-external");
        String extOp = interruptedPending(external, "s-r14-external", false);
        Files.writeString(external.resolve("b.txt"), "third-party edit\n", StandardCharsets.UTF_8);
        SessionTreeTestSupport.Harness he = harness(external, "s-r14-external-2");
        WorkspaceRestoreService restoreE = service(he);
        WorkspaceRestoreService.UndoPreview previewE = restoreE.previewUndo(extOp);
        assertFalse(previewE.allowed(), previewE.render());
        assertTrue(previewE.render().contains("存在外部修改"), previewE.render());
        WorkspaceRestoreService.ApplyResult undoE =
                restoreE.recoverPendingWithUndo(he.agent, extOp, true);
        assertFalse(undoE.success(), undoE.message());
        assertEquals("third-party edit\n", Files.readString(external.resolve("b.txt")));
        assertTrue(Files.exists(pendingFile(external, extOp)));

        // 清理失败：记录与备份保留，错误可诊断；故障消除后重扫可收尾。
        Path cleanupProject = project("r14-cleanup");
        Files.writeString(cleanupProject.resolve("b.txt"), "base\n");
        SessionTreeTestSupport.Harness hClean = harness(cleanupProject, "s-r14-cleanup");
        hClean.writeTurn("A", "b.txt", "A\n");
        SessionTreeIndex.NodeRef a = hClean.lastNode;
        hClean.writeTurn("B", "b.txt", "B\n");
        WorkspaceRestoreService restoreClean = service(hClean);
        WorkspaceRestorePlanner.Plan plan = restoreClean.preview(hClean.index(), a);
        AtomicReference<String> opClean = new AtomicReference<>();
        WorkspaceRestoreService.testAfterCommitHook = op -> {
            opClean.set(op);
            throw new WorkspaceRestoreService.SimulatedCrash("crash after commit");
        };
        assertThrows(WorkspaceRestoreService.SimulatedCrash.class,
                () -> restoreClean.apply(hClean.agent, plan));
        WorkspaceRestoreService.resetTestHooks();
        Path cleanFile = pendingFile(cleanupProject, opClean.get());
        String cleanBackup = backupDirOf(cleanFile);
        SessionTreeTestSupport.Harness hClean2 = harness(cleanupProject, "s-r14-cleanup-2");
        WorkspaceRestoreService restoreClean2 = service(hClean2);
        WorkspaceRestoreService.testCleanupPendingFailureHook = () -> new IOException("delete locked");
        WorkspaceRestoreService.ScanResult failedCleanup;
        try {
            failedCleanup = restoreClean2.scanPendingOnStartup(hClean2.agent);
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertTrue(failedCleanup.output().contains("清理待恢复记录失败"), failedCleanup.output());
        assertTrue(Files.exists(cleanFile));
        assertTrue(Files.exists(Path.of(cleanBackup)));
        assertEquals(WorkspaceActivity.ScanState.PENDING,
                WorkspaceActivity.forRoot(cleanupProject).scanState());

        WorkspaceRestoreService.ScanResult retried = restoreClean2.scanPendingOnStartup(hClean2.agent);
        assertTrue(retried.output().contains("已提交") || retried.output().contains("清理"), retried.output());
        assertFalse(Files.exists(cleanFile));
        assertFalse(Files.exists(Path.of(cleanBackup)));
        assertEquals("", WorkspaceActivity.forRoot(cleanupProject).pendingBlockReason());
        assertEquals("A\n", Files.readString(cleanupProject.resolve("b.txt")));
    }

    private static void copyDir(Path source, Path target) throws IOException {
        try (var walk = Files.walk(source)) {
            for (Path path : walk.toList()) {
                Path dest = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
