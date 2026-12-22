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

    private int activeTurns;
    private boolean restoreActive;
    private int legacyRestoreActive;
    private String pendingBlockReason = "";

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
        if (restoreActive || legacyRestoreActive > 0 || !pendingBlockReason.isEmpty()) {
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
        if (restoreActive || legacyRestoreActive > 0 || !pendingBlockReason.isEmpty()) {
            return false;
        }
        restoreActive = true;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                Math.max(0L, waitActiveTurnsMillis));
        while (activeTurns > 0) {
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
        if (restoreActive || legacyRestoreActive > 0) {
            return false;
        }
        restoreActive = true;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                Math.max(0L, waitActiveTurnsMillis));
        while (activeTurns > 0) {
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
    }

    synchronized void clearPendingBlocked() {
        pendingBlockReason = "";
        notifyAll();
    }

    synchronized String pendingBlockReason() {
        return pendingBlockReason;
    }
}
