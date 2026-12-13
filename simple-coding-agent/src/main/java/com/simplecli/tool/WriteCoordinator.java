package com.simplecli.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.Charset;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 同一工作区的写入协调器：write_file / edit_file / revert_turn 的读-改-写串行化。
 *
 * 为什么需要它：Plan 的并行子任务、Team 的 worker 在各自线程里调用工具，串行规则
 * （PARALLEL_SAFE_TOOLS 之外的按顺序执行）只覆盖单个工具批次，两个批次可以同时对
 * 同一文件做"读全文 → 本地匹配 → 整文件写回"，后写者会覆盖先写者的修改。
 *
 * 规则（分层重构计划书第 7 页 P1）：
 * - 先校验路径，用规范化目标路径做锁键（Windows 上大小写不同视为同一文件）
 * - 锁内重新读取、匹配、校验，写临时文件后原子替换，不留临时残留
 * - 不同位置的并发修改都保留；同一处冲突只有一方成功，另一方明确报告冲突
 * - 整工作区操作（快照恢复）独占：恢复期间阻塞所有文件写入
 * - 跨进程：工作区级协作锁文件 .simplecli/write.lock；锁文件不可用时降级为进程内互斥
 *   并记录一次日志。同一进程里不同文件的写入也会经这把锁短暂串行（每段写入毫秒级，
 *   正确性优先），同文件并发已被进程内锁先行串行。外部编辑器不参与协调，
 *   靠 old_text 精确匹配兜底版本检查
 */
public final class WriteCoordinator {
    private static final Logger log = LoggerFactory.getLogger(WriteCoordinator.class);
    private static final Map<String, WriteCoordinator> BY_ROOT = new ConcurrentHashMap<>();

    private final Path root;
    private final ReentrantReadWriteLock workspaceGate = new ReentrantReadWriteLock();
    private final Map<String, ReentrantLock> fileLocks = new ConcurrentHashMap<>();
    /** 冲突提示用的每文件版本计数：每次经过协调器的写入 +1，工作区级操作整体失效。 */
    private final Map<String, AtomicLong> versions = new ConcurrentHashMap<>();
    /** 每文件最近一次协调写入的替换区段（结果内容坐标），用于同一处并发编辑的冲突判定。 */
    private final Map<String, RecordedWrite> lastWrites = new ConcurrentHashMap<>();
    /** 同 JVM 必须先排队；FileChannel.lock 对重叠锁会抛异常，不会等待。 */
    private final ReentrantLock osLockGate = new ReentrantLock();
    private final AtomicBoolean osLockBroken = new AtomicBoolean(false);

    private WriteCoordinator(Path root) {
        this.root = root;
    }

    public static WriteCoordinator forRoot(Path root) {
        return BY_ROOT.computeIfAbsent(lockKeyString(root), key -> new WriteCoordinator(root));
    }

