package com.simplecli.snapshot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.agent.Agent;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.history.TreeSession;
import com.simplecli.snapshot.SideGitManager.SnapshotEntry;
import com.simplecli.snapshot.SideGitManager.SnapshotTree;
import com.simplecli.tool.WriteCoordinator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 会话树联动文件恢复服务。
 *
 * <p>安全边界：
 * - 预览完全只读，不写项目文件；确认绑定计划指纹。
 * - 执行时先原子进入恢复状态阻止新轮次，等待异步快照和运行中轮次退出，
 *   再取得严格跨进程工作区独占锁（不降级），锁内重新计算计划并核对指纹。
 * - 实际写入前保存 PRE_RESTORE 快照、私有备份和严格 started 事件及待恢复记录；
 *   只操作计划列明的普通文件，逐文件再次核验，失败按反向顺序只补偿仍等于本次
 *   写入结果的路径，不覆盖用户的后续手工修改。
 * - 提交结果不明时绝不自动补偿，保留待恢复记录和备份，阻止后续冲突性操作。
 */
public final class WorkspaceRestoreService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JOURNAL_SCHEMA = "session-tree-workspace-restore-v1";
    private static final String ACTIVE_STATUSES = "prepared,started,applying,commit_uncertain,compensation_incomplete,start_uncertain";

    /** 仅测试使用的故障/崩溃注入点；生产始终为 null。 */
    static volatile java.util.function.BiConsumer<String, String> testBeforeFileApplyHook;
    static volatile java.util.function.BiConsumer<String, String> testAfterFileAppliedHook;
    static volatile java.util.function.Consumer<String> testBeforeCheckpointHook;
    static volatile java.util.function.Consumer<String> testAfterCommitHook;
    static volatile boolean testSkipCompensation;
    static final class SimulatedCrash extends Error {
        SimulatedCrash(String message) {
            super(message);
        }
    }

    static void resetTestHooks() {
        testBeforeFileApplyHook = null;
        testAfterFileAppliedHook = null;
        testBeforeCheckpointHook = null;
        testAfterCommitHook = null;
        testSkipCompensation = false;
    }

    public record ApplyResult(boolean success, boolean uncertain, boolean compensated, String message) {
        static ApplyResult ok(String message) {
            return new ApplyResult(true, false, false, message);
        }

        static ApplyResult failure(String message) {
            return new ApplyResult(false, false, false, message);
        }

        static ApplyResult uncertain(String message) {
            return new ApplyResult(false, true, false, message);
        }

        static ApplyResult compensated(String message) {
            return new ApplyResult(false, false, true, message);
        }
    }

    public record ScanResult(String output, List<String> pendingOperationIds, List<String> unresolvedOperationIds) {
        public boolean hasPending() {
            return !pendingOperationIds.isEmpty();
        }
    }

    private final Path projectRoot;
    private final SnapshotService snapshotService;
    private final SideGitManager manager;
    private final SnapshotConfig config;
    private final Path privateRoot;
    private final Path pendingDir;
    private final Path backupRoot;
    private final long lockTimeoutMillis;
    private final long idleTimeoutMillis;

    public static WorkspaceRestoreService forAgent(Agent agent) {
        if (agent == null) {
            throw new IllegalArgumentException("缺少 Agent");
        }
        SnapshotService snapshotService = agent.getToolRegistry().getSnapshotService();
        Path root = Path.of(agent.getToolRegistry().getProjectPath());
        Path privateRoot = Path.of(System.getProperty("simplecli.sessionTree.dir",
                Path.of(System.getProperty("user.home"), ".simplecli", "session-tree").toString()));
        return new WorkspaceRestoreService(root, snapshotService, privateRoot,
                propertyLong("simplecli.restore.lock.timeout.ms", 5000L),
                propertyLong("simplecli.restore.idle.timeout.ms", 3000L));
    }

    public WorkspaceRestoreService(Path projectRoot, SnapshotService snapshotService, Path privateRoot) {
        this(projectRoot, snapshotService, privateRoot,
                propertyLong("simplecli.restore.lock.timeout.ms", 5000L),
                propertyLong("simplecli.restore.idle.timeout.ms", 3000L));
    }

    public WorkspaceRestoreService(Path projectRoot, SnapshotService snapshotService, Path privateRoot,
                                   long lockTimeoutMillis, long idleTimeoutMillis) {
        if (snapshotService == null || snapshotService.manager() == null) {
            throw new IllegalArgumentException("缺少快照服务");
        }
        Path rootPath = projectRoot == null ? snapshotService.manager().projectRoot() : projectRoot;
        this.projectRoot = Path.of(normalizedRoot(rootPath));
        this.snapshotService = snapshotService;
        this.manager = snapshotService.manager();
        this.config = manager.config();
        this.privateRoot = (privateRoot == null
                ? Path.of(System.getProperty("user.home"), ".simplecli", "session-tree") : privateRoot)
                .toAbsolutePath().normalize();
        this.pendingDir = this.projectRoot.resolve(".simplecli").resolve("session-tree").resolve("pending");
        this.backupRoot = this.privateRoot.resolve("backups")
                .resolve(sha256Text(lockKeyString(this.projectRoot)));
        this.lockTimeoutMillis = Math.max(1L, lockTimeoutMillis);
        this.idleTimeoutMillis = Math.max(0L, idleTimeoutMillis);
    }

    public WorkspaceRestorePlanner.Plan preview(SessionTreeIndex index, SessionTreeIndex.NodeRef targetRef)
            throws IOException {
        if (index == null) {
            throw new IOException("缺少会话树索引");
        }
        WorkspaceRestorePlanner planner = new WorkspaceRestorePlanner(projectRoot, manager);
        return planner.plan(index, targetRef, UUID.randomUUID().toString());
    }

    public ApplyResult apply(Agent agent, WorkspaceRestorePlanner.Plan plan) throws IOException {
        if (agent == null || plan == null) {
            return ApplyResult.failure("缺少恢复计划或 Agent");
        }
        if (!plan.executable()) {
            return ApplyResult.failure("恢复计划不可执行: "
                    + (plan.fatalError().isBlank() ? String.join("; ", plan.conflicts()) : plan.fatalError()));
        }
        WorkspaceActivity activity = WorkspaceActivity.forRoot(projectRoot);
        String pendingReason = activity.pendingBlockReason();
        if (!pendingReason.isEmpty()) {
            return ApplyResult.failure("存在未处理的待恢复记录，拒绝新的联动恢复: " + pendingReason);
        }
        if (!snapshotService.manager().config().enabled()) {
            return ApplyResult.failure("快照功能已关闭，无法创建恢复前备份，未修改任何文件");
        }
        if (!activity.tryEnterRestore(idleTimeoutMillis)) {
            return ApplyResult.failure("当前有任务或恢复操作正在进行，未进入恢复状态，未修改任何文件");
        }
        try {
            try {
                snapshotService.awaitIdle();
            } catch (Exception waitFailure) {
                return ApplyResult.failure("等待既有异步快照退出失败，未修改任何文件: "
                        + safeMessage(waitFailure));
            }
            return WriteCoordinator.forRoot(projectRoot).withWorkspaceExclusiveLock(lockTimeoutMillis,
                    () -> executeUnderLock(agent, plan, activity));
        } catch (IOException | RuntimeException failure) {
            return ApplyResult.failure("无法取得安全独占或执行恢复失败，未修改任何文件: "
                    + safeMessage(failure));
        } finally {
            activity.exitRestore();
        }
    }

    private ApplyResult executeUnderLock(Agent agent, WorkspaceRestorePlanner.Plan previewPlan,
                                        WorkspaceActivity activity) {
        String operationId = previewPlan.operationId();
        Path preparedBackupDir = null;
        Map<String, Object> pending = null;
        List<PlannedOutcome> attempted = new ArrayList<>();
        List<Path> createdDirs = new ArrayList<>();
        boolean startedEventWritten = false;
        boolean fileTouched = false;
        boolean resultDetermined = false;
        try {
            TreeSession session = agent.getTreeSession();
            if (!session.available()) {
                return ApplyResult.failure("会话树当前不可用: " + session.unavailableReason());
            }
            SessionTreeIndex freshIndex = session.loadIndex();
            if (!freshIndex.available()) {
                return ApplyResult.failure("会话树索引不可用: " + freshIndex.unavailableReason());
            }
            WorkspaceRestorePlanner freshPlanner = new WorkspaceRestorePlanner(projectRoot, manager);
            WorkspaceRestorePlanner.Plan fresh = freshPlanner.plan(
                    freshIndex, previewPlan.targetRef(), operationId);
            if (!fresh.executable()) {
                return ApplyResult.failure("确认后重新核验失败，未修改任何文件: "
                        + (fresh.fatalError().isBlank() ? String.join("; ", fresh.conflicts())
                        : fresh.fatalError()));
            }
            if (previewPlan.fingerprint().isBlank()
                    || !previewPlan.fingerprint().equals(fresh.fingerprint())) {
                return ApplyResult.failure("计划指纹已变化（目标、基准、快照或工作区在确认前发生变化），已拒绝且未修改任何文件");
            }

            SnapshotTree targetTree;
            try {
                targetTree = manager.readSnapshotTree(fresh.targetSnapshot().postCommitId(),
                        SnapshotPhase.POST_TURN, fresh.targetSnapshot().turnId());
            } catch (IOException readFailure) {
                return ApplyResult.failure("读取目标快照失败，未修改任何文件: " + safeMessage(readFailure));
            }

            // 1) 校验并创建 PRE_RESTORE 备份快照（独立仓库，不碰用户 .git）。
            TurnSnapshot preRestore;
            try {
                preRestore = manager.preRestoreSnapshot(operationId,
                        "Before workspace restore to node " + shortNode(fresh.targetRef()));
            } catch (Exception snapshotFailure) {
                return ApplyResult.failure("创建恢复前快照失败，未修改任何文件: " + safeMessage(snapshotFailure));
            }
            if (preRestore == null) {
                return ApplyResult.failure("快照功能未返回 PRE_RESTORE 提交，未修改任何文件");
            }
            Optional<TurnSnapshot> verifiedPre = manager.findSnapshotExact(
                    preRestore.commitId(), SnapshotPhase.PRE_RESTORE, operationId);
            if (verifiedPre.isEmpty()) {
                return ApplyResult.failure("PRE_RESTORE 快照无法从独立仓库精确核验，未修改任何文件");
            }
            SnapshotTree preTree;
            try {
                preTree = manager.readSnapshotTree(verifiedPre.get().commitId(),
                        SnapshotPhase.PRE_RESTORE, operationId);
            } catch (IOException readFailure) {
                return ApplyResult.failure("读取 PRE_RESTORE 备份快照失败，未修改任何文件: "
                        + safeMessage(readFailure));
            }
            for (WorkspaceRestorePlanner.PlannedChange change : fresh.changes()) {
                SnapshotEntry beforeEntry = preTree.entry(change.path());
                if (change.before().exists()) {
                    if (beforeEntry == null || !beforeEntry.regularFile()
                            || !beforeEntry.sha256().equalsIgnoreCase(change.before().sha256())
                            || beforeEntry.mode() != change.before().mode()) {
                        return ApplyResult.failure("PRE_RESTORE 快照与计划中的原文件不一致，未修改任何文件: "
                                + change.path());
                    }
                } else if (beforeEntry != null) {
                    return ApplyResult.failure("PRE_RESTORE 快照显示新增目标路径已存在，未修改任何文件: "
                            + change.path());
                }
            }
            // 再次核对当前磁盘状态与计划 before 一致。
            for (WorkspaceRestorePlanner.PlannedChange change : fresh.changes()) {
                DiskState disk = readDisk(change.path());
                if (!disk.matches(change.before())) {
                    return ApplyResult.failure("工作区文件在恢复开始前发生变化，已拒绝且未修改任何文件: "
                            + change.path());
                }
            }

            // 2) 私有无损备份（不放在用户项目内）。
            try {
                preparedBackupDir = backupRoot.resolve(operationId);
                ensureDirChain(preparedBackupDir);
                writePrivateBackup(preparedBackupDir, operationId, fresh.changes());
            } catch (IOException backupFailure) {
                cleanupDirQuietly(preparedBackupDir);
                return ApplyResult.failure("写入私有恢复备份失败，未修改任何文件: "
                        + safeMessage(backupFailure));
            }

            // 3) 原子写入待恢复记录。
            pending = buildPendingRecord(agent, fresh, verifiedPre.get().commitId(),
                    preparedBackupDir, targetTree);
            try {
                writePending(pending);
            } catch (IOException journalFailure) {
                cleanupDirQuietly(preparedBackupDir);
                cleanupPendingFile(operationId);
                return ApplyResult.failure("写入待恢复记录失败，未修改任何文件: "
                        + safeMessage(journalFailure));
            }

            // 4) 严格登记 started，写入失败/结果不明时不改文件。
            List<String> paths = fresh.changes().stream()
                    .map(WorkspaceRestorePlanner.PlannedChange::path).toList();
            TreeSession.OperationLookup startedLookup = session.appendWorkspaceRestoreStarted(
                    operationId, fresh.targetRef(), fresh.sourceNodeRef(), fresh.targetSnapshot(),
                    verifiedPre.get().commitId(), paths);
            if (startedLookup != TreeSession.OperationLookup.FOUND) {
                if (startedLookup == TreeSession.OperationLookup.NOT_FOUND) {
                    cleanupDirQuietly(preparedBackupDir);
                    cleanupPendingFile(operationId);
                    return ApplyResult.failure("无法写入恢复开始记录，未修改任何文件");
                }
                pending.put("status", "start_uncertain");
                pending.put("reason", "workspace_restore_started 写入结果无法确认");
                writePendingQuietly(pending);
                activity.markPendingBlocked("恢复开始事件写入结果不确定，已暂停并保留待恢复记录: " + operationId);
                return ApplyResult.uncertain("恢复开始事件写入结果不确定，未修改任何文件；已保留记录供人工核对");
            }
            startedEventWritten = true;
            pending.put("status", "started");
            writePending(pending);

            // 5) 逐文件应用。
            String failureMessage = null;
            try {
                for (WorkspaceRestorePlanner.PlannedChange change : fresh.changes()) {
                    PlannedOutcome outcome = PlannedOutcome.from(change);
                    attempted.add(outcome);
                    java.util.function.BiConsumer<String, String> beforeHook = testBeforeFileApplyHook;
                    if (beforeHook != null) {
                        beforeHook.accept(operationId, change.path());
                    }
                    applyOne(change, fresh.targetSnapshot(), targetTree, createdDirs);
                    fileTouched = true;
                    @SuppressWarnings("unchecked")
                    List<String> applied = (List<String>) pending.get("applied");
                    applied.add(change.path());
                    pending.put("status", "applying");
                    java.util.function.BiConsumer<String, String> afterHook = testAfterFileAppliedHook;
                    if (afterHook != null) {
                        // 故意放在进度落盘之前：测试“替换后、进度落盘前崩溃”。
                        afterHook.accept(operationId, change.path());
                    }
                    writePending(pending);
                }
                verifyFinalStates(fresh.changes());
            } catch (IOException | RuntimeException applyFailure) {
                failureMessage = "应用恢复文件失败: " + safeMessage(applyFailure);
            }

            if (failureMessage != null) {
                return compensateAndAbort(agent, fresh, pending, attempted, createdDirs,
                        preparedBackupDir, operationId, failureMessage, activity);
            }

            // 6) 提交 tree_switch 检查点。
            java.util.function.Consumer<String> beforeCheckpoint = testBeforeCheckpointHook;
            if (beforeCheckpoint != null) {
                beforeCheckpoint.accept(operationId);
            }
            TreeSession.SwitchCheckpoint checkpoint = agent.commitWorkspaceSwitch(
                    fresh.targetRef(), fresh.projection(), operationId);
            if (checkpoint.success()) {
                resultDetermined = true;
                java.util.function.Consumer<String> commitHook = testAfterCommitHook;
                if (commitHook != null) {
                    // 模拟提交检查点成功后、清理待恢复记录前进程退出。
                    commitHook.accept(operationId);
                }
                cleanupSettled(operationId, preparedBackupDir, activity);
                return ApplyResult.ok("联动恢复完成，已提交切换检查点并核对目标文件");
            }
            TreeSession.OperationLookup commitLookup = session.findOperation(operationId,
                    ConversationLedger.VIEW_CHECKPOINT_EVENT, "tree_switch");
            if (commitLookup == TreeSession.OperationLookup.FOUND
                    && !session.operationUncertain(operationId)) {
                resultDetermined = true;
                cleanupSettled(operationId, preparedBackupDir, activity);
                return ApplyResult.ok("联动恢复检查点已写入，已核对并收尾");
            }
            if (commitLookup == TreeSession.OperationLookup.UNREADABLE
                    || session.operationUncertain(operationId)
                    || checkpoint.reason().contains("无法确认")) {
                pending.put("status", "commit_uncertain");
                pending.put("reason", checkpoint.reason());
                writePendingQuietly(pending);
                activity.markPendingBlocked("恢复提交结果不确定，已保留待恢复记录和备份: " + operationId);
                resultDetermined = true; // 结果已明确为“不确定”，但绝不自动撤销文件。
                return ApplyResult.uncertain("切换检查点提交结果不确定（" + checkpoint.reason()
                        + "）；文件保持在目标状态，未自动撤销，待恢复记录和备份已保留");
            }
            // 明确未写入检查点：安全补偿本次已写文件。
            return compensateAndAbort(agent, fresh, pending, attempted, createdDirs,
                    preparedBackupDir, operationId,
                    "无法写入切换检查点: " + checkpoint.reason(), activity);
        } catch (Throwable unexpected) {
            if (unexpected instanceof SimulatedCrash crash) {
                throw crash; // 模拟真实进程退出：不执行补偿也不清理待恢复记录。
            }
            TreeSession currentSession = agent.getTreeSession();
            if (startedEventWritten && pending != null && !resultDetermined) {
                TreeSession.OperationLookup commitLookup = currentSession.findOperation(operationId,
                        ConversationLedger.VIEW_CHECKPOINT_EVENT, "tree_switch");
                if (commitLookup == TreeSession.OperationLookup.FOUND
                        && !currentSession.operationUncertain(operationId)) {
                    resultDetermined = true;
                    cleanupSettled(operationId, preparedBackupDir, activity);
                    return ApplyResult.ok("恢复检查点已提交，异常后按操作 ID 重新读取确认并收尾");
                }
                if (commitLookup == TreeSession.OperationLookup.UNREADABLE
                        || currentSession.operationUncertain(operationId)) {
                    pending.put("status", "commit_uncertain");
                    pending.put("reason", "异常后无法确认提交结果: " + safeMessage(unexpected));
                    writePendingQuietly(pending);
                    activity.markPendingBlocked("恢复提交结果不确定，已保留待恢复记录和备份: " + operationId);
                    resultDetermined = true;
                    return ApplyResult.uncertain("异常后无法确认恢复提交结果，文件保持在目标状态，未自动撤销；备份和记录已保留");
                }
            }
            String message = "联动恢复异常: " + safeMessage(unexpected);
            if (startedEventWritten && pending != null && !resultDetermined) {
                try {
                    return compensateAndAbort(agent, previewPlan, pending, attempted, createdDirs,
                            preparedBackupDir, operationId, message, activity);
                } catch (RuntimeException compensationFailure) {
                    message += "；补偿也失败: " + safeMessage(compensationFailure);
                }
            }
            if (pending != null) {
                pending.put("status", "compensation_incomplete");
                pending.put("reason", message);
                writePendingQuietly(pending);
                activity.markPendingBlocked("恢复异常且未能确认补偿，已保留待恢复记录: " + operationId);
                return ApplyResult.failure(message + "；待恢复记录与备份已保留");
            }
            cleanupDirQuietly(preparedBackupDir);
            cleanupPendingFile(operationId);
            return ApplyResult.failure(message + "；未修改任何文件");
        }
    }

    private ApplyResult compensateAndAbort(Agent agent, WorkspaceRestorePlanner.Plan plan,
                                           Map<String, Object> pending,
                                           List<PlannedOutcome> attempted,
                                           List<Path> createdDirs,
                                           Path backupDir, String operationId,
                                           String reason, WorkspaceActivity activity) {
        CompensationResult compensation = compensate(attempted, backupDir);
        removeCreatedDirs(createdDirs);
        if (!compensation.unresolved().isEmpty()) {
            pending.put("status", "compensation_incomplete");
            pending.put("reason", reason + "；未能安全补偿: " + String.join(", ", compensation.unresolved()));
            writePendingQuietly(pending);
            activity.markPendingBlocked("恢复失败且部分文件无法安全补偿，已保留待恢复记录和备份: " + operationId);
            return new ApplyResult(false, false, false,
                    reason + "；以下路径被外部修改或无法安全补偿，未覆盖: "
                            + String.join(", ", compensation.unresolved())
                            + "；备份位于 " + backupDir);
        }
        TreeSession.OperationLookup aborted = agent.getTreeSession()
                .appendWorkspaceRestoreAborted(operationId, reason);
        if (aborted == TreeSession.OperationLookup.UNREADABLE) {
            pending.put("status", "compensation_incomplete");
            pending.put("reason", reason + "；中止事件写入结果不确定");
            writePendingQuietly(pending);
            activity.markPendingBlocked("恢复已补偿但中止记录结果不确定，已保留待恢复记录: " + operationId);
            return new ApplyResult(false, true, true,
                    reason + "；文件已补偿回原状，但中止记录写入结果不确定，已保留记录");
        }
        cleanupSettled(operationId, backupDir, activity);
        return ApplyResult.compensated(reason + "；已按反向顺序补偿本次写入的文件");
    }

    private void cleanupSettled(String operationId, Path backupDir, WorkspaceActivity activity) {
        cleanupDirQuietly(backupDir);
        cleanupPendingFile(operationId);
        refreshPendingBlocked(activity);
    }

    private void refreshPendingBlocked(WorkspaceActivity activity) {
        List<Path> remaining = listPendingFiles();
        if (remaining.isEmpty()) {
            activity.clearPendingBlocked();
        } else {
            activity.markPendingBlocked("存在未处理的待恢复记录，已暂停新的写入和恢复，请先处理: "
                    + pendingOperationId(remaining.get(0)));
        }
    }

    private void applyOne(WorkspaceRestorePlanner.PlannedChange change,
                          SessionTreeIndex.SnapshotRef targetSnapshot,
                          SnapshotTree targetTree,
                          List<Path> createdDirs) throws IOException {
        Path target = SnapshotPathPolicy.resolveSafe(projectRoot, change.path());
        DiskState disk = readDisk(change.path());
        if (!disk.matches(change.before())) {
            throw new IOException("写入前复核发现工作区内容已变化: " + change.path());
        }
        switch (change.action()) {
            case CREATE, MODIFY -> {
                SnapshotEntry entry = targetTree.entry(change.path());
                if (entry == null || !entry.regularFile()) {
                    throw new IOException("目标快照缺少普通文件条目: " + change.path());
                }
                if (!entry.sha256().equalsIgnoreCase(change.after().sha256())
                        || entry.mode() != change.after().mode()) {
                    throw new IOException("目标快照条目与计划不一致: " + change.path());
                }
                byte[] bytes = manager.readSnapshotBytes(targetSnapshot.postCommitId(),
                        SnapshotPhase.POST_TURN, targetSnapshot.turnId(), entry);
                if (bytes.length != -1 && !sha256Bytes(bytes).equalsIgnoreCase(change.after().sha256())) {
                    throw new IOException("目标快照文件内容摘要与计划不一致: " + change.path());
                }
                ensureParents(target.getParent(), createdDirs);
                writeFileExact(target, change.path(), bytes, change.before(),
                        change.action() == WorkspaceRestorePlanner.Action.MODIFY);
                DiskState after = readDisk(change.path());
                if (!after.matches(change.after())) {
                    throw new IOException("写入后文件内容核验失败: " + change.path());
                }
            }
            case DELETE -> {
                if (!disk.exists || !disk.regular) {
                    throw new IOException("待删除路径不是普通文件: " + change.path());
                }
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                        || Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("待删除路径状态异常: " + change.path());
                }
                Files.delete(target);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("删除后路径仍然存在: " + change.path());
                }
            }
        }
    }

    private void writeFileExact(Path target, String relative, byte[] bytes,
                                WorkspaceRestorePlanner.FileState expectedBefore,
                                boolean replaceExisting) throws IOException {
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("路径缺少父目录: " + relative);
        }
        Path temp = Files.createTempFile(parent, ".simplecli-restore-", ".tmp");
        try {
            Files.write(temp, bytes);
            if (!sha256Bytes(bytes).equalsIgnoreCase(WORKSPACE_SHA_HELPER.sha(temp))) {
                throw new IOException("临时文件写入核验失败: " + relative);
            }
            // 原子替换前再次核验目标路径和内容未被外部修改。
            DiskState current = readDisk(relative);
            if (!current.matches(expectedBefore)) {
                throw new IOException("替换前发现工作区文件被修改: " + relative);
            }
            if (replaceExisting) {
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("新增目标在替换前被占用: " + relative);
                }
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, target);
                }
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static final ShaHelper WORKSPACE_SHA_HELPER = new ShaHelper();

    private static final class ShaHelper {
        String sha(Path file) throws IOException {
            return sha256Bytes(Files.readAllBytes(file));
        }
    }

    private void verifyFinalStates(List<WorkspaceRestorePlanner.PlannedChange> changes) throws IOException {
        for (WorkspaceRestorePlanner.PlannedChange change : changes) {
            DiskState state = readDisk(change.path());
            if (!state.matches(change.after())) {
                throw new IOException("最终状态核验失败: " + change.path());
            }
        }
    }

    private void ensureParents(Path parent, List<Path> createdDirs) throws IOException {
        if (parent == null || parent.equals(projectRoot)) {
            return;
        }
        if (!parent.startsWith(projectRoot)) {
            throw new IOException("目标目录越出项目根");
        }
        Path relative = projectRoot.relativize(parent);
        Path current = projectRoot;
        for (Path segment : relative) {
            current = current.resolve(segment);
            if (SnapshotPathPolicy.isSymlinkOrReparse(current)) {
                throw new IOException("父目录包含符号链接或目录联接: " + current);
            }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("父路径被非目录占用: " + current);
                }
            } else {
                Files.createDirectory(current);
                createdDirs.add(current);
            }
        }
    }

    private void removeCreatedDirs(List<Path> createdDirs) {
        List<Path> reverse = new ArrayList<>(createdDirs);
        Collections.reverse(reverse);
        for (Path dir : reverse) {
            try {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                        || SnapshotPathPolicy.isSymlinkOrReparse(dir)) {
                    continue;
                }
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                    if (stream.iterator().hasNext()) {
                        continue;
                    }
                }
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
            }
        }
    }

    private CompensationResult compensate(List<PlannedOutcome> attempted, Path backupDir) {
        List<String> unresolved = new ArrayList<>();
        List<PlannedOutcome> reverse = new ArrayList<>(attempted);
        Collections.reverse(reverse);
        BackupManifest manifest = null;
        try {
            manifest = readBackupManifest(backupDir);
        } catch (IOException readFailure) {
            if (!reverse.isEmpty()) {
                unresolved.add("备份清单不可读: " + safeMessage(readFailure));
                return new CompensationResult(unresolved);
            }
        }
        for (PlannedOutcome outcome : reverse) {
            try {
                DiskState current = readDisk(outcome.path);
                if (current.matches(outcome.before)) {
                    continue;
                }
                switch (outcome.action) {
                    case CREATE -> {
                        if (current.exists && current.regular
                                && current.sha256.equalsIgnoreCase(outcome.afterSha256)) {
                            Path target = SnapshotPathPolicy.resolveSafe(projectRoot, outcome.path);
                            Files.delete(target);
                        } else {
                            unresolved.add(outcome.path + "（内容与本次写入结果不一致，未覆盖）");
                        }
                    }
                    case MODIFY -> {
                        if (current.exists && current.regular
                                && current.sha256.equalsIgnoreCase(outcome.afterSha256)) {
                            byte[] beforeBytes = readBackupBytes(backupDir, manifest, outcome.path,
                                    outcome.beforeSha256);
                            Path target = SnapshotPathPolicy.resolveSafe(projectRoot, outcome.path);
                            ensureParents(target.getParent(), new ArrayList<>());
                            writeBeforeRestore(target, outcome.path, beforeBytes, outcome.before,
                                    true, outcome.afterSha256);
                        } else {
                            unresolved.add(outcome.path + "（已被用户或其他进程修改/删除，未覆盖）");
                        }
                    }
                    case DELETE -> {
                        if (!current.exists) {
                            byte[] beforeBytes = readBackupBytes(backupDir, manifest, outcome.path,
                                    outcome.beforeSha256);
                            Path target = SnapshotPathPolicy.resolveSafe(projectRoot, outcome.path);
                            ensureParents(target.getParent(), new ArrayList<>());
                            writeBeforeRestore(target, outcome.path, beforeBytes, outcome.before,
                                    false, "");
                        } else {
                            unresolved.add(outcome.path + "（删除后出现新内容，未覆盖）");
                        }
                    }
                }
                DiskState verify = readDisk(outcome.path);
                if (!verify.matches(outcome.before)) {
                    unresolved.add(outcome.path + "（补偿后核验不一致）");
                }
            } catch (IOException | RuntimeException failure) {
                unresolved.add(outcome.path + "（" + safeMessage(failure) + "）");
            }
        }
        return new CompensationResult(unresolved);
    }

    private record CompensationResult(List<String> unresolved) {
    }

    private void writeBeforeRestore(Path target, String relative, byte[] bytes,
                                    WorkspaceRestorePlanner.FileState before,
                                    boolean replaceExisting, String expectedCurrentSha) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".simplecli-restore-", ".tmp");
        try {
            Files.write(temp, bytes);
            boolean stillMatchesOperation = false;
            if (replaceExisting) {
                DiskState current = readDisk(relative);
                if (current.exists && current.regular
                        && current.sha256.equalsIgnoreCase(expectedCurrentSha)) {
                    stillMatchesOperation = true;
                }
            } else {
                stillMatchesOperation = !Files.exists(target, LinkOption.NOFOLLOW_LINKS);
            }
            if (!stillMatchesOperation) {
                throw new IOException("补偿写入前文件已被外部修改: " + relative);
            }
            if (replaceExisting) {
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temp, target);
                }
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        DiskState verify = readDisk(relative);
        if (!verify.matches(before)) {
            throw new IOException("补偿写入后核验失败: " + relative);
        }
    }

    // === 待恢复记录与私有备份 ===

    private Map<String, Object> buildPendingRecord(Agent agent, WorkspaceRestorePlanner.Plan plan,
                                                   String backupCommitId, Path backupDir,
                                                   SnapshotTree targetTree) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("schema", JOURNAL_SCHEMA);
        record.put("operationId", plan.operationId());
        record.put("projectRoot", projectRoot.toString());
        TreeSession session = agent.getTreeSession();
        Path historyDir = session.historyDirectory();
        record.put("historyDir", historyDir == null ? "" : historyDir.toAbsolutePath().normalize().toString());
        record.put("sourceSessionId", session.ledger() == null ? "" : session.ledger().sessionId());
        record.put("sourceNodeRef", plan.sourceNodeRef() == null ? null : plan.sourceNodeRef().toMap());
        record.put("sourceSnapshot", plan.sourceSnapshot() == null ? null : plan.sourceSnapshot().toMap());
        record.put("targetRef", plan.targetRef().toMap());
        record.put("targetSnapshot", plan.targetSnapshot().toMap());
        record.put("backupCommitId", backupCommitId);
        record.put("privateBackupDir", backupDir.toString());
        record.put("status", "prepared");
        record.put("reason", "");
        record.put("createdAtMillis", System.currentTimeMillis());
        List<Map<String, Object>> changes = new ArrayList<>();
        for (WorkspaceRestorePlanner.PlannedChange change : plan.changes()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", change.path());
            item.put("action", change.action().name());
            item.put("beforeExists", change.before().exists());
            item.put("beforeSha256", change.before().sha256());
            item.put("beforeMode", change.before().mode());
            item.put("afterExists", change.after().exists());
            item.put("afterSha256", change.after().sha256());
            item.put("afterMode", change.after().mode());
            SnapshotEntry targetEntry = targetTree.entry(change.path());
            item.put("targetObjectId", targetEntry == null ? "" : targetEntry.objectId());
            changes.add(item);
        }
        record.put("changes", changes);
        record.put("applied", new ArrayList<String>());
        return record;
    }

    private void writePrivateBackup(Path backupDir, String operationId,
                                    List<WorkspaceRestorePlanner.PlannedChange> changes) throws IOException {
        Path filesDir = backupDir.resolve("files");
        ensureDirChain(filesDir);
        List<Map<String, Object>> entries = new ArrayList<>();
        int index = 0;
        for (WorkspaceRestorePlanner.PlannedChange change : changes) {
            if (!change.before().exists()) {
                continue;
            }
            Path source = SnapshotPathPolicy.resolveSafe(projectRoot, change.path());
            byte[] bytes = Files.readAllBytes(source);
            if (!sha256Bytes(bytes).equalsIgnoreCase(change.before().sha256())) {
                throw new IOException("备份时文件内容与计划不一致: " + change.path());
            }
            String fileName = String.format(Locale.ROOT, "%04d.bin", index++);
            Path backupFile = filesDir.resolve(fileName);
            Files.write(backupFile, bytes);
            byte[] readback = Files.readAllBytes(backupFile);
            if (!sha256Bytes(readback).equalsIgnoreCase(change.before().sha256())) {
                throw new IOException("私有备份回读校验失败: " + change.path());
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("path", change.path());
            entry.put("file", "files/" + fileName);
            entry.put("sha256", change.before().sha256());
            entry.put("size", bytes.length);
            entry.put("mode", change.before().mode());
            entries.add(entry);
        }
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schema", JOURNAL_SCHEMA);
        manifest.put("operationId", operationId);
        manifest.put("entries", entries);
        writeJsonAtomically(backupDir.resolve("backup.json"), manifest);
    }

    private BackupManifest readBackupManifest(Path backupDir) throws IOException {
        if (backupDir == null || !Files.isDirectory(backupDir, LinkOption.NOFOLLOW_LINKS)
                || SnapshotPathPolicy.isSymlinkOrReparse(backupDir)) {
            throw new IOException("私有备份目录不存在或不可信");
        }
        Path manifestFile = backupDir.resolve("backup.json");
        if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(manifestFile)) {
            throw new IOException("缺少私有备份清单");
        }
        Map<String, Object> raw;
        try {
            raw = JSON.readValue(Files.readString(manifestFile, StandardCharsets.UTF_8), Map.class);
        } catch (Exception parseFailure) {
            throw new IOException("私有备份清单损坏: " + safeMessage(parseFailure));
        }
        Map<String, BackupEntry> entries = new LinkedHashMap<>();
        Object rawEntries = raw.get("entries");
        if (rawEntries instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                String path = string(map.get("path"));
                String file = string(map.get("file"));
                String sha = string(map.get("sha256"));
                long size = longValue(map.get("size"), -1L);
                int mode = (int) longValue(map.get("mode"), 0L);
                if (path.isEmpty() || file.isEmpty() || sha.isEmpty()
                        || file.contains("..") || Path.of(file).isAbsolute()) {
                    throw new IOException("私有备份清单条目非法");
                }
                entries.put(path, new BackupEntry(path, file, sha, size, mode));
            }
        }
        return new BackupManifest(entries);
    }

    private byte[] readBackupBytes(Path backupDir, BackupManifest manifest, String path,
                                   String expectedSha) throws IOException {
        if (manifest == null) {
            throw new IOException("缺少备份清单");
        }
        BackupEntry entry = manifest.entries().get(path);
        if (entry == null) {
            throw new IOException("备份清单缺少路径: " + path);
        }
        Path file = backupDir.resolve(entry.file()).normalize();
        if (!file.startsWith(backupDir.normalize())
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(file)) {
            throw new IOException("备份文件不可读或越界: " + path);
        }
        byte[] bytes = Files.readAllBytes(file);
        String actual = sha256Bytes(bytes);
        if (!actual.equalsIgnoreCase(entry.sha256()) || !actual.equalsIgnoreCase(expectedSha)) {
            throw new IOException("备份文件内容摘要不一致: " + path);
        }
        return bytes;
    }

    private record BackupEntry(String path, String file, String sha256, long size, int mode) {
    }

    private record BackupManifest(Map<String, BackupEntry> entries) {
    }

    private void writePending(Map<String, Object> pending) throws IOException {
        ensureInternalDirs();
        Path file = pendingDir.resolve(pending.get("operationId") + ".json");
        writeJsonAtomically(file, pending);
    }

    private void writePendingQuietly(Map<String, Object> pending) {
        try {
            writePending(pending);
        } catch (IOException ignored) {
        }
    }

    private void ensureInternalDirs() throws IOException {
        Path simplecli = projectRoot.resolve(".simplecli");
        Path sessionTree = simplecli.resolve("session-tree");
        ensureDirectoryAt(simplecli);
        ensureDirectoryAt(sessionTree);
        ensureDirectoryAt(pendingDir);
    }

    private void ensureDirectoryAt(Path dir) throws IOException {
        if (SnapshotPathPolicy.isSymlinkOrReparse(dir)) {
            throw new IOException("内部记录目录包含符号链接或目录联接: " + dir);
        }
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("内部记录路径不是目录: " + dir);
            }
        } else {
            Files.createDirectory(dir);
        }
    }

    private void ensureDirChain(Path dir) throws IOException {
        if (!dir.isAbsolute()) {
            dir = dir.toAbsolutePath().normalize();
        }
        Path root = dir.getRoot();
        Path current = root;
        for (Path segment : dir) {
            Path next = current == null ? segment : current.resolve(segment);
            if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                if (SnapshotPathPolicy.isSymlinkOrReparse(next)
                        || !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("备份目录路径不可信: " + next);
                }
            } else {
                Files.createDirectory(next);
            }
            current = next;
        }
    }

    private void writeJsonAtomically(Path file, Map<String, Object> value) throws IOException {
        Path parent = file.getParent();
        if (parent == null) {
            throw new IOException("JSON 路径缺少父目录");
        }
        byte[] bytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(value);
        Path temp = Files.createTempFile(parent, file.getFileName() + ".", ".tmp");
        try {
            Files.write(temp, bytes);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void cleanupPendingFile(String operationId) {
        try {
            if (operationId == null || operationId.isBlank()) {
                return;
            }
            Path file = pendingDir.resolve(operationId + ".json").normalize();
            if (file.getParent() != null && file.getParent().equals(pendingDir)) {
                Files.deleteIfExists(file);
            }
        } catch (IOException ignored) {
        }
    }

    private void cleanupDirQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        Path normalized = dir.toAbsolutePath().normalize();
        if (!normalized.startsWith(backupRoot) || normalized.equals(backupRoot)) {
            return;
        }
        try {
            if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            try (var walk = Files.walk(normalized)) {
                List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
                for (Path path : paths) {
                    Files.deleteIfExists(path);
                }
            }
        } catch (IOException ignored) {
        }
    }

    // === 崩溃恢复与显式受限撤销 ===

    public ScanResult scanPendingOnStartup(Agent agent) {
        WorkspaceActivity activity = WorkspaceActivity.forRoot(projectRoot);
        List<Path> files = listPendingFiles();
        List<String> pendingIds = new ArrayList<>();
        List<String> unresolvedIds = new ArrayList<>();
        StringBuilder out = new StringBuilder();
        if (files.isEmpty()) {
            if (!activity.restoreActive()) {
                activity.clearPendingBlocked();
            }
            return new ScanResult("", pendingIds, unresolvedIds);
        }
        out.append("⚠ 发现 ").append(files.size()).append(" 条未完成的会话树文件恢复记录：\n");
        for (Path file : files) {
            String fileOperationId = pendingOperationId(file);
            pendingIds.add(fileOperationId);
            try {
                Map<String, Object> pending = readPendingFile(file);
                if (pending == null) {
                    unresolvedIds.add(fileOperationId);
                    out.append("   - ").append(fileOperationId)
                            .append(": 记录损坏，无法判断结果；已保留，请人工检查 ")
                            .append(file).append('\n');
                    continue;
                }
                String root = string(pending.get("projectRoot"));
                if (!root.isEmpty() && !normalizedRoot(Path.of(root)).equals(projectRoot.toString())) {
                    unresolvedIds.add(fileOperationId);
                    out.append("   - ").append(fileOperationId).append(": 记录属于其他项目，未处理\n");
                    continue;
                }
                Map<String, Object> backupInfo = backupLocation(pending);
                String backupText = rowText(backupInfo);
                String status = sourceOperationStatus(pending);
                if ("COMMITTED".equals(status)) {
                    List<String> mismatch = verifyAllChanges(pending, "after");
                    if (mismatch.isEmpty()) {
                        cleanupSettled(fileOperationId,
                                backupDirFromPending(pending), activity);
                        pendingIds.remove(fileOperationId);
                        out.append("   - ").append(fileOperationId)
                                .append(": 已提交且文件符合目标状态，已幂等清理记录和备份\n");
                    } else {
                        unresolvedIds.add(fileOperationId);
                        out.append("   - ").append(fileOperationId)
                                .append(": 记录显示已提交，但磁盘文件与目标不一致: ")
                                .append(String.join(", ", mismatch))
                                .append("；保留记录与备份 ").append(backupText).append("，不会自动重做或撤销\n");
                    }
                } else if ("ABORTED".equals(status)) {
                    List<String> mismatch = verifyAllChanges(pending, "before");
                    if (mismatch.isEmpty()) {
                        cleanupSettled(fileOperationId,
                                backupDirFromPending(pending), activity);
                        pendingIds.remove(fileOperationId);
                        out.append("   - ").append(fileOperationId)
                                .append(": 已记录中止且文件符合原状，已幂等清理记录和备份\n");
                    } else {
                        unresolvedIds.add(fileOperationId);
                        out.append("   - ").append(fileOperationId)
                                .append(": 记录显示已中止，但磁盘文件未完全恢复原状: ")
                                .append(String.join(", ", mismatch))
                                .append("；可能被外部修改，保留记录与备份 ").append(backupText)
                                .append("，不会自动覆盖\n");
                    }
                } else {
                    unresolvedIds.add(fileOperationId);
                    List<String> changed = changedPathsAgainstBefore(pending);
                    out.append("   - ").append(fileOperationId)
                            .append(status.equals("UNKNOWN")
                                    ? ": 无法读取来源会话日志确认提交结果" : ": 未发现已提交的切换检查点")
                            .append(changed.isEmpty() ? "；磁盘文件未发现本次改动"
                                    : "；已改动/待核对路径: " + String.join(", ", changed))
                            .append('\n');
                    out.append("     备份: ").append(backupText).append('\n');
                    out.append("     处理: 不会自动重做；请人工核对，或使用 WorkspaceRestoreService "
                            + "的显式确认受限撤销（确认后只撤销仍等于本次写入结果的路径，不覆盖外部修改）\n");
                }
            } catch (IOException | RuntimeException failure) {
                unresolvedIds.add(fileOperationId);
                out.append("   - ").append(fileOperationId)
                        .append(": 读取待恢复记录失败（").append(safeMessage(failure))
                        .append("），已保留并暂停写入\n");
            }
        }
        if (!unresolvedIds.isEmpty()) {
            activity.markPendingBlocked("存在未处理的会话树文件恢复记录（"
                    + String.join(", ", unresolvedIds) + "），已暂停新的写入和恢复；请先核对备份并显式确认处理");
        } else {
            activity.clearPendingBlocked();
        }
        return new ScanResult(out.toString(), List.copyOf(pendingIds), List.copyOf(unresolvedIds));
    }

    /**
     * 对未提交的待恢复操作执行显式确认后的受限撤销；committed 记录只做幂等收尾。
     * 第二次调用已处理完的记录时直接返回已收尾，不重复改文件。
     */
    public ApplyResult recoverPendingWithUndo(Agent agent, String operationId, boolean confirmUndo) {
        if (!confirmUndo) {
            return ApplyResult.failure("需要显式确认才能执行受限撤销；未修改任何文件");
        }
        if (operationId == null || !operationId.matches("[A-Za-z0-9_-]+")) {
            return ApplyResult.failure("操作 ID 不合法");
        }
        WorkspaceActivity activity = WorkspaceActivity.forRoot(projectRoot);
        Path file = pendingDir.resolve(operationId + ".json");
        Map<String, Object> pending;
        try {
            pending = readPendingFile(file);
        } catch (IOException | RuntimeException failure) {
            return ApplyResult.failure("读取待恢复记录失败: " + safeMessage(failure));
        }
        if (pending == null) {
            refreshPendingBlocked(activity);
            return ApplyResult.ok("没有待处理的恢复记录，已处于收尾状态");
        }
        if (!activity.tryEnterRecovery(idleTimeoutMillis)) {
            return ApplyResult.failure("当前有任务或另一恢复操作正在进行，未执行补偿");
        }
        try {
            try {
                snapshotService.awaitIdle();
            } catch (Exception waitFailure) {
                return ApplyResult.failure("等待异步快照退出失败: " + safeMessage(waitFailure));
            }
            return WriteCoordinator.forRoot(projectRoot).withWorkspaceExclusiveLock(lockTimeoutMillis,
                    () -> recoverUnderLock(agent, operationId, pending, activity));
        } catch (IOException | RuntimeException failure) {
            return ApplyResult.failure("受限撤销获取安全独占失败: " + safeMessage(failure));
        } finally {
            activity.exitRestore();
        }
    }

    private ApplyResult recoverUnderLock(Agent agent, String operationId,
                                         Map<String, Object> originalPending,
                                         WorkspaceActivity activity) throws IOException {
        Map<String, Object> pending = readPendingFile(pendingDir.resolve(operationId + ".json"));
        if (pending == null) {
            return ApplyResult.ok("没有待处理的恢复记录，已处于收尾状态");
        }
        String root = string(pending.get("projectRoot"));
        if (!root.isEmpty() && !normalizedRoot(Path.of(root)).equals(projectRoot.toString())) {
            return ApplyResult.failure("记录不属于当前项目，未修改任何文件");
        }
        String status = sourceOperationStatus(pending);
        if ("COMMITTED".equals(status)) {
            List<String> mismatch = verifyAllChanges(pending, "after");
            if (mismatch.isEmpty()) {
                cleanupSettled(operationId, backupDirFromPending(pending), activity);
                return ApplyResult.ok("操作已提交且文件符合目标，已幂等清理记录与备份");
            }
            return ApplyResult.failure("记录显示已提交，但文件与目标不一致，禁止自动撤销: "
                    + String.join(", ", mismatch));
        }
        if ("ABORTED".equals(status)) {
            List<String> mismatch = verifyAllChanges(pending, "before");
            if (mismatch.isEmpty()) {
                cleanupSettled(operationId, backupDirFromPending(pending), activity);
                return ApplyResult.ok("操作已中止且文件已恢复原状，已幂等清理记录与备份");
            }
            return ApplyResult.failure("记录显示已中止，但文件不符原状，拒绝自动覆盖: "
                    + String.join(", ", mismatch));
        }
        Path backupDir = backupDirFromPending(pending);
        BackupManifest manifest;
        try {
            manifest = readBackupManifest(backupDir);
        } catch (IOException failure) {
            return ApplyResult.failure("私有备份不可用，拒绝受限撤销: " + safeMessage(failure));
        }
        List<Map<String, Object>> changes = mapList(pending.get("changes"));
        List<String> restored = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<Map<String, Object>> reverse = new ArrayList<>(changes);
        Collections.reverse(reverse);
        for (Map<String, Object> change : reverse) {
            String path = string(change.get("path"));
            if (path.isEmpty() || SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)
                    || !SnapshotPathPolicy.validateRelativePath(path).isEmpty()) {
                skipped.add(path + "（路径不可信）");
                continue;
            }
            WorkspaceRestorePlanner.Action action;
            try {
                action = WorkspaceRestorePlanner.Action.valueOf(string(change.get("action")));
            } catch (IllegalArgumentException invalid) {
                skipped.add(path + "（操作类型无效）");
                continue;
            }
            boolean beforeExists = bool(change.get("beforeExists"));
            String beforeSha = string(change.get("beforeSha256"));
            String afterSha = string(change.get("afterSha256"));
            try {
                DiskState current = readDisk(path);
                if (beforeMatches(current, beforeExists, beforeSha)) {
                    continue;
                }
                if (action == WorkspaceRestorePlanner.Action.CREATE) {
                    if (current.exists && current.regular
                            && current.sha256.equalsIgnoreCase(afterSha)) {
                        Path target = SnapshotPathPolicy.resolveSafe(projectRoot, path);
                        Files.delete(target);
                        restored.add(path);
                    } else {
                        skipped.add(path + "（内容与本次写入结果不一致，未覆盖）");
                    }
                } else if (action == WorkspaceRestorePlanner.Action.MODIFY) {
                    if (current.exists && current.regular
                            && current.sha256.equalsIgnoreCase(afterSha)) {
                        byte[] beforeBytes = readBackupBytes(backupDir, manifest, path, beforeSha);
                        Path target = SnapshotPathPolicy.resolveSafe(projectRoot, path);
                        ensureParents(target.getParent(), new ArrayList<>());
                        writeBeforeRestore(target, path, beforeBytes,
                                new WorkspaceRestorePlanner.FileState(beforeExists, beforeSha,
                                        (int) longValue(change.get("beforeMode"), 0L)),
                                true, afterSha);
                        restored.add(path);
                    } else {
                        skipped.add(path + "（已被外部修改或删除，未覆盖）");
                    }
                } else if (action == WorkspaceRestorePlanner.Action.DELETE) {
                    if (!current.exists) {
                        byte[] beforeBytes = readBackupBytes(backupDir, manifest, path, beforeSha);
                        Path target = SnapshotPathPolicy.resolveSafe(projectRoot, path);
                        ensureParents(target.getParent(), new ArrayList<>());
                        writeBeforeRestore(target, path, beforeBytes,
                                new WorkspaceRestorePlanner.FileState(beforeExists, beforeSha,
                                        (int) longValue(change.get("beforeMode"), 0L)),
                                false, "");
                        restored.add(path);
                    } else {
                        skipped.add(path + "（删除后出现新内容，未覆盖）");
                    }
                }
            } catch (IOException | RuntimeException failure) {
                skipped.add(path + "（" + safeMessage(failure) + "）");
            }
        }
        List<String> notBefore = verifyAllChanges(pending, "before");
        if (notBefore.isEmpty()) {
            TreeSession session = agent == null ? null : agent.getTreeSession();
            if (session != null && session.available()) {
                TreeSession.OperationLookup aborted = session.appendWorkspaceRestoreAborted(
                        operationId, "用户显式确认受限撤销未提交的恢复操作");
                if (aborted == TreeSession.OperationLookup.UNREADABLE) {
                    return ApplyResult.uncertain("文件已恢复原状，但中止事件写入结果不确定，已保留记录");
                }
            }
            cleanupSettled(operationId, backupDir, activity);
            return ApplyResult.ok(restored.isEmpty()
                    ? "所有路径已符合原状，已完成收尾"
                    : "已按显式确认受限撤销本次写入: " + String.join(", ", restored));
        }
        pending.put("status", "compensation_incomplete");
        pending.put("reason", "受限撤销后仍有路径未恢复原状: " + String.join(", ", notBefore));
        writePendingQuietly(pending);
        activity.markPendingBlocked("受限撤销未完成，已保留待恢复记录和备份: " + operationId);
        return ApplyResult.failure("受限撤销未完成；未自动覆盖以下路径: " + String.join(", ", notBefore)
                + (skipped.isEmpty() ? "" : "；跳过: " + String.join(", ", skipped)));
    }

    private String sourceOperationStatus(Map<String, Object> pending) {
        String operationId = string(pending.get("operationId"));
        String historyDirRaw = string(pending.get("historyDir"));
        String sourceSessionId = string(pending.get("sourceSessionId"));
        if (historyDirRaw.isEmpty() || sourceSessionId.isEmpty()
                || !sourceSessionId.matches("[A-Za-z0-9._-]+")
                || sourceSessionId.equals(".") || sourceSessionId.equals("..")) {
            return "UNKNOWN";
        }
        Path historyDir;
        try {
            historyDir = Path.of(historyDirRaw).toAbsolutePath().normalize();
        } catch (RuntimeException invalid) {
            return "UNKNOWN";
        }
        Path sessionFile = historyDir.resolve(sourceSessionId + ".jsonl").normalize();
        if (sessionFile.getParent() == null || !sessionFile.getParent().equals(historyDir)
                || !Files.isRegularFile(sessionFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(sessionFile)) {
            return "UNKNOWN";
        }
        try {
            ConversationLedger.TreeRead read = ConversationLedger.readEntriesForTree(sessionFile);
            for (ConversationLedger.Entry entry : read.entries()) {
                if (entry.metadata() == null) {
                    continue;
                }
                if (!operationId.equals(string(entry.metadata().get("operationId")))) {
                    continue;
                }
                if (ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                        && "tree_switch".equals(entry.source())
                        && "workspace".equals(string(entry.metadata().get("mode")))) {
                    return "COMMITTED";
                }
                if (ConversationLedger.WORKSPACE_RESTORE_ABORTED_EVENT.equals(entry.event())) {
                    return "ABORTED";
                }
            }
            return "UNCOMMITTED";
        } catch (IOException failure) {
            return "UNKNOWN";
        }
    }

    private List<String> verifyAllChanges(Map<String, Object> pending, String side) {
        List<String> mismatch = new ArrayList<>();
        for (Map<String, Object> change : mapList(pending.get("changes"))) {
            String path = string(change.get("path"));
            try {
                DiskState disk = readDisk(path);
                if ("before".equals(side)) {
                    boolean exists = bool(change.get("beforeExists"));
                    String sha = string(change.get("beforeSha256"));
                    if (!beforeMatches(disk, exists, sha)) {
                        mismatch.add(path);
                    }
                } else {
                    boolean exists = bool(change.get("afterExists"));
                    String sha = string(change.get("afterSha256"));
                    if (!beforeMatches(disk, exists, sha)) {
                        mismatch.add(path);
                    }
                }
            } catch (IOException | RuntimeException failure) {
                mismatch.add(path);
            }
        }
        return mismatch;
    }

    private List<String> changedPathsAgainstBefore(Map<String, Object> pending) {
        List<String> changed = new ArrayList<>();
        for (Map<String, Object> change : mapList(pending.get("changes"))) {
            String path = string(change.get("path"));
            try {
                DiskState disk = readDisk(path);
                if (!beforeMatches(disk, bool(change.get("beforeExists")),
                        string(change.get("beforeSha256")))) {
                    changed.add(path);
                }
            } catch (IOException | RuntimeException failure) {
                changed.add(path + "（状态不可安全读取）");
            }
        }
        return changed;
    }

    private static boolean beforeMatches(DiskState disk, boolean exists, String sha) {
        if (!exists) {
            return !disk.exists;
        }
        return disk.exists && disk.regular && disk.sha256.equalsIgnoreCase(sha);
    }

    private Map<String, Object> backupLocation(Map<String, Object> pending) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("privateBackupDir", string(pending.get("privateBackupDir")));
        map.put("backupCommitId", string(pending.get("backupCommitId")));
        return map;
    }

    private static String rowText(Map<String, Object> map) {
        String dir = string(map.get("privateBackupDir"));
        String commit = string(map.get("backupCommitId"));
        return "私有目录=" + (dir.isEmpty() ? "（无）" : dir)
                + "，PRE_RESTORE=" + (commit.isEmpty() ? "（无）" : commit);
    }

    private Path backupDirFromPending(Map<String, Object> pending) {
        String raw = string(pending.get("privateBackupDir"));
        if (raw.isEmpty()) {
            return null;
        }
        try {
            Path path = Path.of(raw).toAbsolutePath().normalize();
            if (!path.startsWith(backupRoot) || path.equals(backupRoot)) {
                return null;
            }
            return path;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private List<Path> listPendingFiles() {
        List<Path> files = new ArrayList<>();
        if (!Files.isDirectory(pendingDir, LinkOption.NOFOLLOW_LINKS)
                || SnapshotPathPolicy.isSymlinkOrReparse(pendingDir)) {
            return files;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(pendingDir, "*.json")) {
            for (Path file : stream) {
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSymbolicLink(file)) {
                    files.add(file);
                }
            }
        } catch (IOException ignored) {
        }
        files.sort(Comparator.comparing(path -> path.getFileName().toString()));
        return files;
    }

    private static String pendingOperationId(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".json") ? name.substring(0, name.length() - 5) : name;
    }

    private Map<String, Object> readPendingFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
            return null;
        }
        Map<String, Object> map;
        try {
            map = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
        } catch (Exception parseFailure) {
            return null;
        }
        if (!JOURNAL_SCHEMA.equals(string(map.get("schema")))
                || string(map.get("operationId")).isBlank()) {
            return null;
        }
        return new LinkedHashMap<>(map);
    }

    private DiskState readDisk(String relative) throws IOException {
        if (!SnapshotPathPolicy.validateRelativePath(relative).isEmpty()) {
            throw new IOException("路径不安全: " + SnapshotPathPolicy.validateRelativePath(relative));
        }
        if (SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, relative)) {
            throw new IOException("路径受保护或已排除: " + relative);
        }
        Path target = SnapshotPathPolicy.resolveSafe(projectRoot, relative);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return DiskState.absent();
        }
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("目标路径是目录，与文件冲突: " + relative);
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("目标路径不是普通文件: " + relative);
        }
        byte[] bytes = Files.readAllBytes(target);
        return new DiskState(true, true, sha256Bytes(bytes));
    }

    private record DiskState(boolean exists, boolean regular, String sha256) {
        static DiskState absent() {
            return new DiskState(false, false, "");
        }

        boolean matches(WorkspaceRestorePlanner.FileState expected) {
            if (expected == null) {
                return false;
            }
            if (!expected.exists()) {
                return !exists;
            }
            return exists && regular && sha256.equalsIgnoreCase(expected.sha256());
        }
    }

    private record PlannedOutcome(String path, WorkspaceRestorePlanner.Action action,
                                  WorkspaceRestorePlanner.FileState before,
                                  boolean beforeExists, String beforeSha256, String afterSha256) {
        static PlannedOutcome from(WorkspaceRestorePlanner.PlannedChange change) {
            return new PlannedOutcome(change.path(), change.action(), change.before(),
                    change.before().exists(), change.before().sha256(), change.after().sha256());
        }
    }

    private static List<Map<String, Object>> mapList(Object value) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> map) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        copy.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                    result.add(copy);
                }
            }
        }
        return result;
    }

    private static String string(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static boolean bool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value != null && "true".equalsIgnoreCase(String.valueOf(value).trim());
    }

    private static long longValue(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? fallback : Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String normalizedRoot(Path root) {
        return root.toAbsolutePath().normalize().toString();
    }

    private static String lockKeyString(Path path) {
        String normalized = path.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("dos")) {
            normalized = normalized.toLowerCase(Locale.ROOT);
        }
        return normalized;
    }

    private static long propertyLong(String key, long fallback) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String shortNode(SessionTreeIndex.NodeRef ref) {
        return ref == null ? "?" : SessionTreeIndex.shortId(ref.nodeId());
    }

    private static String safeMessage(Throwable failure) {
        if (failure == null) {
            return "";
        }
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private static String sha256Bytes(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(bytes);
            StringBuilder hex = new StringBuilder(hashed.length * 2);
            for (byte b : hashed) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Text(String text) {
        return sha256Bytes(text.getBytes(StandardCharsets.UTF_8));
    }
}
