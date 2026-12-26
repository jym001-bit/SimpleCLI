package com.simplecli.runtime.task;

import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.runtime.RootTaskScope;
import java.io.Closeable;
import java.time.Duration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

public class DurableTaskManager implements Closeable {
    private final Path dbPath;
    private final TaskRunner runner;
    private final int workerCount;
    private final Connection connection;
    private final Map<String, ClaimedRun> runningTasks = new ConcurrentHashMap<>();
    /** 本实例的领取标识：写入 owner 列，回写/取消/续租都校验它。 */
    private final String instanceId = "mgr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private static final Duration CANCEL_CLEANUP_WAIT = Duration.ofSeconds(2);
    /** 运行租约：领取和续租都写到 lease_until，别的实例只恢复租约已过期的行。 */
    private static final Duration LEASE_DURATION = Duration.ofSeconds(90);
    private static final Duration LEASE_RENEW_INTERVAL = LEASE_DURATION.dividedBy(3);
    private static final int RESULT_PERSIST_MAX_ATTEMPTS = 2;
    private ExecutorService workers;
    private ScheduledExecutorService leaseKeeper;
    private volatile boolean running;
    /** 工作区准入门：检查中/PENDING/FAILED/恢复中禁止 claimNext；CLEAN 后初始化或唤醒一次。 */
    private final Object admissionGate = new Object();
    /** 显式阻塞开关；默认放行（独立创建的管理器/旧测试不变），本地交互 CLI 在启动扫描前显式阻塞。 */
    private volatile boolean admissionBlocked;
    private volatile String admissionReason = "";
    private volatile boolean admissionEverOpened;
    /** 可选的项目根：设置后领取前同时检查该工作区的进程内状态并登记后台运行票据。 */
    private volatile Path workspaceRoot;
    /** 当前已领取运行许可的 Worker 数（不含空闲 Worker）；用于有界等待真实结束。 */
    private int activeRuns;
    /** 工作区票据释放失败后的暂停原因；一旦置位不自动清除，避免错误放行后续工作。 */
    private String ticketReleaseFailureReason = "";

    /** 空闲等待默认 300 ms（与旧实现周期对齐）；测试可通过包内 setter 注入更长等待窗口。 */
    private static final long IDLE_WAIT_MILLIS = 300L;
    private static final long INITIAL_FAILURE_BACKOFF_MILLIS = 100L;
    private static final long MAX_FAILURE_BACKOFF_MILLIS = 1_000L;
    private static final long FAILURE_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private volatile long idleWaitMillis = IDLE_WAIT_MILLIS;

    /** 失败阶段：领取与基础设施异常分开计数、分别限频，有限枚举避免按动态消息无限建表。 */
    enum FailureStage {
        ADMISSION("准入检查", "准入检查"),
        CLAIM("领取任务", "领取"),
        RESULT_PERSISTENCE("结果持久化", "结果持久化"),
        CLEANUP("清理状态更新", "清理状态更新"),
        PERMIT_RELEASE("运行许可释放", "运行许可释放"),
        LOOP_FALLBACK("Worker 循环", "Worker 循环");

        private final String actionLabel;
        private final String cumulativeLabel;

        FailureStage(String actionLabel, String cumulativeLabel) {
            this.actionLabel = actionLabel;
            this.cumulativeLabel = cumulativeLabel;
        }

        String actionLabel() { return actionLabel; }
        String cumulativeLabel() { return cumulativeLabel; }
    }

    record FailureEvent(int workerId, FailureStage stage, String exceptionClass,
                        long consecutive, long total, long delayMillis, boolean logged) {
    }

    /**
     * 任务通知版本与空闲等待监视器：只用于“有新工作/状态变化”的本地唤醒，
     * 与 SQLite 行里的 execution 执行代次完全无关。等待时只持有这一把监视器，
     * 不持 this、不占运行许可/工作区票据、不做数据库或文件 IO。
     */
    private final Object notificationMonitor = new Object();
    private long notificationVersion;
    private final Object failureLogLock = new Object();
    private final EnumMap<FailureStage, AtomicLong> stageFailureCounts = new EnumMap<>(FailureStage.class);
    private final EnumMap<FailureStage, AtomicLong> stageFailureLogCounts = new EnumMap<>(FailureStage.class);
    private final EnumMap<FailureStage, Long> lastFailureLogNanos = new EnumMap<>(FailureStage.class);
    /** 单调时间源；仅供日志限频测试替换，默认 System::nanoTime。 */
    volatile LongSupplier logNanoClock = System::nanoTime;

    // === 仅包内测试使用的只读观察点（不提供公共控制 API，热路径不打印每次查询） ===
    private final AtomicLong claimAttempts = new AtomicLong();
    private final AtomicLong emptyClaims = new AtomicLong();
    private final AtomicLong permitGrants = new AtomicLong();
    private final AtomicLong permitCloses = new AtomicLong();
    private final AtomicLong workspaceAdmissionChecks = new AtomicLong();
    private final AtomicLong idleWaitEntries = new AtomicLong();
    private final AtomicLong idleWaitSkips = new AtomicLong();
    private final AtomicLong idleWaitBlocks = new AtomicLong();

    /** 仅测试使用：空领取后、进入空闲等待前的同步注入点（用于确定性制造入队时序）。 */
    volatile Runnable testAfterEmptyClaimBeforeWaitHook;
    /** 仅测试使用：在 claimNext 实际查询前抛出 SQL/运行时异常，模拟数据库领取故障。 */
    volatile ClaimFailureInjector testClaimFailureInjector;
    /** 仅测试使用：准入判断前抛异常，模拟准入检查持续失败。 */
    volatile Runnable testAdmissionCheckFailureHook;
    /** 仅测试使用：已取得工作区票据、增加 activeRuns 后、构造 RunPermit 前抛异常。 */
    volatile Runnable testBeforePermitConstructionHook;
    /** 仅测试使用：RunPermit.close 归还工作区票据前抛异常，模拟票据释放失败。 */
    volatile Runnable testBeforeTicketCloseHook;
    /** 仅测试使用：领取事务提交成功后的故障注入（模拟提交后读回/恢复连接失败）。 */
    volatile Runnable testAfterClaimCommitHook;
    /** 仅测试使用：worker 写终态前后故障注入。 */
    volatile Runnable testBeforeTerminalWriteHook;
    volatile Runnable testAfterTerminalWriteHook;
    /** 仅测试使用：清理状态更新前注入，可按状态决定是否失败；抛 RuntimeException 模拟写库失败。 */
    volatile Consumer<TaskCleanupState> testBeforeCleanupUpdateHook;
    /** 仅测试使用：仅在设置了观察器时记录结构化失败事件，生产默认无额外内存增长。 */
    volatile Consumer<FailureEvent> testFailureObserver;

