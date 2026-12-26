package com.simplecli.snapshot;

import com.simplecli.tool.WriteCoordinator;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

public class SnapshotService implements AutoCloseable {
    private final SideGitManager manager;
    private final ExecutorService executor;
    private final ReentrantLock treeTurnLock = new ReentrantLock();
    private final WorkspaceActivity activity;
    private volatile Future<?> lastAsyncTask;
    private volatile java.util.function.Consumer<String> baselineInvalidator;

    public SnapshotService(SideGitManager manager) {
        this.manager = manager;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "simplecli-snapshot-writer");
            thread.setDaemon(true);
            return thread;
        });
        this.activity = WorkspaceActivity.forRoot(manager.projectRoot());
    }

    public static SnapshotService forProject(Path projectRoot) {
        return new SnapshotService(new SideGitManager(projectRoot));
    }

    /** 本轮某阶段捕获结果；失败时保存原因，不把失败伪装成成功提交。 */
    public record CaptureIssue(boolean captured, TurnSnapshot snapshot, String error) {
        static CaptureIssue ok(TurnSnapshot snapshot) {
            return new CaptureIssue(true, snapshot, "");
        }

        static CaptureIssue failure(String error) {
            return new CaptureIssue(false, null,
                    error == null || error.isBlank() ? "快照捕获失败" : error);
        }

        public String commitId() {
            return captured && snapshot != null ? snapshot.commitId() : "";
        }
    }

    /** 树形轮次同步捕获的完整结构化结果，包含本轮模型返回值或异常。 */
    public record TreeTurnCapture<T>(String turnId, CaptureIssue pre, CaptureIssue post,
                                     T value, Throwable failure) {
        public boolean complete() {
            return pre != null && post != null && pre.captured() && post.captured()
                    && pre.snapshot() != null && post.snapshot() != null;
        }

        public String preCommitId() {
            return pre == null ? "" : pre.commitId();
        }

        public String postCommitId() {
            return post == null ? "" : post.commitId();
        }

        public String missingReason() {
            if (pre == null || !pre.captured()) {
                return "轮前快照不可用: " + (pre == null ? "没有捕获结果" : pre.error());
            }
            if (post == null || !post.captured()) {
                return "轮后快照不可用: " + (post == null ? "没有捕获结果" : post.error());
            }
            return "";
        }
    }

    public <T> T runTurn(String mode, String input, ThrowingSupplier<T> supplier) throws Exception {
        treeTurnLock.lockInterruptibly();
        try {
            String denied = activity.beginTurn();
            if (!denied.isEmpty()) {
                throw new IOException(denied);
            }
            try {
                // 旧入口也先等同项目上一轮异步轮后快照退出，避免不同轮次快照交错。
                awaitIdle();
                String turnId = turnId(mode);
                String summary = summarize(mode, input);
                snapshotBeforeTurn(turnId, summary);
                try {
                    return supplier.get();
                } finally {
                    snapshotAfterTurnAsync(turnId, summary);
                }
            } finally {
                activity.endTurn();
            }
        } finally {
            treeTurnLock.unlock();
        }
    }

    /**
     * 树形 CLI 轮次包装：同步完成同一 turnId 的 PRE_TURN / POST_TURN 捕获并只读核验。
     * 捕获阶段短暂持有工作区独占锁，模型和工具期间不持锁。捕获失败只返回结构化原因，
     * 不阻止本轮对话继续；如果调用体抛出异常，先完成轮后捕获再把异常交给调用方。
     */
    public <T> TreeTurnCapture<T> runTreeTurn(String turnId, String summary, ThrowingSupplier<T> supplier)
            throws Exception {
        if (turnId == null || turnId.isBlank()) {
            throw new IllegalArgumentException("缺少树形轮次 ID");
        }
        if (supplier == null) {
            throw new IllegalArgumentException("缺少轮次执行体");
        }
        treeTurnLock.lockInterruptibly();
        try {
            String denied = activity.beginTurn();
            if (!denied.isEmpty()) {
                throw new IOException(denied);
            }
            try {
                // 上一轮的异步轮后快照可能仍在写独立仓库；先等它退出，避免 PRE_TURN 越过边界。
                awaitIdle();
                CaptureIssue pre = capturePhase(SnapshotPhase.PRE_TURN, turnId, summary);
                T value = null;
                Throwable failure = null;
                try {
                    value = supplier.get();
                } catch (Throwable thrown) {
                    failure = thrown;
                }
                CaptureIssue post = capturePhase(SnapshotPhase.POST_TURN, turnId, summary);
                return new TreeTurnCapture<>(turnId, pre, post, value, failure);
            } finally {
                activity.endTurn();
            }
        } finally {
            treeTurnLock.unlock();
        }
    }

    private CaptureIssue capturePhase(SnapshotPhase phase, String turnId, String summary) {
        if (!manager.config().enabled()) {
            return CaptureIssue.failure("快照功能已关闭");
        }
        try {
            TurnSnapshot snapshot = WriteCoordinator.forRoot(manager.projectRoot())
                    .withWorkspaceLock(() -> {
                        try {
                            return phase == SnapshotPhase.PRE_TURN
                                    ? manager.preTurnSnapshot(turnId, summary)
                                    : manager.postTurnSnapshot(turnId, summary);
                        } catch (org.eclipse.jgit.api.errors.GitAPIException gitFailure) {
                            throw new IOException("Side-Git 捕获失败: " + gitFailure.getMessage(), gitFailure);
                        }
                    });
            if (snapshot == null) {
                return CaptureIssue.failure("快照服务未返回提交记录");
            }
            if (snapshot.phase() != phase) {
                return CaptureIssue.failure("快照阶段与本轮不一致");
            }
            if (!turnId.equals(snapshot.turnId())) {
                return CaptureIssue.failure("快照轮次与本轮不一致");
            }
            Optional<TurnSnapshot> verified = manager.findSnapshotExact(
                    snapshot.commitId(), phase, turnId);
            if (verified.isEmpty()) {
                return CaptureIssue.failure("快照提交无法从独立仓库精确核验");
            }
            return CaptureIssue.ok(verified.get());
        } catch (Exception failure) {
            String message = failure.getMessage();
            return CaptureIssue.failure("快照捕获失败: "
                    + (message == null || message.isBlank() ? failure.getClass().getSimpleName() : message));
        }
    }

    public void snapshotBeforeTurn(String turnId, String summary) {
        if (!manager.config().enabled()) {
            return;
        }
        try {
            manager.preTurnSnapshot(turnId, summary);
        } catch (Exception e) {
            System.err.println("⚠️ pre-turn 快照失败: " + e.getMessage());
        }
    }

    public void snapshotAfterTurnAsync(String turnId, String summary) {
        if (!manager.config().enabled()) {
            return;
        }
        lastAsyncTask = executor.submit(() -> {
            try {
                manager.postTurnSnapshot(turnId, summary);
            } catch (Exception e) {
                System.err.println("⚠️ post-turn 快照失败: " + e.getMessage());
            }
        });
    }

    public List<TurnSnapshot> listSnapshots(int limit) throws Exception {
        awaitIdle();
        return manager.listSnapshots(limit);
    }

    /** Agent 注入：旧快照恢复成功后使会话树的文件基准失效。 */
    public void setBaselineInvalidator(java.util.function.Consumer<String> invalidator) {
        this.baselineInvalidator = invalidator;
    }

    public RestoreResult restorePreTurn(int offset) throws Exception {
        awaitIdle();
        String pending = activity.pendingBlockReason();
        if (!pending.isEmpty()) {
            throw new IOException(pending);
        }
        String diskPending = WorkspaceActivityAccess.diskAdmissionDeniedReason(manager.projectRoot());
        if (diskPending != null) {
            activity.markPendingBlocked(diskPending);
            throw new IOException(diskPending);
        }
        if (!activity.beginLegacyRestore()) {
            throw new IOException("当前有任务、新恢复或旧快照恢复正在进行，未执行旧快照恢复");
        }
        try {
            // 旧 /restore 和 revert_turn 仍保留原定位语义，但必须经过共享工作区独占锁，
            // 不能绕过新的联动恢复互斥；on success 让树形工作区基准失效。
            RestoreResult result = WriteCoordinator.forRoot(manager.projectRoot()).withWorkspaceLock(() -> {
                try {
                    String lockDiskPending = WorkspaceActivityAccess.diskAdmissionDeniedReason(
                            manager.projectRoot());
                    if (lockDiskPending != null) {
                        activity.markPendingBlocked(lockDiskPending);
                        throw new IOException(lockDiskPending);
                    }
                    return manager.restorePreTurn(offset);
                } catch (Exception failure) {
                    throw new IOException("旧快照恢复失败: " + failure.getMessage(), failure);
                }
            });
            if (result != null && result.success()) {
                java.util.function.Consumer<String> listener = baselineInvalidator;
                if (listener != null) {
                    listener.accept("旧快照恢复入口（/restore 或 revert_turn）已改动工作区，原文件基准失效");
                }
            }
            return result;
        } finally {
            activity.endLegacyRestore();
        }
    }

    public String status() {
        return manager.formatStatus();
    }

    /** 清理前预览：不会删除任何快照或备份，只说明影响范围。 */
    public String clean() {
        awaitIdleQuietly();
        String pending = activity.pendingBlockReason();
        if (!pending.isEmpty()) {
            return "❌ " + pending;
        }
        String diskPending = WorkspaceActivityAccess.diskAdmissionDeniedReason(manager.projectRoot());
        if (diskPending != null) {
            return "❌ 存在未完成的文件恢复记录，不能清理快照: " + diskPending;
        }
        if (activity.startupScanRunning()) {
            return "❌ 启动工作区检查尚未完成，暂不能清理快照";
        }
        if (activity.restoreActive() || activity.legacyRestoreActive() || activity.hasActiveTurns()) {
            return "❌ 当前有任务或恢复操作正在进行，不能清理快照";
        }
        return "⚠️ 清理将删除当前项目的 Side-Git 快照目录；会话与对话树日志会保留，"
                + "但已有树节点的文件恢复能力、旧 /restore 与 revert_turn 将不可用。"
                + "未完成恢复的私有备份不在清理范围内且不会被删除。\n"
                + "   清理需要本地终端明确确认，默认不清理。";
    }

    /** 清理前必须确认；只删除原有 Side-Git 快照目录，待恢复记录存在时拒绝。 */
    public String cleanConfirmed() {
        awaitIdleQuietly();
        String pending = activity.pendingBlockReason();
        if (!pending.isEmpty()) {
            return "❌ " + pending;
        }
        String diskPending = WorkspaceActivityAccess.diskAdmissionDeniedReason(manager.projectRoot());
        if (diskPending != null) {
            return "❌ 存在未完成的文件恢复记录，不能清理快照: " + diskPending;
        }
        if (activity.startupScanRunning()) {
            return "❌ 启动工作区检查尚未完成，暂不能清理快照";
        }
        if (!activity.tryEnterRestore(0L)) {
            return "❌ 当前有任务或恢复操作正在进行，不能清理快照";
        }
        try {
            awaitIdle();
            String lockDiskPending = WorkspaceActivityAccess.diskAdmissionDeniedReason(manager.projectRoot());
            if (lockDiskPending != null) {
                return "❌ 存在未完成的文件恢复记录，不能清理快照: " + lockDiskPending;
            }
            String cleaned = manager.cleanSnapshots();
            return cleaned + "\n   （仅清理原有 Side-Git 快照；会话对话记录、待恢复记录和私有备份未删除）";
        } catch (Exception failure) {
            return "❌ 清理快照失败: " + failure.getMessage();
        } finally {
            activity.exitRestore();
        }
    }

    private void awaitIdleQuietly() {
        try {
            awaitIdle();
        } catch (Exception ignored) {
        }
    }

    public SideGitManager manager() {
        return manager;
    }

    public boolean restoreActive() {
        return activity.restoreActive();
    }

    public boolean legacyRestoreActive() {
        return activity.legacyRestoreActive();
    }

    WorkspaceActivity activity() {
        return activity;
    }

    public void awaitIdle() throws Exception {
        Future<?> task = lastAsyncTask;
        if (task != null) {
            task.get(60, TimeUnit.SECONDS);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    private static String turnId(String mode) {
        String safeMode = mode == null || mode.isBlank() ? "turn" : mode.toLowerCase().replaceAll("[^a-z0-9_-]", "-");
        return safeMode + "-" + Instant.now().toEpochMilli();
    }

    private static String summarize(String mode, String input) {
        String normalized = input == null ? "" : input.replaceAll("\\s+", " ").trim();
        if (normalized.length() > 120) {
            normalized = normalized.substring(0, 120) + "...";
        }
        return "mode=" + (mode == null ? "turn" : mode) + "\ninput=" + normalized;
    }

    @FunctionalInterface
    public interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}
