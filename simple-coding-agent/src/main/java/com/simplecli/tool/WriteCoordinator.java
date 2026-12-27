package com.simplecli.tool;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.policy.PathGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.Charset;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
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
 *   并记录一次日志。旧入口仍逐次取外层锁；同批连续的无审批内置文件写入由协调线程
 *   在整个写段持有外层锁，工作线程只取得各自的文件锁（最多 4 个）；同一文件由上层
 *   按顺序串接。外部编辑器不参与协调，靠 old_text 精确匹配兜底版本检查
 */
public final class WriteCoordinator {
    private static final Logger log = LoggerFactory.getLogger(WriteCoordinator.class);
    private static final Map<Path, WriteCoordinator> BY_ROOT = new ConcurrentHashMap<>();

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
    /** 仅调度器的工作线程安装；不允许由工具 JSON 或任意回调创建。 */
    private static final ThreadLocal<BatchPermit> ACTIVE_BATCH = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_WRITE_CALLBACK = ThreadLocal.withInitial(() -> false);

    /**
     * 测试观察点：每次进入单文件写入临界区（已拿到该文件的锁、即将执行写入体）时回调一次，
     * 参数是本次目标文件。仅用于并发验证测试和离线性能采样，生产保持 null；
     * 回调抛出的异常被吞掉，不影响写入本身。
     */
    static volatile Consumer<Path> fileCriticalEntryProbe;
    /** 测试观察点：写入体结束（含异常路径）即将释放文件锁时回调，与入口观察点配对。 */
    static volatile Consumer<Path> fileCriticalExitProbe;
    /** 测试观察点：临时文件写完、原子替换前检查之前回调；仅用于验证超时/取消窗口。 */
    static volatile Consumer<Path> beforeFileReplaceProbe;

    private WriteCoordinator(Path root) {
        this.root = root;
    }

    public static WriteCoordinator forRoot(Path root) {
        // revert_turn 和快照服务会嵌套取锁。长路径、8.3 短路径和符号链接必须
        // 共用同一个可重入锁，且锁文件不能依赖首次调用时传入的别名。
        Path absolute = root.toAbsolutePath().normalize();
        Path workspace;
        try {
            workspace = absolute.toRealPath();
        } catch (NoSuchFileException missing) {
            // 创建新项目时根目录可能尚不存在。
            workspace = absolute;
        } catch (IOException failure) {
            throw new UncheckedIOException("无法确认工作区锁路径: " + absolute, failure);
        }
        return BY_ROOT.computeIfAbsent(workspace, WriteCoordinator::new);
    }