    @FunctionalInterface
    interface ClaimFailureInjector {
        void beforeClaim() throws SQLException;
    }

    long claimAttemptCount() {
        return claimAttempts.get();
    }

    long emptyClaimCount() {
        return emptyClaims.get();
    }

    long permitGrantCount() {
        return permitGrants.get();
    }

    long permitCloseCount() {
        return permitCloses.get();
    }

    long workspaceAdmissionCheckCount() {
        return workspaceAdmissionChecks.get();
    }

    long idleWaitEntryCount() {
        return idleWaitEntries.get();
    }

    long idleWaitSkipCount() {
        return idleWaitSkips.get();
    }

    long idleWaitBlockCount() {
        return idleWaitBlocks.get();
    }

    long claimFailureCount() {
        return failureCount(FailureStage.CLAIM);
    }

    long claimFailureLogCount() {
        return failureLogCount(FailureStage.CLAIM);
    }

    long failureCount(FailureStage stage) {
        return stageFailureCounts.get(stage).get();
    }

    long failureLogCount(FailureStage stage) {
        return stageFailureLogCounts.get(stage).get();
    }

    int activeRunCount() {
        synchronized (admissionGate) {
            return activeRuns;
        }
    }

    int runningTaskCount() {
        return runningTasks.size();
    }

    void renewLeasesOnceForTest() {
        renewLeases();
    }

    /** 仅测试使用：注入更长的空闲等待窗口以确定性验证条件唤醒，默认仍为 300 ms。 */
    void setIdleWaitMillis(long millis) {
        this.idleWaitMillis = Math.max(1L, millis);
    }

    public DurableTaskManager(Path dbPath, TaskRunner runner, int workerCount) throws SQLException {
        this.dbPath = dbPath;
        this.runner = runner;
        this.workerCount = Math.max(1, workerCount);
        for (FailureStage stage : FailureStage.values()) {
            stageFailureCounts.put(stage, new AtomicLong());
            stageFailureLogCounts.put(stage, new AtomicLong());
        }
        try {
            Files.createDirectories(dbPath.getParent());
        } catch (Exception e) {
            throw new SQLException("无法创建任务数据库目录: " + e.getMessage(), e);
        }
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        initTables();
        recoverRunningTasks();
    }

    public static DurableTaskManager openDefault(TaskRunner runner) throws SQLException {
        return new DurableTaskManager(defaultDbPath(), runner, workerCount());
    }

