package com.simplecli.snapshot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.agent.Agent;
import com.simplecli.history.BranchSummaries;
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
    public static volatile java.util.function.BiConsumer<String, String> testBeforeFileApplyHook;
    public static volatile java.util.function.BiConsumer<String, String> testAfterFileAppliedHook;
    public static volatile java.util.function.Consumer<String> testBeforeCheckpointHook;
    public static volatile java.util.function.Consumer<String> testAfterCommitHook;
    /** 启动扫描开始后、读取目录前的暂停点：测试“检查尚未完成时后台任务不得领取”。 */
    public static volatile Runnable testBeforePendingScanHook;
    /** 枚举待恢复目录前注入 IOException 的故障点（模拟权限拒绝/目录不可读）。 */
    public static volatile java.util.function.Supplier<IOException> testPendingListingFailureHook;
    /** 枚举待恢复目录每条记录时的故障点（可抛 DirectoryIteratorException 模拟中途失败）。 */
    public static volatile java.util.function.Consumer<Path> testPendingEnumerationEntryHook;
    /** 删除待恢复记录文件前注入 IOException 的故障点（模拟清理失败，验证证据保留与可重试）。 */
    public static volatile java.util.function.Supplier<IOException> testCleanupPendingFailureHook;
    /** 受限撤销逐个路径补偿前的故障点（用于模拟补偿途中再次中断，验证重启幂等继续）。 */
    public static volatile java.util.function.Consumer<String> testBeforeUndoFileHook;
    public static volatile boolean testSkipCompensation;
    public static final class SimulatedCrash extends Error {
        public SimulatedCrash(String message) {
            super(message);
        }
    }

    public static void resetTestHooks() {
        testBeforeFileApplyHook = null;
        testAfterFileAppliedHook = null;
        testBeforeCheckpointHook = null;
        testAfterCommitHook = null;
        testBeforePendingScanHook = null;
        testPendingListingFailureHook = null;
        testPendingEnumerationEntryHook = null;
        testCleanupPendingFailureHook = null;
        testBeforeUndoFileHook = null;
        testSkipCompensation = false;
        PendingDirectoryInspector.resetTestHooks();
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

    /**
     * 待恢复记录扫描的三态结论与诊断。不要以输出字符串、文件数量或布尔值决定能否运行。
     */
    public enum PendingScanState {
        /** 待处理目录尚未创建，或完整扫描核验后已无未完成记录。 */
        CLEAN,
        /** 完整扫描成功，存在需用户处理的有效操作。 */
        PENDING,
        /** 无法确定目录、条目、来源日志或必要元数据是否可信；保留可读条目并显示错误。 */
        FAILED
    }

    /** 单个待恢复记录的只读检查结果。 */
    public record PendingRecordStatus(
            String operationId,
            String fileStatus,        // ok / corrupt / unreadable / missing / not-a-file / id-mismatch
            String projectMatch,      // "" 表示匹配本项目；否则为拒绝原因
            String sourceStatus,     // COMMITTED / ABORTED / UNCOMMITTED / UNKNOWN / unknown:<reason>
            String recordStatus,      // prepared/started/applying/... 或读取失败说明
            long createdAtMillis,
            int changeCount,
            String backupDir,         // 受控目录内的备份路径（仅展示）
            boolean backupAvailable,
            List<String> diagnostics,
            List<String> changedPaths,   // 相对路径：相对 before 已改动的文件（只读核对）
            String backupText) {         // 私有目录/PRE_RESTORE 标识（不打印正文或密钥）
    }

    /** 完整扫描结论：状态、有效条目、未解决 ID、诊断原因。 */
    public record PendingScan(PendingScanState state,
                              List<PendingRecordStatus> records,
                              List<String> unresolvedOperationIds,
                              List<String> diagnostics) {
        public static PendingScan clean() {
            return new PendingScan(PendingScanState.CLEAN, List.of(), List.of(), List.of());
        }

        public boolean hasPending() {
            return !records.isEmpty();
        }

        public List<String> pendingOperationIds() {
            return records.stream().map(PendingRecordStatus::operationId).toList();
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
        return apply(agent, plan, null);
    }

    /**
     * 带可选分支摘要的联动恢复：摘要在锁外由调用方生成好，锁内重新核验后，
     * 在最终 tree_switch 检查点里把同一份摘要合入目标视图；不在锁内重新生成，也不提前写检查点。
     */
    public ApplyResult apply(Agent agent, WorkspaceRestorePlanner.Plan plan,
                             BranchSummaries.SummaryAttachment branchSummary) throws IOException {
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
                    () -> executeUnderLock(agent, plan, activity, branchSummary));
        } catch (IOException | RuntimeException failure) {
            return ApplyResult.failure("无法取得安全独占或执行恢复失败，未修改任何文件: "
                    + safeMessage(failure));
        } finally {
            activity.exitRestore();
        }
    }

    private ApplyResult executeUnderLock(Agent agent, WorkspaceRestorePlanner.Plan previewPlan,
                                        WorkspaceActivity activity,
                                        BranchSummaries.SummaryAttachment branchSummary) {
        String operationId = previewPlan.operationId();
        Path preparedBackupDir = null;
        Map<String, Object> pending = null;
        List<PlannedOutcome> attempted = new ArrayList<>();
        List<Path> createdDirs = new ArrayList<>();
        boolean startedEventWritten = false;
        boolean fileTouched = false;
        boolean resultDetermined = false;
        try {
            // 锁内再核对磁盘：其他进程可能在启动检查之后留下了待恢复记录。
            String diskPending = WorkspaceActivityAccess.diskAdmissionDeniedReason(projectRoot);
            if (diskPending != null) {
                activity.markPendingBlocked(diskPending);
                return ApplyResult.failure("检测到其他进程留下的待恢复记录，拒绝新的联动恢复: " + diskPending);
            }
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
            if (branchSummary != null && !freshIndex.selectedRef().equals(branchSummary.sourceRef())) {
                return ApplyResult.failure("生成摘要后当前选中节点已变化，已拒绝联动恢复，未修改任何文件");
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
                    fresh.targetRef(), fresh.projection(), operationId, branchSummary);
            if (checkpoint.success()) {
                resultDetermined = true;
                java.util.function.Consumer<String> commitHook = testAfterCommitHook;
                if (commitHook != null) {
                    // 模拟提交检查点成功后、清理待恢复记录前进程退出。
                    commitHook.accept(operationId);
                }
                String cleanupError = cleanupSettled(operationId, preparedBackupDir, activity);
                if (cleanupError != null) {
                    return ApplyResult.uncertain("联动恢复已完成（检查点已提交），但"
                            + cleanupError + "；待恢复记录仍会阻塞后续任务，请执行 /recovery rescan 收尾");
                }
                return ApplyResult.ok("联动恢复完成，已提交切换检查点并核对目标文件");
            }
            TreeSession.OperationLookup commitLookup = session.findOperation(operationId,
                    ConversationLedger.VIEW_CHECKPOINT_EVENT, "tree_switch");
            if (commitLookup == TreeSession.OperationLookup.FOUND
                    && !session.operationUncertain(operationId)) {
                resultDetermined = true;
                String cleanupError = cleanupSettled(operationId, preparedBackupDir, activity);
                if (cleanupError != null) {
                    return ApplyResult.uncertain("恢复检查点已写入，但"
                            + cleanupError + "；请执行 /recovery rescan 收尾");
                }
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
                    String cleanupError = cleanupSettled(operationId, preparedBackupDir, activity);
                    if (cleanupError != null) {
                        return ApplyResult.uncertain("恢复检查点已提交，异常后按操作 ID 重新读取确认，但"
                                + cleanupError + "；请执行 /recovery rescan 收尾");
                    }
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
        String cleanupError = cleanupSettled(operationId, backupDir, activity);
        if (cleanupError != null) {
            return new ApplyResult(false, true, true,
                    reason + "；已按反向顺序补偿本次写入的文件，但"
                            + cleanupError + "；请执行 /recovery rescan 收尾");
        }
        return ApplyResult.compensated(reason + "；已按反向顺序补偿本次写入的文件");
    }

    /**
     * 收尾已确认结束的记录与私有备份。先删记录，记录删除成功后才删备份：
     * 避免留下“记录仍在、备份已删”的未决状态。返回 null 表示清理完成，否则返回可诊断错误。
     */
    private String cleanupSettled(String operationId, Path backupDir, WorkspaceActivity activity) {
        String recordError = cleanupPendingFile(operationId);
        String backupError = null;
        if (recordError == null) {
            backupError = cleanupDirChecked(backupDir);
        }
        refreshPendingBlocked(activity);
        if (recordError != null) {
            return "清理待恢复记录失败（" + recordError + "），备份已保留";
        }
        if (backupError != null) {
            return "记录已清理，但备份清理失败（" + backupError + "）";
        }
        return null;
    }

    /**
     * 统一的解除阻塞判定：完整复扫为 CLEAN 才放行。
     * 扫描结论按版本和阻塞代数提交：扫描失败或并发的更新阻塞优先，较早的空扫描不能解除保护。
     */
    private void refreshPendingBlocked(WorkspaceActivity activity) {
        WorkspaceActivity.StateStamp stamp = activity.stateStamp();
        try {
            PendingScan scan = scanPendingRecords();
            WorkspaceActivity.ScanState state;
            String diagnostic;
            switch (scan.state()) {
                case CLEAN -> {
                    state = WorkspaceActivity.ScanState.CLEAN;
                    diagnostic = "";
                }
                case PENDING -> {
                    state = WorkspaceActivity.ScanState.PENDING;
                    diagnostic = "存在未处理的会话树文件恢复记录（"
                            + String.join(", ", scan.pendingOperationIds())
                            + "），已暂停新的写入和恢复；请用 /recovery 查看并显式确认处理";
                }
                default -> {
                    state = WorkspaceActivity.ScanState.FAILED;
                    diagnostic = scan.diagnostics().isEmpty()
                            ? "待恢复记录状态无法确认，已暂停写入；请执行 /recovery rescan"
                            : String.join("; ", scan.diagnostics());
                }
            }
            activity.applyLiveScanState(stamp, state, diagnostic);
        } catch (IOException | RuntimeException failure) {
            activity.applyLiveScanState(stamp, WorkspaceActivity.ScanState.FAILED,
                    "无法确认待恢复记录状态（" + safeMessage(failure)
                            + "），已暂停写入；请执行 /recovery rescan");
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

    /** 删除待恢复记录文件；返回 null 表示成功（含本来就不存在），否则返回错误原因。 */
    private String cleanupPendingFile(String operationId) {
        try {
            if (operationId == null || operationId.isBlank()
                    || !operationId.matches("[A-Za-z0-9_-]+")) {
                return "operationId 不合法，未删除记录";
            }
            Path file = pendingDir.resolve(operationId + ".json").normalize();
            if (file.getParent() == null || !file.getParent().equals(pendingDir)) {
                return "记录路径不在受控目录内，未删除";
            }
            java.util.function.Supplier<IOException> cleanupFailure = testCleanupPendingFailureHook;
            if (cleanupFailure != null) {
                IOException injected = cleanupFailure.get();
                if (injected != null) {
                    throw injected;
                }
            }
            Files.deleteIfExists(file);
            return null;
        } catch (IOException | RuntimeException failure) {
            return safeMessage(failure);
        }
    }

    /** 删除私有备份目录；返回 null 表示成功（含不存在），否则返回错误原因。 */
    private String cleanupDirChecked(Path dir) {
        if (dir == null) {
            return null;
        }
        Path normalized = dir.toAbsolutePath().normalize();
        if (!normalized.startsWith(backupRoot) || normalized.equals(backupRoot)) {
            return "备份路径不在受控目录内，未删除";
        }
        try {
            if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            if (SnapshotPathPolicy.isSymlinkOrReparse(normalized)) {
                return "备份目录是不安全链接，未删除";
            }
            try (var walk = Files.walk(normalized)) {
                List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
                for (Path path : paths) {
                    Files.deleteIfExists(path);
                }
            }
            return null;
        } catch (IOException | RuntimeException failure) {
            return safeMessage(failure);
        }
    }

    private void cleanupDirQuietly(Path dir) {
        cleanupDirChecked(dir);
    }

    // === 崩溃恢复与显式受限撤销 ===

    /**
     * 只读完整扫描：不创建仓库、不写文件、不清理备份、不解锁。
     * 目录无法确认、条目损坏、来源日志不可读或结果不确定时返回 FAILED，绝不当成 CLEAN。
     */
    public PendingScan scanPendingRecords() throws IOException {
        List<PendingRecordStatus> records = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        PendingDirListing listing;
        try {
            listing = listPendingFilesChecked();
        } catch (IOException enumerationFailure) {
            String detail = safeMessage(enumerationFailure);
            diagnostics.add(detail.startsWith("待恢复记录目录无法读取")
                    ? detail : "待恢复记录目录无法读取: " + detail);
            return new PendingScan(PendingScanState.FAILED, List.of(), List.of(),
                    List.copyOf(diagnostics));
        }
        for (PendingDirProblem problem : listing.problems()) {
            unresolved.add(problem.operationId());
            diagnostics.add(problem.diagnostic());
        }
        for (Path file : listing.files()) {
            String fileOperationId = pendingOperationId(file);
            try {
                PendingReadOutcome outcome = readPendingChecked(file);
                if (outcome.pending() == null) {
                    unresolved.add(fileOperationId);
                    diagnostics.add(fileOperationId + ": " + outcome.error());
                    records.add(outcome.partialStatus() != null
                            ? outcome.partialStatus()
                            : corruptStatus(fileOperationId, outcome.error()));
                    continue;
                }
                Map<String, Object> pending = outcome.pending();
                PendingRecordStatus status = describePendingRecord(pending, file, fileOperationId);
                records.add(status);
                if (!status.projectMatch().isEmpty()) {
                    // 记录项目根/版本不匹配或损坏：不可信，保留可读条目但不当作本项目的有效操作。
                    unresolved.add(fileOperationId);
                    diagnostics.add(fileOperationId + ": " + status.projectMatch()
                            + (status.diagnostics().isEmpty() ? ""
                            : "（" + String.join("; ", status.diagnostics()) + "）"));
                    continue;
                }
                String source = status.sourceStatus();
                if ("UNCOMMITTED".equals(source)) {
                    continue; // 有效的未提交操作：PENDING，等待用户查看和显式受限撤销
                }
                if ("UNKNOWN".equals(source) || source.startsWith("unknown")) {
                    unresolved.add(fileOperationId);
                    diagnostics.add(fileOperationId
                            + ": 来源会话日志不可读或提交结果不确定（UNKNOWN），不能当成未提交");
                    continue;
                }
                if ("COMMITTED".equals(source) || "ABORTED".equals(source)) {
                    String side = "COMMITTED".equals(source) ? "after" : "before";
                    List<String> mismatch = verifyAllChanges(pending, side);
                    if (!mismatch.isEmpty()) {
                        unresolved.add(fileOperationId);
                        diagnostics.add(fileOperationId + ": 记录显示已"
                                + ("after".equals(side) ? "提交" : "中止")
                                + "，但磁盘与目标不一致: " + String.join(", ", mismatch)
                                + "；保留记录与备份，不会自动重做或覆盖");
                    }
                    continue; // 磁盘匹配的已结束记录等待收尾（PENDING，启动/重扫时幂等清理）
                }
                unresolved.add(fileOperationId);
                diagnostics.add(fileOperationId + ": 无法识别的来源状态（" + source + "）");
            } catch (IOException | RuntimeException perFileFailure) {
                unresolved.add(fileOperationId);
                diagnostics.add(fileOperationId + ": 读取待恢复记录失败（"
                        + safeMessage(perFileFailure) + "）");
                records.add(corruptStatus(fileOperationId, "读取待恢复记录失败"));
            }
        }
        // 有效记录与损坏记录并存：整体 FAILED，保留可读条目并显示具体错误。
        if (!unresolved.isEmpty()) {
            return new PendingScan(PendingScanState.FAILED, List.copyOf(records),
                    List.copyOf(unresolved), List.copyOf(diagnostics));
        }
        if (records.isEmpty()) {
            return PendingScan.clean();
        }
        return new PendingScan(PendingScanState.PENDING, List.copyOf(records),
                List.of(), List.copyOf(diagnostics));
    }

    private PendingRecordStatus corruptStatus(String operationId, String error) {
        return new PendingRecordStatus(operationId, "corrupt", "记录损坏，无法信任",
                "UNKNOWN", "", 0L, 0, "", false,
                List.of("损坏记录已保留，未显示正文；请人工核对或修复后 /recovery rescan"),
                List.of(), "");
    }

    /** 扫描结果中额外列出待用户处理的 UNCOMMITTED/UNKNOWN 操作 ID（兼容旧调用方字段语义）。 */
    private static List<String> compatUnresolved(PendingScan scan) {
        List<String> unresolved = new ArrayList<>(scan.unresolvedOperationIds());
        for (PendingRecordStatus record : scan.records()) {
            if (!record.projectMatch().isEmpty()) {
                continue;
            }
            String source = record.sourceStatus();
            if (("UNCOMMITTED".equals(source) || "UNKNOWN".equals(source) || source.startsWith("unknown"))
                    && !unresolved.contains(record.operationId())) {
                unresolved.add(record.operationId());
            }
        }
        return List.copyOf(unresolved);
    }

    private PendingRecordStatus describePendingRecord(Map<String, Object> pending,
                                                      Path file, String fileOperationId) {
        List<String> diagnostics = new ArrayList<>();
        String internalOperationId = string(pending.get("operationId"));
        String fileStatus = "ok";
        if (!fileOperationId.equals(internalOperationId)) {
            fileStatus = "id-mismatch";
            diagnostics.add("文件名与记录内部 operationId 不一致: " + fileOperationId
                    + " != " + internalOperationId);
        }
        String projectMatch = "";
        String root = string(pending.get("projectRoot"));
        if (root.isEmpty()) {
            projectMatch = "记录缺少项目根";
        } else if (!normalizedRoot(Path.of(root)).equals(projectRoot.toString())) {
            projectMatch = "记录属于其他项目";
        }
        String schema = string(pending.get("schema"));
        if (!JOURNAL_SCHEMA.equals(schema)) {
            diagnostics.add("未知 schema 版本: " + schema);
            if (projectMatch.isEmpty()) {
                projectMatch = "记录 schema 不受支持";
            }
        }
        String recordStatus = string(pending.get("status"));
        long createdAt = longValue(pending.get("createdAtMillis"), 0L);
        List<Map<String, Object>> changes = mapList(pending.get("changes"));
        if (changes.isEmpty()) {
            diagnostics.add("变更清单为空");
        }
        Path backupDir = backupDirFromPending(pending);
        boolean backupAvailable = false;
        String backupDirText = backupDir == null ? "（无）" : backupDir.toString();
        if (backupDir != null) {
            try {
                readBackupManifest(backupDir);
                backupAvailable = true;
            } catch (IOException backupFailure) {
                diagnostics.add("私有备份不可用: " + safeMessage(backupFailure));
            }
        } else if (beforeExistsInChanges(changes)) {
            diagnostics.add("记录未提供受控备份目录");
        }
        String sourceStatus = sourceOperationStatus(pending);
        List<String> changedPaths = changedPathsAgainstBefore(pending);
        return new PendingRecordStatus(fileOperationId, fileStatus, projectMatch,
                sourceStatus, recordStatus, createdAt, changes.size(),
                backupDirText, backupAvailable, List.copyOf(diagnostics),
                List.copyOf(changedPaths), rowText(backupLocation(pending)));
    }

    private static boolean beforeExistsInChanges(List<Map<String, Object>> changes) {
        for (Map<String, Object> change : changes) {
            if (bool(change.get("beforeExists"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 启动扫描：识别未完成记录，收尾已确认结束（COMMITTED 匹配 after /
     * ABORTED 匹配 before）的操作，其余阻塞。收尾在恢复互斥与跨进程独占下进行。
     */
    public ScanResult scanPendingOnStartup(Agent agent) {
        WorkspaceActivity activity = WorkspaceActivity.forRoot(projectRoot);
        activity.beginStartupScan();
        long version = activity.scanVersionSnapshot();
        try {
            Runnable pause = testBeforePendingScanHook;
            if (pause != null) {
                pause.run();
            }
            return scanPendingOnStartupCommitted(agent, activity, version);
        } catch (IOException | RuntimeException scanFailure) {
            activity.failStartupScan(version, "启动扫描失败: " + safeMessage(scanFailure));
            return new ScanResult("⚠ 启动扫描失败，已保持阻塞: " + safeMessage(scanFailure)
                    + "\n   请修复后执行 /recovery rescan\n", List.of(), List.of());
        }
    }

    private ScanResult scanPendingOnStartupCommitted(Agent agent, WorkspaceActivity activity,
                                                      long version) throws IOException {
        PendingScan scan = scanPendingRecords();
        if (scan.state() == PendingScanState.FAILED) {
            String out = renderPendingScan(scan, "扫描不完整，已保持阻塞");
            activity.commitScanResult(version, WorkspaceActivity.ScanState.FAILED,
                    scan.diagnostics().isEmpty()
                            ? "无法确认待恢复记录状态，已暂停写入；请执行 /recovery rescan"
                            : String.join("; ", scan.diagnostics()));
            return new ScanResult(out, scan.pendingOperationIds(), compatUnresolved(scan));
        }
        if (scan.state() == PendingScanState.CLEAN) {
            activity.commitScanResult(version, WorkspaceActivity.ScanState.CLEAN, "");
            return new ScanResult("", List.of(), List.of());
        }
        // PENDING：先尝试收尾已确认结束的记录（磁盘已核对为 after/before），再复扫一次决定最终状态。
        StringBuilder out = new StringBuilder();
        for (PendingRecordStatus record : scan.records()) {
            if (!record.projectMatch().isEmpty() || record.changeCount() == 0) {
                continue;
            }
            String source = record.sourceStatus();
            if ("COMMITTED".equals(source) || "ABORTED".equals(source)) {
                ApplyResult settled = settleConfirmedOperationUnderLock(agent,
                        record.operationId(), source, activity);
                out.append("   - ").append(record.operationId()).append(": ")
                        .append(settled.message()).append('\n');
            }
        }
        PendingScan after = scanPendingRecords();
        String diagnostic;
        switch (after.state()) {
            case CLEAN -> diagnostic = "";
            case PENDING -> diagnostic = "存在未处理的会话树文件恢复记录（"
                    + String.join(", ", after.pendingOperationIds())
                    + "），已暂停新的写入和恢复；请用 /recovery 查看并显式确认处理";
            default -> diagnostic = after.diagnostics().isEmpty()
                    ? "待恢复记录状态无法确认，已暂停写入；请执行 /recovery rescan"
                    : String.join("; ", after.diagnostics());
        }
        activity.commitScanResult(version,
                after.state() == PendingScanState.CLEAN ? WorkspaceActivity.ScanState.CLEAN
                        : after.state() == PendingScanState.PENDING
                        ? WorkspaceActivity.ScanState.PENDING : WorkspaceActivity.ScanState.FAILED,
                diagnostic);
        String render = renderPendingScan(after, null);
        if (out.length() > 0) {
            render = out + render;
        }
        return new ScanResult(render, after.pendingOperationIds(), compatUnresolved(after));
    }

    /** 渲染扫描结论；reason 非空时附在开头（只读，不修改任何状态）。 */
    public String renderPendingScan(PendingScan scan, String reason) {
        if (scan.state() == PendingScanState.CLEAN) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        if (reason != null && !reason.isBlank()) {
            out.append("⚠ ").append(reason).append('\n');
        }
        out.append("⚠ 发现 ").append(scan.records().size()).append(" 条待处理的会话树文件恢复记录：\n");
        for (PendingRecordStatus record : scan.records()) {
            out.append("   - ").append(record.operationId())
                    .append(": 来源状态 ").append(record.sourceStatus())
                    .append(" · 记录状态 ").append(record.recordStatus().isEmpty() ? "?" : record.recordStatus())
                    .append(" · 影响 ").append(record.changeCount()).append(" 个文件")
                    .append(record.backupAvailable() ? " · 备份可用" : " · 备份缺失").append('\n');
            for (String diagnostic : record.diagnostics()) {
                out.append("     · ").append(diagnostic).append('\n');
            }
            if (!record.projectMatch().isEmpty()) {
                out.append("     · ").append(record.projectMatch()).append('\n');
            }
            String source = record.sourceStatus();
            if ("UNCOMMITTED".equals(source) || "UNKNOWN".equals(source)
                    || source.startsWith("unknown")) {
                out.append("     已改动/待核对路径: ")
                        .append(record.changedPaths().isEmpty() ? "（无法确认）"
                                : String.join(", ", record.changedPaths())).append('\n');
                out.append("     备份: ")
                        .append(record.backupText().isEmpty() ? "（无）" : record.backupText()).append('\n');
            }
        }
        for (String unresolved : scan.unresolvedOperationIds()) {
            out.append("   - ").append(unresolved).append(": 记录无法读取或校验，已保留\n");
        }
        for (String diagnostic : scan.diagnostics()) {
            out.append("   ⚠ ").append(diagnostic).append('\n');
        }
        if (scan.state() == PendingScanState.FAILED) {
            out.append("   扫描不完整：仅可只读查看（/recovery、/recovery inspect <ID>）或重扫（/recovery rescan）；")
                    .append("修复目录权限或人工处理后重扫，未确认前不能开始新任务\n");
        } else {
            out.append("   处理: 不会自动重做；请先 /recovery inspect <ID> 核对，")
                    .append("再 /recovery undo <ID> 在本地确认后受限撤销（只撤销仍等于本次写入结果的路径）\n");
        }
        return out.toString();
    }

    /**
     * 收尾一条已确认结束（COMMITTED 且磁盘匹配 after / ABORTED 且匹配 before）的记录。
     * 在恢复互斥 + 跨进程独占下重新读取记录、核对来源和磁盘；不与进行中的恢复并发。
     */
    private ApplyResult settleConfirmedOperationUnderLock(Agent agent, String operationId,
                                                          String source,
                                                          WorkspaceActivity activity) {
        if (!activity.tryEnterRecovery(idleTimeoutMillis, true)) {
            return ApplyResult.failure("当前有任务或另一恢复操作在进行，跳过本次收尾（未修改任何文件）");
        }
        try {
            try {
                snapshotService.awaitIdle();
            } catch (Exception waitFailure) {
                return ApplyResult.failure("等待异步快照退出失败: " + safeMessage(waitFailure));
            }
            return WriteCoordinator.forRoot(projectRoot).withWorkspaceExclusiveLock(lockTimeoutMillis,
                    () -> settleUnderLock(operationId, source, activity));
        } catch (IOException | RuntimeException failure) {
            return ApplyResult.failure("收尾获取安全独占失败: " + safeMessage(failure));
        } finally {
            activity.exitRestore();
        }
    }

    private ApplyResult settleUnderLock(String operationId, String source,
                                        WorkspaceActivity activity) throws IOException {
        PendingReadOutcome outcome = readPendingChecked(
                pendingDir.resolve(operationId + ".json"));
        if (outcome.pending() == null) {
            return ApplyResult.failure("锁内重读记录失败，保留记录与备份: " + outcome.error());
        }
        Map<String, Object> pending = outcome.pending();
        String root = string(pending.get("projectRoot"));
        if (!root.isEmpty() && !normalizedRoot(Path.of(root)).equals(projectRoot.toString())) {
            return ApplyResult.failure("记录不属于当前项目，未修改任何文件");
        }
        String freshSource = sourceOperationStatus(pending);
        if (!freshSource.equals(source)) {
            return ApplyResult.failure("锁内来源状态与扫描时不一致（" + source + " -> "
                    + freshSource + "），保留记录与备份");
        }
        String side = "COMMITTED".equals(freshSource) ? "after" : "before";
        List<String> mismatch = verifyAllChanges(pending, side);
        if (!mismatch.isEmpty()) {
            return ApplyResult.failure("记录显示已" + ("after".equals(side) ? "提交" : "中止")
                    + "，但磁盘与目标不一致: " + String.join(", ", mismatch)
                    + "；保留记录与备份，不会自动重做或覆盖");
        }
        String cleanupError = cleanupSettled(operationId, backupDirFromPending(pending), activity);
        if (cleanupError != null) {
            return ApplyResult.failure("已确认结束且文件符合要求，但" + cleanupError
                    + "；请执行 /recovery rescan 重试收尾");
        }
        return ApplyResult.ok("已" + ("after".equals(side) ? "提交" : "中止") + "且文件符合"
                + ("after".equals(side) ? "目标" : "原状") + "，已幂等清理记录和备份");
    }

    /**
     * 对未提交的待恢复操作执行显式确认后的受限撤销；committed 记录只做幂等收尾。
     * 第二次调用已处理完的记录时直接返回已收尾，不重复改文件。
     * 生产入口必须传入 {@link UndoConfirmation}（绑定预览指纹的一次性确认对象），
     * 不能只传裸 true；{@code confirmUndo} 版本仅供既有测试兼容。
     */
    public ApplyResult recoverPendingWithUndo(Agent agent, String operationId, boolean confirmUndo) {
        if (!confirmUndo) {
            return ApplyResult.failure("需要显式确认才能执行受限撤销；未修改任何文件");
        }
        return recoverPendingWithUndo(agent, operationId,
                UndoConfirmation.alwaysValid(operationId));
    }

    /** 撤销的一次性确认对象：预览时绑定记录/路径指纹，锁内复验，要素变化整次取消。 */
    public static class UndoConfirmation {
        private final String operationId;
        private final String recordFingerprint;
        private final String sourceStatusAtPreview;
        private final String backupDirAtPreview;
        private final Map<String, String> pathFingerprints;

        private UndoConfirmation(String operationId, String recordFingerprint,
                                 String sourceStatusAtPreview, String backupDirAtPreview,
                                 Map<String, String> pathFingerprints) {
            this.operationId = operationId;
            this.recordFingerprint = recordFingerprint;
            this.sourceStatusAtPreview = sourceStatusAtPreview;
            this.backupDirAtPreview = backupDirAtPreview;
            this.pathFingerprints = Map.copyOf(pathFingerprints);
        }

        static UndoConfirmation alwaysValid(String operationId) {
            return new AlwaysValidUndoConfirmation(operationId);
        }

        static UndoConfirmation of(String operationId, Map<String, Object> pendingRead,
                                   String sourceStatus, Path backupDir,
                                   Map<String, String> pathFingerprints) {
            Map<String, String> sorted = new java.util.TreeMap<>();
            sorted.putAll(pathFingerprints);
            return new UndoConfirmation(operationId,
                    pendingFingerprint(pendingRead), sourceStatus,
                    backupDir == null ? "" : backupDir.toString(), sorted);
        }

        private static String pendingFingerprint(Map<String, Object> pendingRead) {
            try {
                byte[] canonical = JSON.writeValueAsBytes(pendingRead);
                return sha256Bytes(canonical);
            } catch (Exception failure) {
                return "unreadable";
            }
        }

        String operationId() {
            return operationId;
        }

        /** 锁内复验：记录内容指纹变化则预览过期。 */
        boolean isStale(Map<String, Object> pendingRead) {
            return !pendingFingerprint(pendingRead).equals(recordFingerprint);
        }

        /** 锁内复验：记录内容或任一涉及路径的当前指纹变化则整次取消。 */
        boolean isStale(Map<String, Object> pendingRead, Map<String, String> currentPathFingerprints) {
            if (isStale(pendingRead)) {
                return true;
            }
            Map<String, String> sorted = new java.util.TreeMap<>();
            if (currentPathFingerprints != null) {
                sorted.putAll(currentPathFingerprints);
            }
            return !sorted.equals(pathFingerprints);
        }

        String sourceStatusAtPreview() {
            return sourceStatusAtPreview;
        }
    }

    /** 旧测试兼容的确认对象：跳过指纹复验。 */
    static final class AlwaysValidUndoConfirmation extends UndoConfirmation {
        AlwaysValidUndoConfirmation(String operationId) {
            super(operationId, "", "", "", Map.of());
        }

        @Override
        boolean isStale(Map<String, Object> pendingRead) {
            return false;
        }

        @Override
        boolean isStale(Map<String, Object> pendingRead, Map<String, String> currentPathFingerprints) {
            return false;
        }
    }

    /** 生成撤销预览（只读）：列出恢复、移除、已还原、外部修改和无法判定的路径。 */
    public record UndoPreview(String operationId, String sourceStatus, String render,
                              boolean allowed, String blockReason,
                              UndoConfirmation confirmation) {
    }

    /** 只读列出当前项目的待恢复记录概要（不创建、不清理、不解锁）。 */
    public PendingScan listPendingOverview() throws IOException {
        return scanPendingRecords();
    }

    /** 只读查看单条待恢复记录详情。不打印文件正文或密钥。 */
    public String inspectPendingRecord(String operationId) {
        if (operationId == null || !operationId.matches("[A-Za-z0-9_-]+")) {
            return "❌ 操作 ID 不合法: " + operationId + "\n   用法: /recovery inspect <operationId>\n";
        }
        PendingReadOutcome outcome;
        try {
            outcome = readPendingChecked(pendingDir.resolve(operationId + ".json"));
        } catch (IOException | RuntimeException readFailure) {
            return "❌ 读取待恢复记录失败: " + safeMessage(readFailure) + "\n";
        }
        if (outcome.pending() == null) {
            return "❌ " + outcome.error() + "\n   用 /recovery 查看当前记录列表\n";
        }
        Map<String, Object> pending = outcome.pending();
        StringBuilder out = new StringBuilder();
        out.append("🔍 待恢复记录 ").append(operationId).append('\n');
        String root = string(pending.get("projectRoot"));
        out.append("   项目根: ").append(root.isEmpty() ? "（缺失）" : root);
        if (!root.isEmpty() && !normalizedRoot(Path.of(root)).equals(projectRoot.toString())) {
            out.append("（不属于当前项目）");
        }
        out.append('\n');
        out.append("   来源会话: ").append(string(pending.get("sourceSessionId")).isEmpty()
                ? "（缺失）" : string(pending.get("sourceSessionId"))).append('\n');
        out.append("   来源状态: ").append(sourceOperationStatus(pending)).append('\n');
        out.append("   记录状态: ").append(string(pending.get("status"))).append('\n');
        long created = longValue(pending.get("createdAtMillis"), 0L);
        out.append("   创建时间: ").append(created <= 0 ? "（未知）"
                : java.time.Instant.ofEpochMilli(created).toString()).append('\n');
        out.append("   PRE_RESTORE 备份提交: ")
                .append(string(pending.get("backupCommitId")).isEmpty()
                        ? "（无）" : string(pending.get("backupCommitId"))).append('\n');
        out.append("   私有备份目录: ")
                .append(string(pending.get("privateBackupDir")).isEmpty()
                        ? "（无）" : string(pending.get("privateBackupDir"))).append('\n');
        Path inspectedBackup = backupDirFromPending(pending);
        String backupAvailability;
        if (inspectedBackup == null) {
            backupAvailability = "不可用（记录未提供或不在受控备份目录内）";
        } else {
            try {
                readBackupManifest(inspectedBackup);
                backupAvailability = "可用";
            } catch (IOException | RuntimeException backupFailure) {
                backupAvailability = "不可用（" + safeMessage(backupFailure) + "）";
            }
        }
        out.append("   私有备份可用性: ").append(backupAvailability).append('\n');
        List<Map<String, Object>> changes = mapList(pending.get("changes"));
        out.append("   受影响路径（").append(changes.size()).append("）:\n");
        for (Map<String, Object> change : changes) {
            String path = string(change.get("path"));
            String action = string(change.get("action"));
            boolean beforeExists = bool(change.get("beforeExists"));
            boolean afterExists = bool(change.get("afterExists"));
            String classification;
            try {
                DiskState disk = readDisk(path);
                if (beforeMatches(disk, beforeExists, string(change.get("beforeSha256")))) {
                    classification = "已等于原状";
                } else if (disk.exists && disk.regular
                        && disk.sha256.equalsIgnoreCase(string(change.get("afterSha256")))) {
                    classification = "仍等于本次写入结果（可撤销）";
                } else {
                    classification = "存在外部修改（不会覆盖）";
                }
            } catch (IOException | RuntimeException unsafe) {
                classification = "状态无法安全读取";
            }
            out.append("     · ").append(action).append(' ').append(path)
                    .append("  原文件=").append(beforeExists ? "存在" : "不存在")
                    .append(" · 目标=").append(afterExists ? "存在" : "删除")
                    .append(" · 磁盘=").append(classification).append('\n');
        }
        List<String> applied = mapList(pending.get("applied")).stream()
                .map(item -> string(item.get("path"))).toList();
        if (!applied.isEmpty()) {
            out.append("   已落盘进度: ").append(String.join(", ", applied)).append('\n');
        }
        String reason = string(pending.get("reason"));
        if (!reason.isEmpty()) {
            out.append("   原因: ").append(reason).append('\n');
        }
        String undoHint;
        String source = sourceOperationStatus(pending);
        if ("UNCOMMITTED".equals(source)) {
            PendingScan liveScan = null;
            try {
                liveScan = scanPendingRecords();
            } catch (IOException | RuntimeException ignored) {
                // 扫描失败下面按“禁止撤销”处理
            }
            if (liveScan == null) {
                undoHint = "   禁止操作原因: 无法完成只读扫描；请修复目录权限后 /recovery rescan\n";
            } else if (liveScan.state() == PendingScanState.FAILED) {
                undoHint = "   禁止操作原因: 当前项目扫描不完整（存在无法读取或校验的记录），"
                        + "仅允许只读查看和 /recovery rescan\n";
            } else {
                undoHint = "   可撤销: 仅撤销仍等于本次写入结果的路径，不覆盖外部修改；"
                        + "需先 /recovery undo " + operationId + " 预览并本地输入 yes 确认\n";
            }
        } else if ("COMMITTED".equals(source)) {
            undoHint = "   禁止操作原因: 该操作已提交，不能反向撤销；磁盘不符时请人工核对\n";
        } else if ("ABORTED".equals(source)) {
            undoHint = "   禁止操作原因: 该操作已中止，不会重复应用；可由 /recovery rescan 收尾\n";
        } else {
            undoHint = "   禁止操作原因: 来源日志不可读或提交结果不确定（UNKNOWN）；"
                    + "不能自动撤销，修复来源或人工核对后 /recovery rescan\n";
        }
        out.append(undoHint);
        return out.toString();
    }

    /** 只读生成撤销预览；等待用户期间不持锁。 */
    public UndoPreview previewUndo(String operationId) {
        if (operationId == null || !operationId.matches("[A-Za-z0-9_-]+")) {
            return new UndoPreview(operationId == null ? "" : operationId, "", "", false,
                    "操作 ID 不合法", null);
        }
        Path file = pendingDir.resolve(operationId + ".json");
        PendingReadOutcome outcome;
        try {
            outcome = readPendingChecked(file);
        } catch (IOException | RuntimeException readFailure) {
            return new UndoPreview(operationId, "", "", false,
                    "读取待恢复记录失败: " + safeMessage(readFailure), null);
        }
        if (outcome.pending() == null) {
            if (outcome.kind() == PendingReadKind.MISSING) {
                return new UndoPreview(operationId, "", "", false,
                        "未找到待恢复记录 " + operationId + "（记录不存在或已收尾）", null);
            }
            return new UndoPreview(operationId, "", "", false,
                    "读取待恢复记录失败（" + outcome.error() + "）；记录与证据已保留，禁止自动撤销", null);
        }
        Map<String, Object> pending = outcome.pending();
        String root = string(pending.get("projectRoot"));
        if (!root.isEmpty() && !normalizedRoot(Path.of(root)).equals(projectRoot.toString())) {
            return new UndoPreview(operationId, "", "", false, "记录不属于当前项目", null);
        }
        String source = sourceOperationStatus(pending);
        if ("COMMITTED".equals(source)) {
            return new UndoPreview(operationId, source,
                    "该操作已提交（切换检查点已落盘）。不允许反向撤销成功操作；"
                            + "磁盘如与目标不符请人工核对。\n", false, "已提交的操作不能反向撤销", null);
        }
        if ("ABORTED".equals(source)) {
            return new UndoPreview(operationId, source,
                    "该操作已记录中止。不会重复应用。\n", false, "已中止的操作不重复应用", null);
        }
        if (!"UNCOMMITTED".equals(source)) {
            return new UndoPreview(operationId, source, "", false,
                    "来源日志不可读或提交结果不确定（UNKNOWN），禁止自动撤销；"
                            + "坏行或尾部不确定不能当成没有提交", null);
        }
        // 首版遇到扫描不完整（其他损坏/未知记录）只开放只读查看和重扫，不能靠撤销绕过未知操作。
        PendingScan fullScan;
        try {
            fullScan = scanPendingRecords();
        } catch (IOException | RuntimeException scanFailure) {
            return new UndoPreview(operationId, source, "", false,
                    "无法完成只读扫描（" + safeMessage(scanFailure) + "），禁止自动撤销", null);
        }
        if (fullScan.state() == PendingScanState.FAILED) {
            return new UndoPreview(operationId, source, "", false,
                    "当前项目存在无法读取或校验的待恢复记录（"
                            + String.join(", ", fullScan.unresolvedOperationIds())
                            + "）；扫描不完整时仅允许只读查看和 /recovery rescan，禁止撤销", null);
        }
        Path backupDir = backupDirFromPending(pending);
        if (backupDir == null) {
            return new UndoPreview(operationId, source, "", false,
                    "记录缺少受控备份目录，禁止受限撤销", null);
        }
        BackupManifest manifest;
        try {
            manifest = readBackupManifest(backupDir);
        } catch (IOException backupFailure) {
            return new UndoPreview(operationId, source, "", false,
                    "私有备份不可用，禁止受限撤销: " + safeMessage(backupFailure), null);
        }
        Map<String, String> pathFingerprints = new LinkedHashMap<>();
        StringBuilder render = new StringBuilder();
        render.append("🔄 受限撤销预览（只读计算，尚未修改任何文件）\n");
        render.append("   操作: ").append(operationId)
                .append(" · 来源状态 ").append(source).append('\n');
        List<Map<String, Object>> changes = mapList(pending.get("changes"));
        List<String> toRestore = new ArrayList<>();
        List<String> toRemove = new ArrayList<>();
        List<String> alreadyBefore = new ArrayList<>();
        List<String> externallyModified = new ArrayList<>();
        List<String> undecidable = new ArrayList<>();
        for (Map<String, Object> change : changes) {
            String path = string(change.get("path"));
            if (path.isEmpty() || !SnapshotPathPolicy.validateRelativePath(path).isEmpty()
                    || SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)) {
                undecidable.add(path + "（路径不可信）");
                continue;
            }
            String action = string(change.get("action"));
            boolean beforeExists = bool(change.get("beforeExists"));
            String beforeSha = string(change.get("beforeSha256"));
            String afterSha = string(change.get("afterSha256"));
            try {
                DiskState current = readDisk(path);
                pathFingerprints.put(path, current.exists ? current.sha256 : "-");
                if (beforeMatches(current, beforeExists, beforeSha)) {
                    alreadyBefore.add(path);
                    continue;
                }
                if ("CREATE".equals(action)) {
                    if (current.exists && current.regular
                            && current.sha256.equalsIgnoreCase(afterSha)) {
                        toRemove.add(path);
                    } else {
                        externallyModified.add(path + "（内容与本次写入结果不一致）");
                    }
                } else if ("MODIFY".equals(action)) {
                    if (current.exists && current.regular
                            && current.sha256.equalsIgnoreCase(afterSha)) {
                        if (manifest.entries().containsKey(path)) {
                            toRestore.add(path);
                        } else {
                            undecidable.add(path + "（备份清单缺少该路径）");
                        }
                    } else {
                        externallyModified.add(path + "（已被外部修改或删除）");
                    }
                } else if ("DELETE".equals(action)) {
                    if (!current.exists) {
                        if (manifest.entries().containsKey(path)) {
                            toRestore.add(path);
                        } else {
                            undecidable.add(path + "（备份清单缺少该路径）");
                        }
                    } else {
                        externallyModified.add(path + "（删除后出现新内容）");
                    }
                } else {
                    undecidable.add(path + "（操作类型无效）");
                }
            } catch (IOException | RuntimeException readFailure) {
                undecidable.add(path + "（状态无法安全读取）");
            }
        }
        render.append("   将恢复原字节: ").append(toRestore.isEmpty() ? "（无）" : "").append('\n');
        for (String path : toRestore) {
            render.append("     ~ ").append(path).append('\n');
        }
        render.append("   将移除（本次新增）: ").append(toRemove.isEmpty() ? "（无）" : "").append('\n');
        for (String path : toRemove) {
            render.append("     - ").append(path).append('\n');
        }
        render.append("   已符合原状（跳过）: ").append(alreadyBefore.isEmpty() ? "（无）" : "").append('\n');
        for (String path : alreadyBefore) {
            render.append("     = ").append(path).append('\n');
        }
        render.append("   存在外部修改（不覆盖）: ").append(externallyModified.isEmpty() ? "（无）" : "").append('\n');
        for (String path : externallyModified) {
            render.append("     ! ").append(path).append('\n');
        }
        render.append("   无法判定: ").append(undecidable.isEmpty() ? "（无）" : "").append('\n');
        for (String path : undecidable) {
            render.append("     ? ").append(path).append('\n');
        }
        if (!externallyModified.isEmpty() || !undecidable.isEmpty()) {
            render.append("❌ 存在冲突路径，撤销被拒绝；请先人工处理上述路径后重新预览。\n");
            return new UndoPreview(operationId, source, render.toString(), false,
                    "存在外部修改或无法判定的路径", null);
        }
        if (toRestore.isEmpty() && toRemove.isEmpty() && alreadyBefore.size() == changes.size()) {
            render.append("ℹ 所有路径已符合原状；确认后仅做收尾（写中止事件并清理记录与备份）。\n");
        }
        render.append("   确认后只撤销仍等于本次写入结果的路径，不覆盖外部修改。\n");
        return new UndoPreview(operationId, source, render.toString(), true, "",
                UndoConfirmation.of(operationId, pending, source, backupDir, pathFingerprints));
    }

    /** 显式确认后的受限撤销（生产入口）。预览对象在锁内复验，过期则整次取消。 */
    public ApplyResult recoverPendingWithUndo(Agent agent, String operationId,
                                               UndoConfirmation confirmation) {
        if (operationId == null || !operationId.matches("[A-Za-z0-9_-]+")) {
            return ApplyResult.failure("操作 ID 不合法");
        }
        if (confirmation == null || !operationId.equals(confirmation.operationId())) {
            return ApplyResult.failure("缺少与该操作绑定的一次性确认对象；请先 /recovery undo <ID> 生成预览");
        }
        WorkspaceActivity activity = WorkspaceActivity.forRoot(projectRoot);
        Path file = pendingDir.resolve(operationId + ".json");
        PendingReadOutcome preRead;
        try {
            preRead = readPendingChecked(file);
        } catch (IOException | RuntimeException readFailure) {
            return ApplyResult.failure("读取待恢复记录失败: " + safeMessage(readFailure));
        }
        if (preRead.pending() == null) {
            refreshPendingBlocked(activity);
            if (preRead.kind() == PendingReadKind.MISSING) {
                return operationKnownInLedger(agent, operationId)
                        ? ApplyResult.ok("没有待处理的恢复记录，已处于收尾状态")
                        : ApplyResult.failure("未找到该操作 ID 的待恢复记录: " + operationId
                        + "；重复撤销不会修改文件，请用 /recovery 查看当前记录");
            }
            return ApplyResult.failure("读取待恢复记录失败（" + preRead.error()
                    + "），未修改任何文件，记录与备份已保留");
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
                    () -> recoverUnderLock(agent, operationId, preRead.pending(), activity,
                            confirmation));
        } catch (IOException | RuntimeException failure) {
            return ApplyResult.failure("受限撤销获取安全独占失败: " + safeMessage(failure));
        } finally {
            activity.exitRestore();
        }
    }

    private ApplyResult recoverUnderLock(Agent agent, String operationId,
                                         Map<String, Object> originalPending,
                                         WorkspaceActivity activity) throws IOException {
        return recoverUnderLock(agent, operationId, originalPending, activity,
                UndoConfirmation.alwaysValid(operationId));
    }

    private ApplyResult recoverUnderLock(Agent agent, String operationId,
                                         Map<String, Object> originalPending,
                                         WorkspaceActivity activity,
                                         UndoConfirmation confirmation) throws IOException {
        // 锁内重读：不沿用确认前读取的计划；记录已消失时区分可确认收尾与陌生 ID。
        PendingReadOutcome reRead = readPendingChecked(pendingDir.resolve(operationId + ".json"));
        if (reRead.pending() == null) {
            if (reRead.kind() == PendingReadKind.MISSING) {
                return operationKnownInLedger(agent, operationId)
                        ? ApplyResult.ok("没有待处理的恢复记录，已处于收尾状态")
                        : ApplyResult.failure("未找到该操作 ID 的待恢复记录: " + operationId
                        + "；未修改任何文件");
            }
            return ApplyResult.failure("锁内重读待恢复记录失败（" + reRead.error()
                    + "），未修改任何文件，记录与备份已保留");
        }
        Map<String, Object> pending = reRead.pending();
        String root = string(pending.get("projectRoot"));
        if (!root.isEmpty() && !normalizedRoot(Path.of(root)).equals(projectRoot.toString())) {
            return ApplyResult.failure("记录不属于当前项目，未修改任何文件");
        }
        // 预览绑定的确认对象：锁内复验记录与路径指纹，过期则整次取消并提示重新预览。
        if (confirmation.isStale(pending, currentPathFingerprints(pending))) {
            return ApplyResult.failure("预览已过期（记录内容或涉及文件在确认后发生变化），本次取消且未修改任何文件；请重新执行 /recovery undo "
                    + operationId + " 生成新预览");
        }
        String status = sourceOperationStatus(pending);
        if ("COMMITTED".equals(status)) {
            List<String> mismatch = verifyAllChanges(pending, "after");
            if (mismatch.isEmpty()) {
                String cleanupError = cleanupSettled(operationId, backupDirFromPending(pending), activity);
                if (cleanupError != null) {
                    return ApplyResult.failure("操作已提交且文件符合目标，但" + cleanupError
                            + "；请执行 /recovery rescan 重试收尾");
                }
                return ApplyResult.ok("操作已提交且文件符合目标，已幂等清理记录与备份");
            }
            return ApplyResult.failure("记录显示已提交，但文件与目标不一致，禁止自动撤销: "
                    + String.join(", ", mismatch));
        }
        if ("ABORTED".equals(status)) {
            List<String> mismatch = verifyAllChanges(pending, "before");
            if (mismatch.isEmpty()) {
                String cleanupError = cleanupSettled(operationId, backupDirFromPending(pending), activity);
                if (cleanupError != null) {
                    return ApplyResult.failure("操作已中止且文件已恢复原状，但" + cleanupError
                            + "；请执行 /recovery rescan 重试收尾");
                }
                return ApplyResult.ok("操作已中止且文件已恢复原状，已幂等清理记录与备份");
            }
            return ApplyResult.failure("记录显示已中止，但文件不符原状，拒绝自动覆盖: "
                    + String.join(", ", mismatch));
        }
        // UNKNOWN 与确认未提交的 UNCOMMITTED 必须分开：UNKNOWN 明确阻止。
        if (!"UNCOMMITTED".equals(status)) {
            return ApplyResult.failure("来源日志不可读或提交结果不确定（"
                    + status + "），不能当成没有提交；禁止自动撤销，记录与备份已保留");
        }
        // 扫描不完整时（其他损坏/未知记录并存）首版仅开放只读查看和重扫，不能靠撤销绕过未知操作。
        PendingScan fullScan;
        try {
            fullScan = scanPendingRecords();
        } catch (IOException | RuntimeException scanFailure) {
            return ApplyResult.failure("无法完成只读扫描（" + safeMessage(scanFailure)
                    + "），未修改任何文件，禁止自动撤销");
        }
        if (fullScan.state() == PendingScanState.FAILED) {
            return ApplyResult.failure("当前项目存在无法读取或校验的待恢复记录（"
                    + String.join(", ", fullScan.unresolvedOperationIds())
                    + "）；扫描不完整时仅允许只读查看和 /recovery rescan，未修改任何文件");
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
                java.util.function.Consumer<String> undoHook = testBeforeUndoFileHook;
                if (undoHook != null) {
                    undoHook.accept(path);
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
            String cleanupError = cleanupSettled(operationId, backupDir, activity);
            if (cleanupError != null) {
                return ApplyResult.uncertain("文件已恢复原状并写入中止记录，但"
                        + cleanupError + "；请执行 /recovery rescan 收尾");
            }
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
            // 尾部半行 / 读取被截断时，不能把“没看到提交事件”当成没有提交。
            if (read.tailTruncated()) {
                return "unknown:tail-truncated";
            }
            String recordStatus = string(pending.get("status"));
            if ("commit_uncertain".equals(recordStatus)) {
                return "unknown:record-commit-uncertain";
            }
            return "UNCOMMITTED";
        } catch (IOException failure) {
            return "UNKNOWN";
        }
    }

    /** 当前涉及路径的只读指纹（不存在记为 "-"，无法安全读取记为 "unreadable"），用于锁内复验预览。 */
    private Map<String, String> currentPathFingerprints(Map<String, Object> pending) {
        Map<String, String> fingerprints = new LinkedHashMap<>();
        for (Map<String, Object> change : mapList(pending.get("changes"))) {
            String path = string(change.get("path"));
            if (path.isEmpty()) {
                continue;
            }
            try {
                DiskState disk = readDisk(path);
                fingerprints.put(path, disk.exists ? disk.sha256 : "-");
            } catch (IOException | RuntimeException unreadable) {
                fingerprints.put(path, "unreadable");
            }
        }
        return fingerprints;
    }

    /** 记录消失后判断该 ID 是否出现在来源会话日志中（已知操作可幂等收尾，陌生 ID 提示未找到）。 */
    private static boolean operationKnownInLedger(Agent agent, String operationId) {
        if (agent == null || operationId == null || operationId.isBlank()) {
            return false;
        }
        try {
            TreeSession session = agent.getTreeSession();
            ConversationLedger ledger = session != null && session.ledger() != null
                    ? session.ledger() : agent.getConversationLedger();
            if (ledger == null || ledger.file() == null) {
                return false;
            }
            Path historyDir = ledger.file().getParent();
            if (historyDir == null || !Files.isDirectory(historyDir, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            List<Path> candidates = new ArrayList<>();
            if (Files.isRegularFile(ledger.file(), LinkOption.NOFOLLOW_LINKS)) {
                candidates.add(ledger.file());
            }
            // 新会话的日志文件可能不同于原操作所在会话：同一历史目录下的会话日志都核对一遍。
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(historyDir, "*.jsonl")) {
                for (Path candidate : stream) {
                    if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
                            && !SnapshotPathPolicy.isSymlinkOrReparse(candidate)
                            && !candidates.contains(candidate)) {
                        candidates.add(candidate);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // 只用已能确认的日志继续核对
            }
            for (Path candidate : candidates) {
                ConversationLedger.TreeRead read = ConversationLedger.readEntriesForTree(candidate);
                for (ConversationLedger.Entry entry : read.entries()) {
                    if (entry.metadata() != null
                            && operationId.equals(string(entry.metadata().get("operationId")))) {
                        return true;
                    }
                }
            }
            return false;
        } catch (IOException | RuntimeException unavailable) {
            return false;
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

    /** 受控目录内的单条损坏/异常条目（保留可读条目，整体按 FAILED 处理）。 */
    private record PendingDirProblem(String operationId, String diagnostic) {
    }

    /** 目录枚举结果：可读记录文件 + 无法安全读取/类型不符的条目。 */
    private record PendingDirListing(List<Path> files, List<PendingDirProblem> problems) {
    }

    /**
     * 复用统一只读组件 PendingDirectoryInspector 的逐级检查与完整枚举结果。
     * 目录层级异常、属性/打开/枚举失败转换为 IOException（调用方记为 FAILED）；
     * 缺失或完整枚举为空返回空列表；普通 JSON 记录与异常条目分别保留给完整业务解析。
     * 不再使用吞错版 listPendingFiles/readPendingFile。
     */
    private PendingDirListing listPendingFilesChecked() throws IOException {
        PendingDirectoryInspector.Inspection inspection =
                new PendingDirectoryInspector(projectRoot).inspect();
        if (inspection.status() == PendingDirectoryInspector.DirectoryStatus.UNVERIFIABLE) {
            throw new IOException(inspection.failureDiagnostic());
        }
        List<PendingDirProblem> problems = new ArrayList<>();
        for (PendingDirectoryInspector.AbnormalEntry entry : inspection.abnormalEntries()) {
            problems.add(new PendingDirProblem(entry.operationId(), entry.diagnostic()));
        }
        return new PendingDirListing(inspection.recordFiles(), List.copyOf(problems));
    }

    /** 单文件读取结果类型：明确区分不存在、损坏、不可读取、ID 不符与不支持的版本。 */
    private enum PendingReadKind {
        OK, MISSING, CORRUPT, UNREADABLE, ID_MISMATCH, UNSUPPORTED
    }

    /** 单文件读取的明确结果：损坏、不可读取、不存在可区分；不再一律返回 null。 */
    private record PendingReadOutcome(Map<String, Object> pending, String error,
                                       PendingRecordStatus partialStatus, PendingReadKind kind) {
        static PendingReadOutcome of(Map<String, Object> pending) {
            return new PendingReadOutcome(pending, "", null, PendingReadKind.OK);
        }

        static PendingReadOutcome failed(String error, PendingReadKind kind) {
            return new PendingReadOutcome(null, error, null, kind);
        }

        static PendingReadOutcome failedWithPartial(String error, PendingRecordStatus partial,
                                                    PendingReadKind kind) {
            return new PendingReadOutcome(null, error, partial, kind);
        }
    }

    private PendingReadOutcome readPendingChecked(Path file) throws IOException {
        String fileName = file.getFileName() == null ? "" : file.getFileName().toString();
        if (!fileName.endsWith(".json")) {
            return PendingReadOutcome.failed("记录文件名不是 .json: " + fileName,
                    PendingReadKind.UNREADABLE);
        }
        java.nio.file.attribute.BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(file,
                    java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (java.nio.file.NoSuchFileException missing) {
            return PendingReadOutcome.failed("记录文件不存在（未找到或已收尾）",
                    PendingReadKind.MISSING);
        } catch (IOException unavailable) {
            return PendingReadOutcome.failed("记录文件无法读取: " + safeMessage(unavailable),
                    PendingReadKind.UNREADABLE);
        }
        if (attributes.isSymbolicLink() || SnapshotPathPolicy.isSymlinkOrReparse(file)) {
            return PendingReadOutcome.failed("记录文件是不安全链接", PendingReadKind.UNREADABLE);
        }
        if (!attributes.isRegularFile()) {
            return PendingReadOutcome.failed("记录路径不是普通文件", PendingReadKind.UNREADABLE);
        }
        Object fileKeyBefore = attributes.fileKey();
        long sizeBefore = attributes.size();
        long modifiedBefore = attributes.lastModifiedTime().toInstant().toEpochMilli();
        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (java.nio.file.NoSuchFileException missing) {
            return PendingReadOutcome.failed("记录文件在读取时消失（未找到或已收尾）",
                    PendingReadKind.MISSING);
        } catch (IOException | RuntimeException unreadable) {
            return PendingReadOutcome.failed("记录文件无法读取: " + safeMessage(unreadable),
                    PendingReadKind.UNREADABLE);
        }
        try {
            java.nio.file.attribute.BasicFileAttributes after = Files.readAttributes(file,
                    java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            boolean replaced = !after.isRegularFile() || after.isSymbolicLink()
                    || SnapshotPathPolicy.isSymlinkOrReparse(file)
                    || after.size() != sizeBefore
                    || after.lastModifiedTime().toInstant().toEpochMilli() != modifiedBefore
                    || (fileKeyBefore != null && after.fileKey() != null
                    && !fileKeyBefore.equals(after.fileKey()));
            if (replaced) {
                return PendingReadOutcome.failed("记录文件在读取过程中被替换或修改，结果不可信",
                        PendingReadKind.UNREADABLE);
            }
        } catch (IOException | RuntimeException vanished) {
            return PendingReadOutcome.failed("记录文件在读取后被替换或移除: " + safeMessage(vanished),
                    PendingReadKind.UNREADABLE);
        }
        Map<String, Object> map;
        try {
            map = JSON.readValue(text, Map.class);
        } catch (Exception parseFailure) {
            return PendingReadOutcome.failedWithPartial("记录 JSON 损坏或无法解析",
                    corruptStatus(pendingOperationId(file), "记录 JSON 损坏或无法解析"),
                    PendingReadKind.CORRUPT);
        }
        if (map == null) {
            return PendingReadOutcome.failedWithPartial("记录 JSON 内容为空",
                    corruptStatus(pendingOperationId(file), "记录 JSON 内容为空"),
                    PendingReadKind.CORRUPT);
        }
        String operationId = string(map.get("operationId"));
        String fileOperationId = pendingOperationId(file);
        if (!JOURNAL_SCHEMA.equals(string(map.get("schema")))) {
            return PendingReadOutcome.failedWithPartial("记录 schema 不受支持: "
                    + string(map.get("schema")), partialStatus(map, file, "corrupt"),
                    PendingReadKind.UNSUPPORTED);
        }
        if (operationId.isBlank()) {
            return PendingReadOutcome.failedWithPartial("记录缺少 operationId",
                    partialStatus(map, file, "corrupt"), PendingReadKind.CORRUPT);
        }
        if (!operationId.equals(fileOperationId)) {
            return PendingReadOutcome.failedWithPartial("文件名与内部 operationId 不一致",
                    partialStatus(map, file, "id-mismatch"), PendingReadKind.ID_MISMATCH);
        }
        if (!(map.get("changes") instanceof List<?>)) {
            return PendingReadOutcome.failedWithPartial("记录变更清单缺失或非法",
                    partialStatus(map, file, "corrupt"), PendingReadKind.CORRUPT);
        }
        return PendingReadOutcome.of(new LinkedHashMap<>(map));
    }

    /** 损坏记录的只读概要：不显示正文，不自动移除、不覆盖。 */
    private PendingRecordStatus partialStatus(Map<String, Object> map, Path file,
                                                String fileStatus) {
        String fileOperationId = pendingOperationId(file);
        return new PendingRecordStatus(fileOperationId, fileStatus, "记录损坏，无法信任",
                "UNKNOWN", string(map.get("status")),
                longValue(map.get("createdAtMillis"), 0L),
                mapList(map.get("changes")).size(),
                string(map.get("privateBackupDir")), false,
                List.of("损坏记录已保留，未显示正文；请人工核对或修复后 /recovery rescan"),
                List.of(), "");
    }

    private static String pendingOperationId(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".json") ? name.substring(0, name.length() - 5) : name;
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