    /** 规范化锁键：绝对路径统一分隔符；大小写不敏感文件系统（dos 视图）上再统一小写。 */
    private static String lockKeyString(Path path) {
        String normalized = path.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("dos")) {
            normalized = normalized.toLowerCase(Locale.ROOT);
        }
        return normalized;
    }

    /** 调度器等包内组件复用的同一套资源键规则，保证计划依赖与实际锁键一致。 */
    static String normalizedLockKey(Path path) {
        return lockKeyString(path);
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
        if (IN_WRITE_CALLBACK.get()) {
            throw new IllegalStateException("写后回调中不能再次申请写入协调锁");
        }
        BatchPermit permit = ACTIVE_BATCH.get();
        if (permit != null) {
            return withBatchFileLock(permit, target, work);
        }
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
                    return runFileWork(target, work);
                } finally {
                    fileLock.unlock();
                }
            });
        } finally {
            workspaceGate.readLock().unlock();
        }
    }

    /**
     * 协调线程先拿工作区读锁 → JVM 的 osLockGate → 跨进程 write.lock，直到所有工作线程
     * 真正退出才关闭。锁文件不可用时返回 null，写段退回旧 withFileLock 路径以维持原降级行为。
     * Java 锁和 FileLock 都由打开它们的协调线程释放，绝不由工作线程释放。
     */
    BatchPermit openBatchPermit(Set<String> allowedKeys, long deadlineNanos,
                                BooleanSupplier workspaceUnchanged) {
        if (IN_WRITE_CALLBACK.get() || ACTIVE_BATCH.get() != null) {
            throw new IllegalStateException("写入批次不能在写后回调或已有写入批次内嵌套");
        }
        boolean workspaceHeld = false;
        boolean gateHeld = false;
        boolean permitCreated = false;
        FileChannel channel = null;
        try {
            long workspaceRemaining = deadlineNanos - System.nanoTime();
            if (workspaceRemaining <= 0
                    || !workspaceGate.readLock().tryLock(workspaceRemaining, TimeUnit.NANOSECONDS)) {
                throw new IllegalStateException("等待写入协调锁超时");
            }
            workspaceHeld = true;
            long gateRemaining = deadlineNanos - System.nanoTime();
            if (gateRemaining <= 0 || !osLockGate.tryLock(gateRemaining, TimeUnit.NANOSECONDS)) {
                throw new IllegalStateException("等待写入协调锁超时");
            }
            gateHeld = true;
            // 已在旧入口的锁内：复用旧的可重入路径，不重复申请同一 JVM 的 FileLock。
            if (osLockGate.getHoldCount() > 1 || osLockBroken.get()) return null;
            Path lockFile = root.resolve(".simplecli").resolve("write.lock");
            try {
                Files.createDirectories(lockFile.getParent());
                channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            } catch (IOException unavailable) {
                disableOsLock(unavailable);
                return null;
            }
            FileLock lock;
            try {
                lock = acquireCrossProcessLock(channel, deadlineNanos);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待跨进程写入锁时被中断", interrupted);
            } catch (IOException unavailable) {
                disableOsLock(unavailable);
                return null;
            }
            if (lock == null) {
                throw new IllegalStateException("等待跨进程写入锁超时");
            }
            BatchPermit permit = new BatchPermit(this, Set.copyOf(allowedKeys),
                    deadlineNanos, workspaceUnchanged, channel, lock, Thread.currentThread());
            permitCreated = true; // 凭证接管三层外锁及 channel 的生命周期
            channel = null;
            return permit;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待写入协调锁时被中断", interrupted);
        } finally {
            if (!permitCreated) {
                if (gateHeld) osLockGate.unlock();
                if (channel != null) closeQuietly(channel);
                if (workspaceHeld) workspaceGate.readLock().unlock();
            }
        }
    }

    /** 跨进程文件锁没有带时限的阻塞入口，用带截止时间的 tryLock 轮询，避免超过写段预算。 */
    private static FileLock acquireCrossProcessLock(FileChannel channel, long deadlineNanos)
            throws IOException, InterruptedException {
        while (true) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) return null;
            FileLock lock = channel.tryLock();
            if (lock != null) return lock;
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(20)));
        }
    }

    /** 供审批层在调用入口再次判断：批次锁内绝不允许等待人工输入。 */
    static boolean isBatchWriteThread() {
        return ACTIVE_BATCH.get() != null;
    }

    /** 只给调度器线程池绑定一次本段凭证，finally 中恢复旧值，不会泄漏到下一段/下一轮。 */
    static Scope bindBatchPermit(BatchPermit permit) {
        if (permit == null || permit.closed.get()) {
            throw new IllegalStateException("无效的批次写入凭证");
        }
        BatchPermit previous = ACTIVE_BATCH.get();
        ACTIVE_BATCH.set(permit);
        return () -> {
            if (previous == null) ACTIVE_BATCH.remove(); else ACTIVE_BATCH.set(previous);
        };
    }

    /** 在文件锁内、原子替换之前再次检查超时/取消；已开始原子替换的不回滚也不重试。 */
    void checkBeforeBatchMutation() {
        BatchPermit permit = ACTIVE_BATCH.get();
        if (permit != null) permit.ensureActive();
    }

    /** 写段内每次落盘前重新应用路径围栏；别名改指向或工作区变化时不复用旧文件授权。 */
    void recheckBatchPath(PathGuard guard, String original, Path planned) {
        BatchPermit permit = ACTIVE_BATCH.get();
        if (permit == null) return;
        permit.ensureAllowed(this, planned);
        if (!lockKey(guard.resolveSafe(original)).equals(lockKey(planned))) {
            throw new IllegalStateException("写入路径在批次准备与落盘之间发生变化，未修改文件");
        }
    }

    /** 写后 diff 与 LSP 的共享回调跨文件串行，回调本身不得借用批次凭证重新入锁。 */
    void publishAfterWrite(Runnable callback) {
        BatchPermit permit = ACTIVE_BATCH.get();
        if (permit == null) {
            callback.run();
            return;
        }
        permit.callbackGate.lock();
        boolean previous = IN_WRITE_CALLBACK.get();
        IN_WRITE_CALLBACK.set(true);
        try {
            callback.run();
        } finally {
            IN_WRITE_CALLBACK.set(previous);
            permit.callbackGate.unlock();
        }
    }

    private <T> T withBatchFileLock(BatchPermit permit, Path target, LockedWork<T> work) throws IOException {
        permit.ensureAllowed(this, target);
        ReentrantLock fileLock = fileLocks.computeIfAbsent(lockKey(target), key -> new ReentrantLock());
        long remaining = permit.remainingNanos();
        boolean locked;
        try {
            locked = remaining > 0 && fileLock.tryLock(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待文件写入锁时被中断", interrupted);
        }
        if (!locked) {
            throw new IllegalStateException("等待文件写入锁超时");
        }
        try {
            permit.ensureActive();
            return runFileWork(target, work);
        } finally {
            fileLock.unlock();
        }
    }

    private <T> T runFileWork(Path target, LockedWork<T> work) throws IOException {
        Consumer<Path> entry = fileCriticalEntryProbe;
        if (entry != null) {
            try { entry.accept(target); } catch (RuntimeException ignored) { /* 测试观察点不改变写入 */ }
        }
        try {
            checkBeforeBatchMutation();
            return work.run();
        } finally {
            Consumer<Path> exit = fileCriticalExitProbe;
            if (exit != null) {
                try { exit.accept(target); } catch (RuntimeException ignored) { /* 测试观察点不改变写入 */ }
            }
        }
    }

    @FunctionalInterface
    interface Scope extends AutoCloseable {
        @Override void close();
    }

    /** 受限凭证：只允许本协调器、本段列出的资源，且只能在打开它的线程关闭。 */
    static final class BatchPermit implements AutoCloseable {
        private final WriteCoordinator coordinator;
        private final Set<String> allowedKeys;
        private final long deadlineNanos;
        private final BooleanSupplier workspaceUnchanged;
        private final FileChannel channel;
        private final FileLock crossProcessLock;
        private final Thread owner;
        private final ReentrantLock callbackGate = new ReentrantLock();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private BatchPermit(WriteCoordinator coordinator, Set<String> allowedKeys,
                            long deadlineNanos, BooleanSupplier workspaceUnchanged,
                            FileChannel channel, FileLock lock, Thread owner) {
            this.coordinator = coordinator;
            this.allowedKeys = allowedKeys;
            this.deadlineNanos = deadlineNanos;
            this.workspaceUnchanged = workspaceUnchanged;
            this.channel = channel;
            this.crossProcessLock = lock;
            this.owner = owner;
        }

        private void ensureAllowed(WriteCoordinator actual, Path target) {
            ensureActive();
            if (actual != coordinator || !allowedKeys.contains(lockKeyString(target))) {
                throw new IllegalStateException("写入目标与批次授权的工作区或文件不一致");
            }
        }

        private long remainingNanos() {
            return deadlineNanos - System.nanoTime();
        }

        private void ensureActive() {
            if (closed.get() || remainingNanos() <= 0
                    || Thread.currentThread().isInterrupted() || CancellationContext.isCancelled()
                    || !workspaceUnchanged.getAsBoolean()) {
                throw new IllegalStateException("写入批次已取消、超时、关闭或工作区已变化，禁止继续修改文件");
            }
        }

        @Override
        public void close() {
            if (Thread.currentThread() != owner) {
                throw new IllegalStateException("只能由获锁的协调线程关闭批次写入凭证");
            }
            if (!closed.compareAndSet(false, true)) return;
            try {
                try { crossProcessLock.release(); } catch (IOException ignored) { /* 已完成的写入不重试 */ }
                closeQuietly(channel);
            } finally {
                coordinator.osLockGate.unlock();
                coordinator.workspaceGate.readLock().unlock();
            }
        }
    }

    /** 整工作区独占：持有期间阻塞所有经协调器的文件写入，完成后版本计数整体失效。 */
    public <T> T withWorkspaceLock(LockedWork<T> work) throws IOException {
        if (ACTIVE_BATCH.get() != null || IN_WRITE_CALLBACK.get()) {
            throw new IllegalStateException("写入批次或写后回调中不能申请工作区独占锁");
        }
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
     * 严格工作区独占锁：用于文件恢复等不能降级的整工作区操作。
     * 与旧入口顺序一致：写锁 → osLockGate → 跨进程 .simplecli/write.lock。
     * 锁文件打不开、之前已判定不可用、其他进程/线程长期持锁或等待超时都直接失败，
     * 不会降级为进程内互斥，也不运行写入体。
     */
    public <T> T withWorkspaceExclusiveLock(long timeoutMillis, LockedWork<T> work) throws IOException {
        if (work == null) {
            throw new IllegalArgumentException("缺少锁内执行体");
        }
        if (ACTIVE_BATCH.get() != null || IN_WRITE_CALLBACK.get()) {
            throw new IllegalStateException("写入批次或写后回调中不能申请工作区独占锁");
        }
        long timeout = Math.max(1L, timeoutMillis);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        boolean workspaceHeld = false;
        boolean gateHeld = false;
        FileChannel channel = null;
        FileLock lock = null;
        try {
            long remaining = deadline - System.nanoTime();
            boolean locked;
            try {
                locked = remaining > 0
                        && workspaceGate.writeLock().tryLock(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待工作区独占锁时被中断", interrupted);
            }
            if (!locked) {
                throw new IOException("等待工作区独占锁超时，未修改任何文件");
            }
            workspaceHeld = true;
            remaining = deadline - System.nanoTime();
            try {
                locked = remaining > 0 && osLockGate.tryLock(remaining, TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("等待跨进程工作区锁时被中断", interrupted);
            }
            if (!locked) {
                throw new IOException("等待跨进程工作区锁超时，未修改任何文件");
            }
            gateHeld = true;
            if (osLockGate.getHoldCount() > 1) {
                throw new IOException("不能嵌套申请严格工作区独占锁");
            }
            if (osLockBroken.get()) {
                throw new IOException("跨进程协作锁此前不可用，拒绝在缺少跨进程互斥时恢复工作区");
            }
            Path lockFile = root.resolve(".simplecli").resolve("write.lock");
            try {
                Files.createDirectories(lockFile.getParent());
                channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            } catch (IOException unavailable) {
                throw new IOException("无法打开跨进程工作区锁，拒绝恢复工作区: "
                        + unavailable.getMessage(), unavailable);
            }
            while (true) {
                remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IOException("等待跨进程工作区锁超时，未修改任何文件");
                }
                try {
                    lock = channel.tryLock();
                } catch (java.nio.channels.OverlappingFileLockException overlap) {
                    lock = null;
                } catch (IOException unavailable) {
                    throw new IOException("申请跨进程工作区锁失败，拒绝恢复工作区: "
                            + unavailable.getMessage(), unavailable);
                }
                if (lock != null) {
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(20)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待跨进程工作区锁时被中断", interrupted);
                }
            }
            return work.run();
        } finally {
            if (lock != null) {
                try {
                    lock.release();
                } catch (IOException ignored) {
                }
            }
            if (channel != null) {
                closeQuietly(channel);
            }
            if (gateHeld) {
                osLockGate.unlock();
            }
            if (workspaceHeld) {
                versions.clear();
                lastWrites.clear();
                workspaceGate.writeLock().unlock();
            }
        }
    }

    /**
     * 临时文件 + 原子替换写回；成功后递增该文件的版本计数并记录替换区段。
     * 失败时临时文件在 finally 中清理，不残留。
     */
    public void writeAtomically(Path target, String content, Charset charset) throws IOException {
        writeAtomically(target, content, charset, new int[][]{{0, content.length()}}, null);
    }

    /**
     * 带替换区段的写回（edit_file 用）：区段是新文本在结果内容中的位置，
     * 后续并发编辑命中同一区段时报冲突。write_file 走整文件区段。
     */
    public void writeAtomically(Path target, String content, Charset charset, int[][] replacementSpans)
            throws IOException {
        writeAtomically(target, content, charset, replacementSpans, null);
    }

    /**
     * 临时文件写完、原子替换前再检查批次截止时间、取消与路径；{@code beforeReplace} 可为空，
     * 非空时由调用方补充路径围栏复核。检查失败抛运行时异常，临时文件仍会清理且不替换目标。
     */
    void writeAtomically(Path target, String content, Charset charset, int[][] replacementSpans,
                         Runnable beforeReplace) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), target.getFileName() + ".simplecli-tmp-", ".tmp");
        try {
            Files.writeString(temp, content, charset);
            Consumer<Path> replaceProbe = beforeFileReplaceProbe;
            if (replaceProbe != null) {
                try { replaceProbe.accept(target); } catch (RuntimeException ignored) { /* 观察点不改变写入 */ }
            }
            // 临时文件可能很大或磁盘较慢：写入期间跨过截止时间或收到取消时，不得再原子替换。
            checkBeforeBatchMutation();
            if (beforeReplace != null) beforeReplace.run();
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
