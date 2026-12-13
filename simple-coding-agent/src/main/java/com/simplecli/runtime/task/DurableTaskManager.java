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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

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
    private ExecutorService workers;
    private ScheduledExecutorService leaseKeeper;
    private volatile boolean running;

    public DurableTaskManager(Path dbPath, TaskRunner runner, int workerCount) throws SQLException {
        this.dbPath = dbPath;
        this.runner = runner;
        this.workerCount = Math.max(1, workerCount);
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
            workers.submit(this::workerLoop);
        }
        leaseKeeper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "simplecli-task-lease-keeper");
            thread.setDaemon(true);
            return thread;
        });
        leaseKeeper.scheduleWithFixedDelay(this::renewLeases, LEASE_RENEW_INTERVAL.toMillis(),
                LEASE_RENEW_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
    }
    //把任务存入数据库
    public synchronized DurableTask enqueue(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("任务内容不能为空");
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
            updateCleanupState(id, claim.execution(),
                    scope == null ? TaskCleanupState.NOT_STARTED : TaskCleanupState.CANCEL_REQUESTED);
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
                    updateCleanupState(id, claim.execution(), TaskCleanupState.INCOMPLETE);
                }
            }
        }
        return true;
    }

    public Path dbPath() {
        return dbPath;
    }

    private void workerLoop() {
        while (running) {
            try {
                RootTaskScope scope = new RootTaskScope();//任务运行的控制对象
                Claim claim = claimNext(scope);
                if (claim == null) {
                    synchronized (this) {
                        wait(300);
                    }
                    continue;
                }
                DurableTask task = claim.task();
                ClaimedRun run = claim.run();
                String taskId = task.id();
                Instant startedAt = Instant.now();
                String prompt = task.prompt();
                try {
                    //执行任务
                    ExecutionOutcome outcome = scope.run(() -> java.util.Objects.requireNonNull(
                            runner.run(prompt), "task outcome"));
                    //保存结果 查询一遍
                    synchronized (this) {
                        DurableTask latest = find(taskId).orElse(null);
                        if (latest != null && !latest.terminal()) {
                            markTerminalFromWorker(taskId, run.execution(), TaskStatus.fromOutcome(outcome),
                                    outcome.content(), outcome.completed() ? null : outcome.reason().name(),
                                    startedAt, outcome.reason());
                        } else if (latest != null && latest.status() == TaskStatus.CANCELED
                                && outcome.reason() == ExecutionOutcome.Reason.CANCELLED) {
                            retainCancelledContent(taskId, outcome.content());
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.interrupted();
                    synchronized (this) {
                        markTerminalFromWorker(taskId, run.execution(), TaskStatus.CANCELED, "", "任务线程被中断",
                                startedAt, ExecutionOutcome.Reason.CANCELLED);
                    }
                } catch (Exception e) {
                    synchronized (this) {
                        DurableTask latest = find(taskId).orElse(null);
                        if (latest != null && !latest.terminal()) {
                            markTerminalFromWorker(taskId, run.execution(), TaskStatus.FAILED, "", e.getMessage(),
                                    startedAt, ExecutionOutcome.Reason.EXECUTION_ERROR);
                        }
                    }
                } finally {
                    runningTasks.remove(taskId, run);
                    synchronized (this) { updateCleanupState(taskId, run.execution(), TaskCleanupState.STOPPED); }
                    // 结果与清理状态提交完成后才发出停止信号：等待方（cancel/close）据此确认正文已落库
                    scope.confirmStopped();
                    Thread.interrupted(); // This worker may now process an independent queued task.
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception ignored) {
                // Worker loop must stay alive; individual failures are recorded on the task row when possible.
            }
        }
    }

    /**
     * 领取时打上本实例归属（owner）和运行租约（lease_until），并把执行代次 +1。
     * 回写、取消、续租都校验这两个字段，避免迟到结果覆盖重领后的新执行。
     */
    private synchronized Claim claimNext(RootTaskScope scope) throws SQLException {
        if (!running) return null;
        connection.setAutoCommit(false);
        try {
            DurableTask task = null;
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
                    return null;
                }
            }
            int execution;
            try (PreparedStatement read = connection.prepareStatement(
                    "SELECT COALESCE(execution, 0) FROM runtime_tasks WHERE id = ?")) {
                read.setString(1, task.id());
                try (ResultSet rs = read.executeQuery()) {
                    rs.next();
                    execution = rs.getInt(1);
                }
            }
            connection.commit();
            ClaimedRun run = new ClaimedRun(scope, execution);
            runningTasks.put(task.id(), run);
            return new Claim(find(task.id()).orElse(task), run);
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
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
    private synchronized void markTerminalFromWorker(String id, int execution, TaskStatus status, String result,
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
            ps.executeUpdate();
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
    private synchronized void updateCleanupState(String id, Integer execution, TaskCleanupState state) {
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
            ps.executeUpdate();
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
                    updateCleanupState(entry.getKey(), entry.getValue().execution(), TaskCleanupState.INCOMPLETE);
                }
            }
            try { connection.close(); }
            catch (SQLException ignored) { }
        }
    }
}
