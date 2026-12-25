package com.simplecli.snapshot;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 同一项目在 JVM 内共享的运行/恢复互斥状态。
 * 树形轮次、旧 runTurn、快照清理和联动恢复都必须经过这里，不能各用各的锁。
 */
final class WorkspaceActivity {
    private static final ConcurrentHashMap<String, WorkspaceActivity> BY_ROOT = new ConcurrentHashMap<>();

    /** 启动/重扫检查的三态结论；决定普通任务、快照清理与新联动恢复能否运行。 */
    enum ScanState {
        /** 目录尚未创建，或完整扫描核验后已无未完成记录。允许普通任务。 */
        CLEAN,
        /** 完整扫描成功，存在需用户处理的有效操作。暂停；允许查看和受限撤销。 */
        PENDING,
        /** 无法确定目录、条目、来源日志或必要元数据是否可信。保持阻塞；仅允许只读检查和重扫。 */
        FAILED
    }

    private int activeTurns;
    private boolean restoreActive;
    private int legacyRestoreActive;
    private String pendingBlockReason = "";
    /** 启动检查是否仍在进行；检查结束前默认禁止领取和写入。 */
    private boolean startupScanRunning;
    /** 最近一次扫描结论与诊断；由版本校验后的提交更新，旧扫描不能覆盖新状态。 */
    private ScanState scanState = ScanState.CLEAN;
    private String scanDiagnostic = "";
    private long scanVersion;
    private long committedScanVersion;
    private long scanStartBlockEpoch;
    /** 阻塞状态代数：每次 markPendingBlocked/failStartupScan 递增，用于丢弃较早的空扫描结论。 */
    private long blockEpoch;
    /** 正在运行的后台任务数（不含空闲 Worker）；恢复互斥需要等待它们真实结束。 */
    private int backgroundTasks;