    /** 规范化锁键：绝对路径统一分隔符；大小写不敏感文件系统（dos 视图）上再统一小写。 */
    private static String lockKeyString(Path path) {
        String normalized = path.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("dos")) {
            normalized = normalized.toLowerCase(Locale.ROOT);
        }
        return normalized;
    }

    private String lockKey(Path target) {
        return lockKeyString(target);
    }

    /** 进入前的版本快照，用于把"匹配失败"区分为并发冲突提示。 */
    public long currentVersion(Path target) {
        AtomicLong version = versions.get(lockKey(target));
        return version == null ? 0 : version.get();
    }

    /**
     * 单文件写入互斥。读锁放行不同文件并发（跨进程协作锁仍会短暂串行），
     * 与 {@link #withWorkspaceLock} 互斥。等待锁时被中断会恢复中断标志并以
     * IllegalStateException 返回"被中断"，调用方转为工具失败结果。
     */
    public <T> T withFileLock(Path target, LockedWork<T> work) throws IOException {
        ReentrantLock fileLock = fileLocks.computeIfAbsent(lockKey(target), key -> new ReentrantLock());
        try {
            workspaceGate.readLock().lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待写入协调锁时被中断（任务可能已取消）", interrupted);
        }
        try {
            return withOsLock(() -> {
                fileLock.lock();
                try {
                    return work.run();
                } finally {
                    fileLock.unlock();
                }
            });
        } finally {
            workspaceGate.readLock().unlock();
        }
    }

    /** 整工作区独占：持有期间阻塞所有经协调器的文件写入，完成后版本计数整体失效。 */
    public <T> T withWorkspaceLock(LockedWork<T> work) throws IOException {
        try {
            workspaceGate.writeLock().lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待工作区写入锁时被中断（任务可能已取消）", interrupted);
        }
        try {
            return withOsLock(work);
        } finally {
            versions.clear();
            lastWrites.clear();
            workspaceGate.writeLock().unlock();
        }
    }

    /**
     * 临时文件 + 原子替换写回；成功后递增该文件的版本计数并记录替换区段。
     * 失败时临时文件在 finally 中清理，不残留。
     */
    public void writeAtomically(Path target, String content, Charset charset) throws IOException {
        writeAtomically(target, content, charset, new int[][]{{0, content.length()}});
    }

    /**
     * 带替换区段的写回（edit_file 用）：区段是新文本在结果内容中的位置，
     * 后续并发编辑命中同一区段时报冲突。write_file 走整文件区段。
     */
    public void writeAtomically(Path target, String content, Charset charset, int[][] replacementSpans)
            throws IOException {
        Path temp = Files.createTempFile(target.getParent(), target.getFileName() + ".simplecli-tmp-", ".tmp");
        try {
            Files.writeString(temp, content, charset);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        String key = lockKey(target);
        long version = versions.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
        lastWrites.put(key, new RecordedWrite(version,
                replacementSpans == null ? new int[0][] : replacementSpans, content));
    }

    /**
     * 本次 edit_file 在锁内匹配到的区段是否与调用开始之后的并发写入重叠。
     *
     * <p>只比对最近一次协调写入：它的区段坐标只对它自己写出的内容有效，所以先用
     * currentContent 核对文件仍是那一次写入的结果；协调器之外的外部修改无法定位区段，
     * 直接放行，交给 old_text 精确匹配兜底。本次调用开始前就完成的修改不算并发冲突。</p>
     */
    public boolean conflictsWithConcurrentWrite(Path target, long versionBaseline,
                                                int[][] matchSpans, String currentContent) {
        AtomicLong version = versions.get(lockKey(target));
        if (version == null || version.get() == versionBaseline) {
            return false;
        }
        RecordedWrite last = lastWrites.get(lockKey(target));
        if (last == null || !last.content().equals(currentContent)) {
            return false;
        }
        for (int[] span : matchSpans) {
            for (int[] written : last.spans()) {
                if (span[0] < written[1] && written[0] < span[1]) {
                    return true;
                }
            }
        }
        return false;
    }

    private record RecordedWrite(long version, int[][] spans, String content) {
    }

    private <T> T withOsLock(LockedWork<T> work) throws IOException {
        try {
            osLockGate.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待写入协调锁时被中断（任务可能已取消）", interrupted);
        }
        try {
            // 同一线程在工作区锁内再次进入时，复用已经持有的跨进程锁。
            if (osLockGate.getHoldCount() > 1 || osLockBroken.get()) {
                return work.run();
            }
            return withCrossProcessLock(work);
        } finally {
            osLockGate.unlock();
        }
    }

    private <T> T withCrossProcessLock(LockedWork<T> work) throws IOException {
        Path lockFile = root.resolve(".simplecli").resolve("write.lock");
        try {
            Files.createDirectories(lockFile.getParent());
        } catch (IOException unavailable) {
            disableOsLock(unavailable);
            return work.run();
        }
        FileChannel channel;
        try {
            channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        } catch (IOException unavailable) {
            disableOsLock(unavailable);
            return work.run();
        }
        // 拿锁失败（含被中断）与写入体抛出的 IOException 必须分开处理，
        // 否则普通的写入失败会被误判为锁不可用而重复执行写入体。
        FileLock lock;
        try {
            lock = channel.lock();
        } catch (ClosedByInterruptException interrupted) {
            closeQuietly(channel);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待跨进程写入锁时被中断（任务可能已取消）", interrupted);
        } catch (IOException unavailable) {
            closeQuietly(channel);
            disableOsLock(unavailable);
            return work.run();
        }
        try {
            return work.run();
        } finally {
            try {
                lock.release();
            } catch (IOException ignored) {
                // 进程退出路径上释放失败不影响已完成的写入结果。
            }
            closeQuietly(channel);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {
            // 关闭失败不影响已完成的写入结果。
        }
    }

    private void disableOsLock(IOException cause) {
        if (osLockBroken.compareAndSet(false, true)) {
            log.warn("协作锁文件不可用，跨进程写入互斥降级为进程内: {}", cause.getMessage());
        }
    }

    /** 协调器内执行的写入逻辑；只允许检查异常 IOException，中断统一由协调器处理。 */
    public interface LockedWork<T> {
        T run() throws IOException;
    }
}