    public static Path defaultDbPath() {
        String configured = System.getProperty("simplecli.task.dir");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("SIMPLECLI_TASK_DIR");
        }
        if (configured == null || configured.isBlank()) {
            configured = Path.of(System.getProperty("user.home"), ".simplecli", "tasks").toString();
        }
        return Path.of(configured).resolve("tasks.db");
    }

    private static int workerCount() {
        String configured = System.getProperty("simplecli.task.workers");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("SIMPLECLI_TASK_WORKERS");
        }
        if (configured == null || configured.isBlank()) {
            return 2;
        }
        try {
            return Math.max(1, Integer.parseInt(configured.trim()));
        } catch (NumberFormatException e) {
            return 2;
        }
    }
    //创建默认固定线程池 进入workLoop循环
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        workers = Executors.newFixedThreadPool(workerCount, r -> {
            Thread thread = new Thread(r, "simplecli-task-worker");
            thread.setDaemon(true);
            return thread;
        });
        for (int i = 0; i < workerCount; i++) {
            int workerId = i + 1;
            workers.submit(() -> workerLoop(workerId));
        }
        leaseKeeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "simplecli-task-lease-keeper");
            thread.setDaemon(true);
            return thread;
        });
        leaseKeeper.scheduleWithFixedDelay(this::renewLeases, LEASE_RENEW_INTERVAL.toMillis(),
                LEASE_RENEW_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }

    // === 工作区准入门 ===

    /**
     * 阻塞后台领取：检查中、PENDING、FAILED、恢复中不允许 claimNext、
     * 不调用模型或工具。查询和取消不受影响。等待不忙轮询、不持数据库事务、不阻止 close。
     */
    public void blockAdmission(String reason) {
        synchronized (admissionGate) {
            admissionBlocked = true;
            admissionReason = reason == null || reason.isBlank() ? "工作区检查未通过，后台任务暂停领取" : reason;
            admissionGate.notifyAll();
        }
    }

    /** 状态变为 CLEAN 后唤醒一次；重复调用不会重复建线程池。 */
    public void openAdmission() {
        synchronized (admissionGate) {
            admissionBlocked = false;
            admissionReason = "";
            admissionEverOpened = true;
            admissionGate.notifyAll();
        }
        signalTaskNotification();
    }

    /** 绑定项目根：Worker 领取前会原子检查该工作区的检查/待恢复/恢复状态并登记运行票据。 */
    public void setWorkspaceRoot(Path projectRoot) {
        Path normalized = projectRoot == null ? null
                : projectRoot.toAbsolutePath().normalize();
        boolean changed;
        synchronized (admissionGate) {
            Path previous = this.workspaceRoot;
            changed = previous == null ? normalized != null : !previous.equals(normalized);
            this.workspaceRoot = normalized;
            admissionGate.notifyAll();
        }
        if (changed) {
            signalTaskNotification();
        }
    }

    public boolean admissionBlocked() {
        synchronized (admissionGate) {
            return admissionBlocked;
        }
    }

    public String admissionReason() {
        synchronized (admissionGate) {
            if (!ticketReleaseFailureReason.isBlank()) {
                return ticketReleaseFailureReason;
            }
            return admissionReason;
        }
    }

    /** 新增任务时建议拒绝：给出可诊断的恢复提示。 */
    public boolean shouldRejectNewTasks() {
        return denialReason() != null;
    }

    /** 当前拒绝原因（显式门、票据释放失败或项目工作区状态）；null 表示允许。 */
    private String denialReason() {
        synchronized (admissionGate) {
            if (!ticketReleaseFailureReason.isBlank()) {
                return ticketReleaseFailureReason;
            }
            if (admissionBlocked) {
                return admissionReason == null || admissionReason.isBlank()
                        ? "工作区检查未通过，后台任务暂停领取" : admissionReason;
            }
        }
        Path root = workspaceRoot;
        if (root != null) {
            workspaceAdmissionChecks.incrementAndGet();
        }
        return root == null ? null : com.simplecli.snapshot.WorkspaceActivityAccess.admissionDeniedReason(root);
    }

    /** 阻塞期间可查询。 */
    public boolean admissionEverOpened() {
        synchronized (admissionGate) {
            return admissionEverOpened;
        }
    }

    /** 运行许可：持有期间登记一个后台任务，关闭时归还；空闲 Worker 不持有。 */
    private final class RunPermit implements AutoCloseable {
        private final com.simplecli.snapshot.WorkspaceActivityAccess.BackgroundTicket ticket;
        private final boolean[] closed = new boolean[1];

        private RunPermit(com.simplecli.snapshot.WorkspaceActivityAccess.BackgroundTicket ticket) {
            this.ticket = ticket;
        }

        @Override
        public void close() {
            synchronized (admissionGate) {
                if (closed[0]) {
                    return;
                }
                closed[0] = true;
                permitCloses.incrementAndGet();
                if (activeRuns > 0) {
                    activeRuns--;
                }
                admissionGate.notifyAll();
            }
            if (ticket != null) {
                try {
                    Runnable hook = testBeforeTicketCloseHook;
                    if (hook != null) {
                        hook.run();
                    }
                    ticket.close();
                } catch (RuntimeException | Error releaseFailure) {
                    // 不盲目重复 close；activeRuns 已减少但工作区票据未确认释放，暂停后续领取并报告原因。
                    synchronized (admissionGate) {
                        if (ticketReleaseFailureReason.isBlank()) {
                            ticketReleaseFailureReason =
                                    "后台任务工作区票据释放失败，后台任务已暂停领取，请重启任务管理器";
                        }
                        admissionGate.notifyAll();
                    }
                    throw releaseFailure;
                }
            }
        }
    }

    private void releaseTicketAfterFailure(
            com.simplecli.snapshot.WorkspaceActivityAccess.BackgroundTicket ticket,
            Throwable primaryFailure) {
        if (ticket == null) {
            return;
        }
        try {
            ticket.close();
        } catch (RuntimeException releaseFailure) {
            pauseForTicketReleaseFailure();
            primaryFailure.addSuppressed(releaseFailure);
        }
    }

    private void pauseForTicketReleaseFailure() {
        synchronized (admissionGate) {
            if (ticketReleaseFailureReason.isBlank()) {
                ticketReleaseFailureReason =
                        "后台任务工作区票据释放失败，后台任务已暂停领取，请重启任务管理器";
            }
            admissionGate.notifyAll();
        }
    }

    /**
     * 短期任务运行许可：领取前取得；领取失败、没有任务、取消、执行结束、异常都要归还。
     * 检查中/PENDING/FAILED/恢复中不发放新许可；已在跑的任务真实结束后才归还计数。
     * 不忙轮询：等待条件变量或短时有界等待，不持数据库事务，不阻止 close。
     */
    private RunPermit acquireRunPermit(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        while (running) {
            Runnable admissionHook = testAdmissionCheckFailureHook;
            if (admissionHook != null) {
                admissionHook.run();
            }
            String denied = denialReason();
            if (denied != null) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return null;
                }
                synchronized (admissionGate) {
                    admissionGate.wait(Math.min(Math.max(1, remaining / 1_000_000), 50));
                }
                continue;
            }
            Path root = workspaceRoot;
            com.simplecli.snapshot.WorkspaceActivityAccess.BackgroundTicket ticket = null;
            if (root != null) {
                ticket = com.simplecli.snapshot.WorkspaceActivityAccess.tryBeginBackgroundTask(root);
                if (ticket == null) {
                    // 工作区状态刚变化（检查中/待恢复/恢复中）：有界等待后重试。
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return null;
                    }
                    synchronized (admissionGate) {
                        admissionGate.wait(Math.min(Math.max(1, remaining / 1_000_000), 50));
                    }
                    continue;
                }
            }
            boolean blockedAfterTicket = false;
            RuntimeException constructionFailure = null;
            synchronized (admissionGate) {
                if (admissionBlocked || !running) {
                    blockedAfterTicket = true;
                } else {
                    activeRuns++;
                    try {
                        Runnable beforeConstruction = testBeforePermitConstructionHook;
                        if (beforeConstruction != null) {
                            beforeConstruction.run();
                        }
                        RunPermit permit = new RunPermit(ticket);
                        permitGrants.incrementAndGet();
                        return permit;
                    } catch (RuntimeException failure) {
                        // 仅回退本轮已成功增加的 activeRuns；尚未登记许可发放计数。
                        activeRuns--;
                        admissionGate.notifyAll();
                        constructionFailure = failure;
                    }
                }
            }
            if (constructionFailure != null) {
                releaseTicketAfterFailure(ticket, constructionFailure);
                throw constructionFailure;
            }
            if (blockedAfterTicket) {
                if (ticket != null) {
                    try {
                        ticket.close();
                    } catch (RuntimeException releaseFailure) {
                        pauseForTicketReleaseFailure();
                        throw releaseFailure;
                    }
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return null;
                }
                synchronized (admissionGate) {
                    admissionGate.wait(Math.min(Math.max(1, remaining / 1_000_000), 10));
                }
            }
        }
        return null;
    }

    /** 等待已在跑的任务真实结束（有界）；不把暂停误判为执行失败。 */
    public boolean awaitRunningTasksExit(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        while (true) {
            long remaining = deadline - System.nanoTime();
            synchronized (admissionGate) {
                if (runningTasks.isEmpty() && activeRuns == 0) {
                    return true;
                }
                if (remaining <= 0) {
                    return false;
                }
                admissionGate.wait(Math.min(Math.max(1, remaining / 1_000_000), 50));
            }
        }
    }

    /** 把任务存入数据库；工作区检查未通过时建议拒绝并给出恢复提示。 */
    public synchronized DurableTask enqueue(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("任务内容不能为空");
        }
        String denied = denialReason();
        if (denied != null) {
            throw new IllegalStateException("工作区检查未通过，暂不接受新的后台任务: " + denied);
        }
        String id = "task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String now = Instant.now().toString();
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO runtime_tasks (id, status, prompt, created_at, cleanup_state)
                VALUES (?, ?, ?, ?, 'not_started')
                """)) {
            ps.setString(1, id);
            ps.setString(2, TaskStatus.ENQUEUED.value());
            ps.setString(3, prompt.trim());
            ps.setString(4, now);
            ps.executeUpdate();//插入这条待执行的任务存放到数据库
            notifyAll();//通知后台进程
            // 提交成功后才推进通知版本并唤醒空闲 Worker；阻塞转开放、根变化、关闭同理。
            signalTaskNotification();
            synchronized (admissionGate) {
                admissionGate.notifyAll();
            }
            return find(id).orElseThrow();
        } catch (SQLException e) {
            throw new IllegalStateException("提交后台任务失败: " + e.getMessage(), e);
        }
    }

    public synchronized List<DurableTask> list(int limit) {
        int bounded = Math.max(1, Math.min(limit, 100));
        List<DurableTask> tasks = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT * FROM runtime_tasks
                ORDER BY created_at DESC
                LIMIT ?
                """)) {
            ps.setInt(1, bounded);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tasks.add(fromRow(rs));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取后台任务失败: " + e.getMessage(), e);
        }
        return tasks;
    }

    public synchronized Optional<DurableTask> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM runtime_tasks WHERE id = ?")) {
            ps.setString(1, id.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(fromRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取后台任务失败: " + e.getMessage(), e);
        }
    }

    public boolean cancel(String id) {
        RootTaskScope scope;
        RowClaim claim;
        synchronized (this) {
            Optional<DurableTask> current = find(id);
            if (current.isEmpty() || current.get().terminal()) return false;
            claim = rowClaim(id);
            // 归属校验：行被别的实例领取且仍在执行时，本实例不能替它取消，去所属进程取消
            if (claim.owner() != null && !instanceId.equals(claim.owner())) {
                return false;
            }
            ClaimedRun run = runningTasks.get(id);
            scope = run == null ? null : run.scope();
            if (scope != null) scope.requestCancel();
            markTerminalFromCancel(id, claim.execution(), TaskStatus.CANCELED, current.get().result(), "用户取消",
                    current.get().startedAt(), ExecutionOutcome.Reason.CANCELLED);
            try {
                updateCleanupState(id, claim.execution(),
                        scope == null ? TaskCleanupState.NOT_STARTED : TaskCleanupState.CANCEL_REQUESTED);
            } catch (RuntimeException cleanupFailure) {
                recordFailure(0, FailureStage.CLEANUP, cleanupFailure, 1L, 0L);
            }
            notifyAll();
        }
        if (scope != null) {
            boolean stopped = false;
            try { stopped = scope.awaitStopped(CANCEL_CLEANUP_WAIT); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            // 确认成功时 Worker 已在发信号前提交结果与 stopped 清理状态，无需补写；
            // 等待超时保留未确认状态，迟到结果不得覆盖取消终态
            if (!stopped) {
                synchronized (this) {
                    try {
                        updateCleanupState(id, claim.execution(), TaskCleanupState.INCOMPLETE);
                    } catch (RuntimeException cleanupFailure) {
                        recordFailure(0, FailureStage.CLEANUP, cleanupFailure, 1L, 0L);
                    }
                }
            }
        }
        return true;
    }

    public Path dbPath() {
        return dbPath;
    }

    private long currentNotificationVersion() {
        synchronized (notificationMonitor) {
            return notificationVersion;
        }
    }

    /** 有新工作或相关状态变化时推进版本并唤醒空闲等待；归还运行许可不调用这里。 */
    private void signalTaskNotification() {
        synchronized (notificationMonitor) {
            notificationVersion++;
            notificationMonitor.notifyAll();
        }
    }

    /**
     * 空闲等待：在无事务、无工作区票据、无运行许可的情况下有界等待。
     * 每次唤醒重新按条件与剩余时间判断，截止时间用 System.nanoTime 计算，避免 wait(0) 无限等待。
     * 若在进入等待前版本已变化（查询后、等待前入队）或管理器已关闭，直接返回让 Worker 重新判断。
     */
    private void awaitIdle(long observedVersion) throws InterruptedException {
        idleWaitEntries.incrementAndGet();
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, idleWaitMillis));
        boolean waited = false;
        synchronized (notificationMonitor) {
            while (running && notificationVersion == observedVersion) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                if (!waited) {
                    waited = true;
                    idleWaitBlocks.incrementAndGet();
                }
                notificationMonitor.wait(Math.max(1L, remaining / 1_000_000L));
            }
            if (!waited) {
                idleWaitSkips.incrementAndGet();
            }
        }
    }

    /** 异常退避等待：可被 close 唤醒，入队通知不会把它从退避中提前放出来。 */
    private void awaitFailureBackoff(long delayMillis) throws InterruptedException {
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, delayMillis));
        synchronized (notificationMonitor) {
            while (running) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                notificationMonitor.wait(Math.max(1L, remaining / 1_000_000L));
            }
        }
    }

    private static long failureBackoffMillis(long failureStreak) {
        long shift = Math.min(Math.max(failureStreak - 1L, 0L), 4L);
        return Math.min(MAX_FAILURE_BACKOFF_MILLIS,
                INITIAL_FAILURE_BACKOFF_MILLIS << shift);
    }

    private static long incrementSaturated(long value) {
        return value >= Long.MAX_VALUE ? Long.MAX_VALUE : value + 1L;
    }

    private static long incrementSaturated(AtomicLong counter) {
        return counter.updateAndGet(previous ->
                previous >= Long.MAX_VALUE ? Long.MAX_VALUE : previous + 1L);
    }

    private void recordFailure(int workerId, FailureStage stage, Throwable failure,
                               long consecutive, long delayMillis) {
        long total = incrementSaturated(stageFailureCounts.get(stage));
        boolean emit;
        synchronized (failureLogLock) {
            long now = logNanoClock.getAsLong();
            Long last = lastFailureLogNanos.get(stage);
            emit = last == null || now - last >= FAILURE_LOG_INTERVAL_NANOS;
            if (emit) {
                lastFailureLogNanos.put(stage, now);
            }
        }
        if (emit) {
            stageFailureLogCounts.get(stage).incrementAndGet();
            String workerLabel = workerId > 0 ? "Worker #" + workerId : "调用方";
            System.err.println("[后台任务] " + stage.actionLabel() + "异常（"
                    + failure.getClass().getSimpleName() + "），当前 Worker 连续失败 " + consecutive
                    + " 次，管理器累计" + stage.cumulativeLabel() + "失败 " + total
                    + " 次，本次退避 " + delayMillis + " ms（" + workerLabel + "）");
        }
        Consumer<FailureEvent> observer = testFailureObserver;
        if (observer != null) {
            try {
                observer.accept(new FailureEvent(workerId, stage, failure.getClass().getSimpleName(),
                        consecutive, total, delayMillis, emit));
            } catch (RuntimeException ignoredObserverFailure) {
                // 测试观察器不得影响真实任务处理。
            }
        }
    }

    /** 每个 Worker 独立的基础设施阶段连续失败状态；与领取失败局部变量分开。 */
    private static final class WorkerFailureTracker {
        private final long[] streaks = new long[FailureStage.values().length];

        long record(FailureStage stage) {
            int index = stage.ordinal();
            streaks[index] = incrementSaturated(streaks[index]);
            return streaks[index];
        }

        void reset(FailureStage stage) {
            streaks[stage.ordinal()] = 0L;
        }
    }

    /** 本轮异常汇总：多个阶段同时失败只触发一次退避，取本轮所有失败退避的最大值。 */
    private static final class RoundState {
        long maxBackoffMillis;
        boolean failureWait;
        boolean idle;

        void noteFailure(long delayMillis) {
            failureWait = true;
            if (delayMillis > maxBackoffMillis) {
                maxBackoffMillis = delayMillis;
            }
        }
    }

    private long recordWorkerFailure(int workerId, FailureStage stage, Throwable failure,
                                     long consecutive, RoundState round) {
        long delay = failureBackoffMillis(consecutive);
        recordFailure(workerId, stage, failure, consecutive, delay);
        if (round != null) {
            round.noteFailure(delay);
        }
        return delay;
    }

    private void workerLoop(int workerId) {
        Thread.currentThread().setName("simplecli-task-worker-" + workerId);
        long consecutiveClaimFailures = 0L;
        WorkerFailureTracker failures = new WorkerFailureTracker();
        while (running) {
            long observedVersion = currentNotificationVersion();
            RoundState round = new RoundState();
            RunPermit permit = null;
            try {
                try {
                    permit = acquireRunPermit(300);
                    failures.reset(FailureStage.ADMISSION);
                } catch (RuntimeException admissionFailure) {
                    long streak = failures.record(FailureStage.ADMISSION);
                    recordWorkerFailure(workerId, FailureStage.ADMISSION, admissionFailure, streak, round);
                    // 未确认准入时不能查库或执行任务。
                }
                if (permit != null) {
                    Claim claim = null;
                    boolean claimQuerySucceeded = false;
                    try {
                        RootTaskScope scope = new RootTaskScope();//任务运行的控制对象
                        claim = claimNext(scope);
                        consecutiveClaimFailures = 0L;
                        claimQuerySucceeded = true;
                    } catch (SQLException | RuntimeException claimFailure) {
                        consecutiveClaimFailures = incrementSaturated(consecutiveClaimFailures);
                        recordWorkerFailure(workerId, FailureStage.CLAIM, claimFailure,
                                consecutiveClaimFailures, round);
                    }
                    if (claimQuerySucceeded) {
                        if (claim == null) {
                            round.idle = true;
                        } else {
                            runClaimedTask(claim, workerId, failures, round);
                        }
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException unexpected) {
                long streak = failures.record(FailureStage.LOOP_FALLBACK);
                recordWorkerFailure(workerId, FailureStage.LOOP_FALLBACK, unexpected, streak, round);
            } finally {
                if (permit != null) {
                    try {
                        permit.close();
                        failures.reset(FailureStage.PERMIT_RELEASE);
                    } catch (RuntimeException releaseFailure) {
                        long streak = failures.record(FailureStage.PERMIT_RELEASE);
                        recordWorkerFailure(workerId, FailureStage.PERMIT_RELEASE, releaseFailure,
                                streak, round);
                    }
                }
            }
            if (!running) {
                break;
            }
            try {
                if (round.failureWait) {
                    awaitFailureBackoff(round.maxBackoffMillis);
                } else if (round.idle) {
                    Runnable hook = testAfterEmptyClaimBeforeWaitHook;
                    if (hook != null) {
                        hook.run();
                    }
                    awaitIdle(observedVersion);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException unexpected) {
                long streak = failures.record(FailureStage.LOOP_FALLBACK);
                long delay = failureBackoffMillis(streak);
                recordFailure(workerId, FailureStage.LOOP_FALLBACK, unexpected, streak, delay);
                try {
                    awaitFailureBackoff(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            // 处理完任务立即尝试下一条，不在有积压时强加 300 ms 延迟。
        }
    }

    private void runClaimedTask(Claim claim, int workerId, WorkerFailureTracker failures,
                                RoundState round) {
        DurableTask task = claim.task();
        ClaimedRun run = claim.run();
        RootTaskScope scope = run.scope();
        String taskId = task.id();
        Instant startedAt = Instant.now();
        String prompt = task.prompt();
        TaskStatus status;
        String result = "";
        String error = null;
        ExecutionOutcome.Reason reason;
        try {
            ExecutionOutcome outcome;
            try {
                // 只执行一次任务正文；业务异常与结果写库异常分阶段处理，绝不重跑 runner。
                outcome = scope.run(() -> java.util.Objects.requireNonNull(
                        runner.run(prompt), "task outcome"));
                status = TaskStatus.fromOutcome(outcome);
                result = outcome.content();
                error = outcome.completed() ? null : outcome.reason().name();
                reason = outcome.reason();
            } catch (InterruptedException interrupted) {
                Thread.interrupted();
                status = TaskStatus.CANCELED;
                result = "";
                error = "任务线程被中断";
                reason = ExecutionOutcome.Reason.CANCELLED;
            } catch (Exception businessFailure) {
                status = TaskStatus.FAILED;
                result = "";
                error = businessFailure.getMessage();
                reason = ExecutionOutcome.Reason.EXECUTION_ERROR;
            }

            boolean resultConfirmed = false;
            for (int attempt = 0; attempt < RESULT_PERSIST_MAX_ATTEMPTS && !resultConfirmed; attempt++) {
                try {
                    resultConfirmed = writeOutcomeOnce(taskId, run.execution(), startedAt,
                            status, result, error, reason);
                } catch (RuntimeException persistFailure) {
                    long streak = failures.record(FailureStage.RESULT_PERSISTENCE);
                    recordWorkerFailure(workerId, FailureStage.RESULT_PERSISTENCE, persistFailure,
                            streak, round);
                }
            }
            if (resultConfirmed) {
                failures.reset(FailureStage.RESULT_PERSISTENCE);
            }
            finalizeClaimedTask(claim, scope, resultConfirmed, workerId, failures, round);
        } finally {
            // 若出现 Error 等未预期路径，确保执行登记不会继续被续租线程当作活动任务。
            runningTasks.remove(taskId, run);
            Thread.interrupted();
        }
    }

    private boolean writeOutcomeOnce(String taskId, int execution, Instant startedAt,
                                     TaskStatus status, String result, String error,
                                     ExecutionOutcome.Reason reason) {
        synchronized (this) {
            DurableTask latest = find(taskId).orElse(null);
            if (latest == null) {
                throw new IllegalStateException("任务记录不存在，无法确认结果持久化");
            }
            if (!latest.terminal()) {
                int updated = markTerminalFromWorker(taskId, execution, status,
                        result, error, startedAt, reason);
                if (updated > 0) {
                    return true;
                }
                latest = find(taskId).orElse(null);
                if (latest == null) {
                    throw new IllegalStateException("任务记录不存在，无法确认结果持久化");
                }
                if (!latest.terminal()) {
                    throw new IllegalStateException("任务归属或执行代次已变化，结果未写回");
                }
            }
            if (latest.status() == TaskStatus.CANCELED && reason == ExecutionOutcome.Reason.CANCELLED) {
                try {
                    retainCancelledContent(taskId, result);
                } catch (SQLException retainFailure) {
                    throw new IllegalStateException("更新后台任务失败: " + retainFailure.getMessage(), retainFailure);
                }
            }
            return true;
        }
    }

    private void finalizeClaimedTask(Claim claim, RootTaskScope scope, boolean resultConfirmed,
                                     int workerId, WorkerFailureTracker failures, RoundState round) {
        DurableTask task = claim.task();
        ClaimedRun run = claim.run();
        String taskId = task.id();
        boolean cleanupConfirmed = false;
        try {
            try {
                int updated;
                synchronized (this) {
                    updated = updateCleanupState(taskId, run.execution(),
                            resultConfirmed ? TaskCleanupState.STOPPED : TaskCleanupState.INCOMPLETE);
                }
                if (updated <= 0) {
                    // 0 行只有在清理已明确持久化为 STOPPED 时才算确认；终态本身不代表执行线程已收尾。
                    DurableTask latest = find(taskId).orElse(null);
                    if (latest != null && latest.cleanupState() == TaskCleanupState.STOPPED) {
                        cleanupConfirmed = true;
                    } else {
                        throw new IllegalStateException("清理状态未写入：任务归属、执行代次已变化或记录不存在");
                    }
                }
                if (!cleanupConfirmed) {
                    cleanupConfirmed = true;
                }
                failures.reset(FailureStage.CLEANUP);
            } catch (RuntimeException cleanupFailure) {
                long streak = failures.record(FailureStage.CLEANUP);
                recordWorkerFailure(workerId, FailureStage.CLEANUP, cleanupFailure, streak, round);
            }
            // 只有结果与清理状态都确认提交后才发出成功停止信号。
            if (resultConfirmed && cleanupConfirmed) {
                scope.confirmStopped();
            }
        } finally {
            // 清理失败也要移除执行登记，避免续租线程继续为一个已不再执行的 Worker 续租。
            runningTasks.remove(taskId, run);
            Thread.interrupted(); // 任务级中断清理后再处理下一项独立任务
        }
    }

    /**
     * 领取时打上本实例归属（owner）和运行租约（lease_until），并把执行代次 +1。
     * 回写、取消、续租都校验这两个字段，避免迟到结果覆盖重领后的新执行。
     */
    private synchronized Claim claimNext(RootTaskScope scope) throws SQLException {
        if (!running) return null;
        claimAttempts.incrementAndGet();
        ClaimFailureInjector injector = testClaimFailureInjector;
        if (injector != null) {
            injector.beforeClaim();
        }
        connection.setAutoCommit(false);
        DurableTask task;
        int execution;
        try {
            task = null;
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT * FROM runtime_tasks
                    WHERE status = ?
                    ORDER BY created_at ASC
                    LIMIT 1
                    """)) {
                select.setString(1, TaskStatus.ENQUEUED.value());
                try (ResultSet rs = select.executeQuery()) {
                    if (rs.next()) {
                        task = fromRow(rs);
                    }
                }
            }
            if (task == null) {
                connection.commit();
                connection.setAutoCommit(true);
                emptyClaims.incrementAndGet();
                return null;
            }
            String now = Instant.now().toString();
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE runtime_tasks
                    SET status = ?, started_at = ?, updated_at = ?, cleanup_state = 'running',
                        owner = ?, lease_until = ?, execution = COALESCE(execution, 0) + 1
                    WHERE id = ? AND status = ?
                    """)) {
                update.setString(1, TaskStatus.RUNNING.value());
                update.setString(2, now);
                update.setString(3, now);
                update.setString(4, instanceId);
                update.setString(5, Instant.now().plus(LEASE_DURATION).toString());
                update.setString(6, task.id());
                update.setString(7, TaskStatus.ENQUEUED.value());
                //变化0行 回滚
                if (update.executeUpdate() == 0) {
                    connection.rollback();
                    connection.setAutoCommit(true);
                    emptyClaims.incrementAndGet();
                    return null;
                }
            }
            try (PreparedStatement read = connection.prepareStatement(
                    "SELECT COALESCE(execution, 0) FROM runtime_tasks WHERE id = ?")) {
                read.setString(1, task.id());
                try (ResultSet rs = read.executeQuery()) {
                    rs.next();
                    execution = rs.getInt(1);
                }
            }
            connection.commit();
        } catch (SQLException | RuntimeException claimFailure) {
            rollbackAndRestoreAfterClaimFailure(claimFailure);
            throw claimFailure;
        }
        // 提交成功后的连接恢复/测试注入失败不能登记活动运行项，也不能重新入队或重跑任务。
        RuntimeException commitHookFailure = null;
        Runnable afterCommitHook = testAfterClaimCommitHook;
        if (afterCommitHook != null) {
            try {
                afterCommitHook.run();
            } catch (RuntimeException hookFailure) {
                commitHookFailure = hookFailure;
            }
        }
        try {
            connection.setAutoCommit(true);
        } catch (SQLException restoreFailure) {
            if (commitHookFailure != null) {
                commitHookFailure.addSuppressed(restoreFailure);
                throw commitHookFailure;
            }
            throw restoreFailure;
        }
        if (commitHookFailure != null) {
            throw commitHookFailure;
        }
        // 构造运行对象和登记内存表只做本地内存操作，所有可能失败的读回/连接操作已在登记前完成。
        ClaimedRun run = new ClaimedRun(scope, execution);
        runningTasks.put(task.id(), run);
        return new Claim(task, run);
    }

    private void rollbackAndRestoreAfterClaimFailure(Throwable primaryFailure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            primaryFailure.addSuppressed(rollbackFailure);
        }
        try {
            connection.setAutoCommit(true);
        } catch (SQLException restoreFailure) {
            primaryFailure.addSuppressed(restoreFailure);
        }
    }

    /** 续租：执行中的任务把 lease_until 推远；行已不归本实例时停发新操作。 */
    private void renewLeases() {
        Instant expiry = Instant.now().plus(LEASE_DURATION);
        for (Map.Entry<String, ClaimedRun> entry : runningTasks.entrySet()) {
            String id = entry.getKey();
            ClaimedRun run = entry.getValue();
            try {
                int renewed;
                synchronized (this) {
                    try (PreparedStatement ps = connection.prepareStatement("""
                            UPDATE runtime_tasks SET lease_until = ?, updated_at = ?
                            WHERE id = ? AND status = 'running' AND owner = ? AND execution = ?
                            """)) {
                        ps.setString(1, expiry.toString());
                        ps.setString(2, Instant.now().toString());
                        ps.setString(3, id);
                        ps.setString(4, instanceId);
                        ps.setInt(5, run.execution());
                        renewed = ps.executeUpdate();
                    }
                }
                if (renewed == 0) {
                    // 租约丢失（行被恢复重领或已终态）：停止本执行的新操作，余下部分交给当前归属方
                    run.scope().requestCancel();
                }
            } catch (SQLException ignored) {
                // 数据库暂时不可用时跳过本轮续租，下一轮再试
            }
        }
    }

    /**
     * 执行线程回写终态：行必须仍归属本实例且代次一致。
     * 行被恢复重领（归属或代次变了）时回写 0 行，迟到结果不得覆盖新执行。
     */
    private synchronized int markTerminalFromWorker(String id, int execution, TaskStatus status, String result,
                                                    String error, Instant startedAt, ExecutionOutcome.Reason reason) {
        String now = Instant.now().toString();
        long durationMs = startedAt == null ? 0 : Math.max(0, Instant.now().toEpochMilli() - startedAt.toEpochMilli());
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE runtime_tasks
                SET status = ?, result = ?, error = ?, finished_at = ?, duration_ms = ?, updated_at = ?, reason = ?
                WHERE id = ? AND status IN ('enqueued', 'running') AND owner = ? AND execution = ?
                """)) {
            ps.setString(1, status.value());
            ps.setString(2, result == null ? "" : result);
            ps.setString(3, error);
            ps.setString(4, now);
            ps.setLong(5, durationMs);
            ps.setString(6, now);
            ps.setString(7, reason.name());
            ps.setString(8, id);
            ps.setString(9, instanceId);
            ps.setInt(10, execution);
            Runnable beforeWrite = testBeforeTerminalWriteHook;
            if (beforeWrite != null) {
                beforeWrite.run();
            }
            int updated = ps.executeUpdate();
            Runnable afterWrite = testAfterTerminalWriteHook;
            if (afterWrite != null) {
                afterWrite.run();
            }
            return updated;
        } catch (SQLException e) {
            throw new IllegalStateException("更新后台任务失败: " + e.getMessage(), e);
        }
    }

    /**
     * 用户取消：未领取的行（owner/execution 为空）可直接取消；本实例领取的按当前代次取消。
     * 代次不一致说明行刚被恢复重领，取消不生效。
     */
    private synchronized void markTerminalFromCancel(String id, Integer execution, TaskStatus status, String result,
                                                     String error, Instant startedAt, ExecutionOutcome.Reason reason) {
        String now = Instant.now().toString();
        long durationMs = startedAt == null ? 0 : Math.max(0, Instant.now().toEpochMilli() - startedAt.toEpochMilli());
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE runtime_tasks
                SET status = ?, result = ?, error = ?, finished_at = ?, duration_ms = ?, updated_at = ?, reason = ?
                WHERE id = ? AND status IN ('enqueued', 'running')
                  AND (owner IS NULL OR owner = ?) AND (execution IS NULL OR execution = ?)
                """)) {
            ps.setString(1, status.value());
            ps.setString(2, result == null ? "" : result);
            ps.setString(3, error);
            ps.setString(4, now);
            ps.setLong(5, durationMs);
            ps.setString(6, now);
            ps.setString(7, reason.name());
            ps.setString(8, id);
            ps.setString(9, instanceId);
            if (execution == null) {
                ps.setNull(10, Types.INTEGER);
            } else {
                ps.setInt(10, execution);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新后台任务失败: " + e.getMessage(), e);
        }
    }

    /** 清理状态同样按归属与代次写：迟到的旧执行不得把重领后的行标成 stopped。 */
    private synchronized int updateCleanupState(String id, Integer execution, TaskCleanupState state) {
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE runtime_tasks SET cleanup_state = ?
                WHERE id = ? AND (cleanup_state IS NULL OR cleanup_state <> 'stopped')
                  AND (owner IS NULL OR owner = ?) AND (execution IS NULL OR execution = ?)
                """)) {
            ps.setString(1, state.name().toLowerCase(java.util.Locale.ROOT));
            ps.setString(2, id);
            ps.setString(3, instanceId);
            if (execution == null) {
                ps.setNull(4, Types.INTEGER);
            } else {
                ps.setInt(4, execution);
            }
            Consumer<TaskCleanupState> hook = testBeforeCleanupUpdateHook;
            if (hook != null) {
                hook.accept(state);
            }
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("更新任务清理状态失败: " + e.getMessage(), e);
        }
    }

    /** Attach actual cancellation output without changing an already committed terminal state. */
    private void retainCancelledContent(String id, String content) throws SQLException {
        if (content == null || content.isBlank()) return;
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE runtime_tasks SET result = ?
                WHERE id = ? AND status = 'canceled' AND reason = 'CANCELLED'
                  AND (result IS NULL OR result = '')
                """)) {
            ps.setString(1, content);
            ps.setString(2, id);
            ps.executeUpdate();
        }
    }

    private void initTables() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS runtime_tasks (
                        id TEXT PRIMARY KEY,
                        status TEXT NOT NULL,
                        prompt TEXT NOT NULL,
                        result TEXT,
                        error TEXT,
                        created_at TEXT NOT NULL,
                        started_at TEXT,
                        finished_at TEXT,
                        updated_at TEXT,
                        duration_ms INTEGER DEFAULT 0
                    )
                    """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_runtime_tasks_status ON runtime_tasks(status)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_runtime_tasks_created ON runtime_tasks(created_at)");
            boolean hasReason = false;
            boolean hasCleanupState = false;
            boolean hasOwner = false;
            try (ResultSet columns = stmt.executeQuery("PRAGMA table_info(runtime_tasks)")) {
                while (columns.next()) {
                    if ("reason".equals(columns.getString("name"))) hasReason = true;
                    if ("cleanup_state".equals(columns.getString("name"))) hasCleanupState = true;
                    if ("owner".equals(columns.getString("name"))) hasOwner = true;
                }
            }
            if (!hasReason) stmt.execute("ALTER TABLE runtime_tasks ADD COLUMN reason TEXT");
            if (!hasCleanupState) stmt.execute("ALTER TABLE runtime_tasks ADD COLUMN cleanup_state TEXT");
            if (!hasOwner) {
                // 归属与租约：旧库没有这些列时按可空新增，旧行的 NULL 表示归属未知
                stmt.execute("ALTER TABLE runtime_tasks ADD COLUMN owner TEXT");
                stmt.execute("ALTER TABLE runtime_tasks ADD COLUMN lease_until TEXT");
                stmt.execute("ALTER TABLE runtime_tasks ADD COLUMN execution INTEGER");
            }
        }
    }

    /**
     * 启动恢复：只把租约已过期的运行行放回队列（原执行者已崩溃或长时间无续租）。
     * 租约仍有效的行说明别的管理器还在执行，绝不能重置重领；
     * 旧版本遗留的 RUNNING 行没有租约信息，无法确认是否仍在别处执行，保持原状等人工确认。
     */
    private synchronized void recoverRunningTasks() throws SQLException {
        String now = Instant.now().toString();
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE runtime_tasks
                SET status = ?, updated_at = ?, cleanup_state = 'incomplete', owner = NULL, lease_until = NULL
                WHERE status = ? AND lease_until IS NOT NULL AND lease_until < ?
                """)) {
            ps.setString(1, TaskStatus.ENQUEUED.value());
            ps.setString(2, now);
            ps.setString(3, TaskStatus.RUNNING.value());
            ps.setString(4, now);
            ps.executeUpdate();
        }
    }

    /** 行的归属快照：owner 为空表示从未被领取（旧库或未启动）。 */
    private synchronized RowClaim rowClaim(String id) {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT owner, execution FROM runtime_tasks WHERE id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new RowClaim(null, null);
                }
                int execution = rs.getInt("execution");
                return new RowClaim(rs.getString("owner"), rs.wasNull() ? null : execution);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取后台任务归属失败: " + e.getMessage(), e);
        }
    }

    /** 领取结果：任务行加上本次执行的信息。 */
    private record Claim(DurableTask task, ClaimedRun run) {
    }

    /** 一个执行中的领取：scope 用于取消，execution 是回写校验的执行代次。 */
    private record ClaimedRun(RootTaskScope scope, int execution) {
    }

    /** 行归属快照，取消时校验用。 */
    private record RowClaim(String owner, Integer execution) {
    }

    private DurableTask fromRow(ResultSet rs) throws SQLException {
        return new DurableTask(
                rs.getString("id"),
                TaskStatus.from(rs.getString("status")),
                rs.getString("prompt"),
                rs.getString("result"),
                rs.getString("error"),
                parseInstant(rs.getString("created_at")),
                parseInstant(rs.getString("started_at")),
                parseInstant(rs.getString("finished_at")),
                rs.getLong("duration_ms"),
                parseReason(rs.getString("reason")),
                parseCleanupState(rs.getString("cleanup_state"))
        );
    }

    private static ExecutionOutcome.Reason parseReason(String value) {
        if (value == null) return null; // Historical rows remain unknown, never inferred from prose.
        try { return ExecutionOutcome.Reason.valueOf(value); }
        catch (IllegalArgumentException unknownFutureReason) { return null; }
    }

    private static TaskCleanupState parseCleanupState(String value) {
        if (value == null) return null; // Old rows have no observed cleanup state.
        try { return TaskCleanupState.valueOf(value.toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException unknownFutureState) { return null; }
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return Instant.parse(value);
    }

    @Override
    public void close() {
        ExecutorService pool;
        ScheduledExecutorService keeper;
        Map<String, ClaimedRun> active;
        synchronized (this) {
            running = false;
            notifyAll();
            pool = workers;
            keeper = leaseKeeper;
            leaseKeeper = null;
            active = Map.copyOf(runningTasks);
        }
        signalTaskNotification(); // 唤醒空闲等待，关闭不被 300 ms 等待拖住
        synchronized (admissionGate) {
            admissionGate.notifyAll(); // 唤醒等待准入门的 worker，让 close 不被阻塞
        }
        if (keeper != null) {
            keeper.shutdownNow();
        }
        active.values().forEach(run -> run.scope().requestCancel());
        if (pool != null) {
            pool.shutdownNow();
            try {
                pool.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (this) {
            for (Map.Entry<String, ClaimedRun> entry : active.entrySet()) {
                if (!entry.getValue().scope().isStopped()) {
                    try {
                        updateCleanupState(entry.getKey(), entry.getValue().execution(), TaskCleanupState.INCOMPLETE);
                    } catch (RuntimeException cleanupFailure) {
                        recordFailure(0, FailureStage.CLEANUP, cleanupFailure, 1L, 0L);
                    }
                }
            }
            try { connection.close(); }
            catch (SQLException ignored) { }
        }
    }
}