    static WorkspaceActivity forRoot(Path projectRoot) {
        Path normalized = projectRoot == null
                ? Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize()
                : projectRoot.toAbsolutePath().normalize();
        String key = normalized.toString().replace('\\', '/');
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("dos")) {
            key = key.toLowerCase(Locale.ROOT);
        }
        return BY_ROOT.computeIfAbsent(key, ignored -> new WorkspaceActivity());
    }

    synchronized String beginTurn() {
        if (startupScanRunning) {
            return "启动检查尚未完成，暂不能开始新的任务";
        }
        if (restoreActive) {
            return "工作区恢复进行中，不能开始新的任务";
        }
        if (legacyRestoreActive > 0) {
            return "旧快照恢复进行中，不能开始新的任务";
        }
        if (!pendingBlockReason.isEmpty()) {
            return pendingBlockReason;
        }
        activeTurns++;
        return "";
    }

    /** 旧入口恢复（/restore、revert_turn、TUI）与新的联动恢复/清理共享互斥。 */
    synchronized boolean beginLegacyRestore() {
        if (startupScanRunning || restoreActive || legacyRestoreActive > 0
                || !pendingBlockReason.isEmpty()) {
            return false;
        }
        legacyRestoreActive++;
        return true;
    }

    synchronized void endLegacyRestore() {
        if (legacyRestoreActive > 0) {
            legacyRestoreActive--;
        }
        notifyAll();
    }

    synchronized boolean legacyRestoreActive() {
        return legacyRestoreActive > 0;
    }

    synchronized void endTurn() {
        if (activeTurns > 0) {
            activeTurns--;
        }
        notifyAll();
    }

    synchronized boolean tryEnterRestore() {
        return tryEnterRestore(0L);
    }

    /** 原子进入恢复状态并等待已经在跑的轮次退出；期间阻止新轮次抢入。 */
    synchronized boolean tryEnterRestore(long waitActiveTurnsMillis) {
        if (startupScanRunning || restoreActive || legacyRestoreActive > 0
                || !pendingBlockReason.isEmpty()) {
            return false;
        }
        restoreActive = true;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                Math.max(0L, waitActiveTurnsMillis));
        while (activeTurns > 0 || backgroundTasks > 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                restoreActive = false;
                notifyAll();
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                restoreActive = false;
                notifyAll();
                return false;
            }
        }
        return true;
    }

    /** 显式确认后的受限补偿恢复：允许在存在待处理记录时进入恢复状态。 */
    synchronized boolean tryEnterRecovery(long waitActiveTurnsMillis) {
        return tryEnterRecovery(waitActiveTurnsMillis, false);
    }

    /**
     * 同上；启动/重扫线程在检查中收尾已确认结束的记录时允许传入 true，
     * 其他入口（普通任务、快照清理、显式撤销）仍必须等待检查结束。
     */
    synchronized boolean tryEnterRecovery(long waitActiveTurnsMillis, boolean allowDuringStartupScan) {
        if ((!allowDuringStartupScan && startupScanRunning)
                || restoreActive || legacyRestoreActive > 0) {
            return false;
        }
        restoreActive = true;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                Math.max(0L, waitActiveTurnsMillis));
        while (activeTurns > 0 || backgroundTasks > 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                restoreActive = false;
                notifyAll();
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                restoreActive = false;
                notifyAll();
                return false;
            }
        }
        return true;
    }

    synchronized void exitRestore() {
        restoreActive = false;
        notifyAll();
    }

    synchronized boolean restoreActive() {
        return restoreActive;
    }

    synchronized boolean hasActiveTurns() {
        return activeTurns > 0;
    }

    synchronized boolean awaitNoActiveTurns(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        while (activeTurns > 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    synchronized void markPendingBlocked(String reason) {
        pendingBlockReason = reason == null || reason.isBlank()
                ? "存在未完成的文件恢复操作，已暂停新的写入和恢复，请先处理待恢复记录"
                : reason;
        blockEpoch++;
        notifyAll();
    }

    synchronized void clearPendingBlocked() {
        pendingBlockReason = "";
        blockEpoch++;
        notifyAll();
    }

    synchronized String pendingBlockReason() {
        return pendingBlockReason;
    }

    // === 后台任务运行计数 ===

    /**
     * 后台 Worker 领取前登记：检查中、待恢复、恢复中或旧恢复进行时拒绝，
     * 与 tryEnterRestore 使用同一把锁，避免“检查通过后又被恢复抢先”的竞争。
     */
    synchronized boolean tryBeginBackgroundTask() {
        if (startupScanRunning || restoreActive || legacyRestoreActive > 0
                || !pendingBlockReason.isEmpty()) {
            return false;
        }
        backgroundTasks++;
        return true;
    }

    synchronized void endBackgroundTask() {
        if (backgroundTasks > 0) {
            backgroundTasks--;
        }
        notifyAll();
    }

    synchronized int backgroundTaskCount() {
        return backgroundTasks;
    }

    /** 扫描/阻塞状态版本戳：只有版本与阻塞代数都未变化时，扫描结论才允许提交。 */
    record StateStamp(long scanVersion, long blockEpoch) {
    }

    synchronized StateStamp stateStamp() {
        return new StateStamp(scanVersion, blockEpoch);
    }

    // === 启动检查状态 ===

    /** 启动/重扫开始：标记检查中，普通任务、快照清理与新恢复在检查结束前全部禁止。 */
    synchronized void beginStartupScan() {
        startupScanRunning = true;
        scanVersion++;
        scanStartBlockEpoch = blockEpoch;
        notifyAll();
    }

    /**
     * 扫描方按版本提交结论。旧扫描（提交版本小于当前已提交版本，说明期间发生过
     * 新的扫描或阻塞）不得用较早的 CLEAN 覆盖较新的阻塞状态。
     */
    synchronized boolean commitScanResult(long versionAtStart, ScanState state, String diagnostic) {
        if (versionAtStart != scanVersion) {
            return false; // 过期扫描，丢弃本次结论
        }
        if (committedScanVersion == scanVersion) {
            return false; // 同一轮扫描只允许提交一次结论，不能被后续空扫描覆盖
        }
        if (scanStartBlockEpoch != blockEpoch) {
            // 扫描期间出现了更新的阻塞（如恢复失败/提交不确定）：保留较新的阻塞，
            // 但结束本次“检查中”，避免工作区一直卡在检查状态。
            scanState = ScanState.FAILED;
            scanDiagnostic = pendingBlockReason;
            startupScanRunning = false;
            committedScanVersion = scanVersion;
            notifyAll();
            return false;
        }
        applyScanStateLocked(state, diagnostic);
        startupScanRunning = false;
        committedScanVersion = scanVersion;
        notifyAll();
        return true;
    }

    /**
     * 恢复/清理路径的即时复扫结论：同样按版本和阻塞代数校验，
     * 不能用较早的空扫描覆盖较新的阻塞，也不干扰正在进行的启动扫描标记。
     */
    synchronized boolean applyLiveScanState(StateStamp stampAtStart, ScanState state,
                                            String diagnostic) {
        if (stampAtStart == null || stampAtStart.scanVersion() != scanVersion
                || stampAtStart.blockEpoch() != blockEpoch) {
            return false;
        }
        applyScanStateLocked(state, diagnostic);
        committedScanVersion = scanVersion;
        notifyAll();
        return true;
    }

    private void applyScanStateLocked(ScanState state, String diagnostic) {
        scanState = state;
        scanDiagnostic = diagnostic == null ? "" : diagnostic;
        switch (state) {
            case CLEAN -> pendingBlockReason = "";
            case PENDING -> pendingBlockReason = diagnostic == null || diagnostic.isBlank()
                    ? "存在待处理的文件恢复记录" : diagnostic;
            case FAILED -> pendingBlockReason = diagnostic == null || diagnostic.isBlank()
                    ? "无法确认待恢复记录状态，已暂停写入，请执行 /recovery rescan" : diagnostic;
        }
    }

    /** 扫描中途失败（异常路径）：主动设置 FAILED 阻塞，即使之前是 CLEAN。 */
    synchronized void failStartupScan(long versionAtStart, String diagnostic) {
        String message = diagnostic == null || diagnostic.isBlank() ? "启动检查异常" : diagnostic;
        if (versionAtStart != scanVersion) {
            // 已有更新的扫描在跑：至少确保本次异常不会留下“检查中”卡死
            if (startupScanRunning) {
                startupScanRunning = false;
                notifyAll();
            }
            return;
        }
        scanState = ScanState.FAILED;
        scanDiagnostic = message;
        committedScanVersion = scanVersion;
        startupScanRunning = false;
        pendingBlockReason = message;
        blockEpoch++;
        notifyAll();
    }

    synchronized boolean startupScanRunning() {
        return startupScanRunning;
    }

    /** 当前扫描版本号；扫描方持有该值在结束时提交，防止旧扫描覆盖新状态。 */
    synchronized long scanVersionSnapshot() {
        return scanVersion;
    }

    synchronized ScanState scanState() {
        return scanState;
    }

    synchronized String scanDiagnostic() {
        return scanDiagnostic;
    }

    /** 当前任务准入结论：空字符串表示允许运行。含启动检查、恢复互斥与待恢复阻塞。 */
    synchronized String taskAdmissionDeniedReason() {
        if (startupScanRunning) {
            return "启动检查尚未完成，暂不能开始新的任务";
        }
        if (!pendingBlockReason.isEmpty()) {
            return pendingBlockReason;
        }
        if (restoreActive) {
            return "工作区恢复进行中，不能开始新的任务";
        }
        if (legacyRestoreActive > 0) {
            return "旧快照恢复进行中，不能开始新的任务";
        }
        return "";
    }

    /** 等待启动检查结束（有界等待）；检查仍在进行或超时返回 false。 */
    synchronized boolean awaitStartupScanDone(long timeoutMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        while (startupScanRunning) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }
}
