package com.simplecli.tui.lanterna;

import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.agent.TaskContract;
import com.simplecli.agent.AgentOrchestrator;
import com.simplecli.agent.PlanExecuteAgent;
import com.simplecli.config.SimpleCliConfig;
import com.simplecli.hitl.HitlHandler;
import com.simplecli.llm.LlmClient;
import com.simplecli.memory.LongTermMemory;
import com.simplecli.memory.MemoryCommandArgs;
import com.simplecli.memory.MemoryEntry;
import com.simplecli.memory.MemoryManager;
import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.snapshot.RestoreResult;
import com.simplecli.snapshot.SnapshotService;
import com.simplecli.snapshot.TurnSnapshot;
import com.simplecli.tui.history.ConversationSnapshot;
import com.simplecli.tui.pane.CenterPane;
import com.simplecli.tui.pane.StatusPane;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/**
 * Bridges TUI input to the existing Agent runtime.
 */
public final class TuiSessionController implements AutoCloseable {

    private static final Object STDOUT_CAPTURE_LOCK = new Object();

    private final SimpleCliConfig config;
    private final LlmClient llmClient;
    private final Agent reactAgent;
    private final HitlHandler hitlHandler;
    private final CenterPane centerPane;
    private final StatusPane statusPane;
    private final Runnable closeWindow;
    private final Runnable showConfigPanel;
    private final Consumer<Runnable> uiExecutor;
    private final ExecutorService executor;
    private final ConversationSnapshot history;

    private volatile Future<?> currentTask;
    private volatile CancellationToken currentToken;

    public TuiSessionController(SimpleCliConfig config,
                                LlmClient llmClient,
                                Agent reactAgent,
                                HitlHandler hitlHandler,
                                CenterPane centerPane,
                                StatusPane statusPane,
                                Runnable closeWindow,
                                Runnable showConfigPanel,
                                Consumer<Runnable> uiExecutor) {
        this.config = Objects.requireNonNull(config);
        this.llmClient = Objects.requireNonNull(llmClient);
        this.reactAgent = Objects.requireNonNull(reactAgent);
        this.hitlHandler = Objects.requireNonNull(hitlHandler);
        this.centerPane = Objects.requireNonNull(centerPane);
        this.statusPane = Objects.requireNonNull(statusPane);
        this.closeWindow = Objects.requireNonNull(closeWindow);
        this.showConfigPanel = Objects.requireNonNull(showConfigPanel);
        this.uiExecutor = Objects.requireNonNull(uiExecutor);
        this.history = new ConversationSnapshot(ConversationSnapshot.generateSessionId());
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "simplecli-tui-agent-runner");
            thread.setDaemon(true);
            return thread;
        });
    }

    public void submit(String rawInput) {
        String input = rawInput == null ? "" : rawInput.trim();
        if (input.isEmpty()) {
            return;
        }

        if (handleCommand(input)) {
            return;
        }

        if (isTaskRunning()) {
            appendSystem("当前任务仍在运行，请等待完成或输入 /cancel。");
            return;
        }

        appendUser(input);
        currentTask = executor.submit(() -> runAgentTask(input, RunMode.REACT));
    }

    private boolean handleCommand(String input) {
        String lower = input.toLowerCase();
        if ("/exit".equals(lower) || "/quit".equals(lower) || "exit".equals(lower) || "quit".equals(lower)) {
            closeWindow.run();
            return true;
        }
        if ("/cancel".equals(lower) || "cancel".equals(lower)) {
            CancellationToken token = currentToken;
            Future<?> task = currentTask;
            if (token != null && task != null && !task.isDone()) {
                token.cancel();
                task.cancel(true);
                appendSystem("已请求取消当前任务。");
            } else {
                appendSystem("当前没有正在运行的任务。");
            }
            return true;
        }
        if ("/clear".equals(lower) || "clear".equals(lower)) {
            reactAgent.clearHistory();
            hitlHandler.clearApprovedAll();
            ui(() -> centerPane.clear());
            appendSystem("当前对话历史已清空，长期记忆保持不变。");
            return true;
        }
        if ("/context".equals(lower) || "/ctx".equals(lower)) {
            appendSystem(reactAgent.getContextStatus());
            return true;
        }
        if ("/memory".equals(lower) || "/mem".equals(lower)) {
            appendSystem(reactAgent.getMemoryManager().getSystemStatus()
                    + "\n/memory list - 查看长期记忆"
                    + "\n/memory search <关键词> - 搜索当前项目可见长期记忆"
                    + "\n/memory delete <id> - 删除单条长期记忆"
                    + "\n/memory verify <id> - 确认记忆仍然成立，刷新核实时间"
                    + "\n/memory replace <id> <新事实> - 用新内容替换冲突/过时的记忆"
                    + "\n/memory clear - 清空长期记忆"
                    + "\n/save <事实> - 保存项目级长期记忆"
                    + "\n/save --global <事实> - 保存全局长期记忆"
                    + "\n/save --force <事实> - 与已有记忆冲突时仍保留两条");
            return true;
        }
        if ("/memory list".equals(lower) || "/mem list".equals(lower)) {
            appendSystem(formatMemoryEntries(reactAgent.getMemoryManager().listLongTerm(),
                    reactAgent.getMemoryManager()));
            return true;
        }
        if (lower.startsWith("/memory search ") || lower.startsWith("/mem search ")) {
            int prefixLength = lower.startsWith("/mem search ") ? 12 : 15;
            String query = input.substring(prefixLength).trim();
            appendSystem(formatMemoryEntries(reactAgent.getMemoryManager().searchLongTerm(query, 20),
                    reactAgent.getMemoryManager()));
            return true;
        }
        if (lower.startsWith("/memory delete ") || lower.startsWith("/mem delete ")) {
            int prefixLength = lower.startsWith("/mem delete ") ? 12 : 15;
            String id = input.substring(prefixLength).trim();
            appendSystem(reactAgent.getMemoryManager().deleteLongTerm(id)
                    ? "已删除长期记忆: " + id
                    : "未找到长期记忆: " + id);
            return true;
        }
        if ("/memory clear".equals(lower) || "/mem clear".equals(lower)) {
            reactAgent.getMemoryManager().clearLongTerm();
            appendSystem("长期记忆已清空。");
            return true;
        }
        if (lower.startsWith("/memory verify ")) {
            String id = input.substring(15).trim();
            appendSystem(reactAgent.getMemoryManager().verifyLongTerm(id)
                    .map(entry -> "已刷新核实时间: " + entry.getId() + " " + entry.getContent())
                    .orElse("未找到长期记忆: " + id));
            return true;
        }
        if (lower.startsWith("/memory replace ")) {
            MemoryCommandArgs.ReplaceRequest request = MemoryCommandArgs.parseReplace(input.substring(16));
            appendSystem(request.valid()
                    ? reactAgent.getMemoryManager().replaceFact(request.id(), request.fact()).describe()
                    : "用法: /memory replace <旧记忆 id> <新事实>");
            return true;
        }
        if (lower.startsWith("/save ")) {
            MemoryCommandArgs.SaveRequest request = MemoryCommandArgs.parseSave(input.substring(6));
            if (request.fact().isEmpty()) {
                appendSystem("请提供要保存的内容，例如 /save 这个项目使用 Java 17");
            } else {
                appendSystem(reactAgent.getMemoryManager()
                        .storeFact(request.fact(), request.scope(), null, request.force())
                        .describe());
            }
            return true;
        }
        if (lower.equals("/hitl") || lower.startsWith("/hitl ")) {
            appendSystem(hitlHandler.switchConfirmationMode(lower.substring("/hitl".length()).trim()));
            return true;
        }
        if ("/snapshot".equals(lower)) {
            appendSystem(formatSnapshots());
            return true;
        }
        if ("/snapshot status".equals(lower)) {
            appendSystem(reactAgent.getToolRegistry().getSnapshotService().status());
            return true;
        }
        if ("/snapshot clean".equals(lower)) {
            appendSystem(reactAgent.getToolRegistry().getSnapshotService().clean());
            return true;
        }
        if (lower.startsWith("/restore ")) {
            appendSystem(restoreSnapshot(input.substring(9).trim()));
            return true;
        }
        if ("/config".equals(lower)) {
            ui(showConfigPanel);
            return true;
        }
        if (lower.startsWith("/plan ")) {
            String task = input.substring(6).trim();
            if (task.isEmpty()) {
                appendSystem("请提供计划任务，例如 /plan 重构这个类。");
                return true;
            }
            if (isTaskRunning()) {
                appendSystem("当前任务仍在运行，请等待完成或输入 /cancel。");
                return true;
            }
            appendUser(input);
            currentTask = executor.submit(() -> runAgentTask(task, RunMode.PLAN));
            return true;
        }
        if (lower.startsWith("/team ")) {
            String task = input.substring(6).trim();
            if (task.isEmpty()) {
                appendSystem("请提供协作任务，例如 /team 检查并修复测试。");
                return true;
            }
            if (isTaskRunning()) {
                appendSystem("当前任务仍在运行，请等待完成或输入 /cancel。");
                return true;
            }
            appendUser(input);
            currentTask = executor.submit(() -> runAgentTask(task, RunMode.TEAM));
            return true;
        }
        if (input.startsWith("/")) {
            appendSystem("""
                    TUI 当前支持命令：
                    /clear, /context, /memory, /memory clear, /save <事实>
                    /hitl, /hitl on, /hitl off
                    /snapshot, /snapshot status, /snapshot clean, /restore <N>
                    /config, /plan <任务>, /team <任务>, /cancel, /exit
                    其余管理命令请暂时在默认 CLI 模式执行。
                    """);
            return true;
        }
        return false;
    }

    private void runAgentTask(String input, RunMode mode) {
        lastOutcome = null;
        TaskContract contract = TaskContract.understand(input);
        if (contract.needsConfirmation()) {
            appendSystem(contract.confirmationSummary() + "\n请修改后重新提交完整任务。");
            return;
        }
        CancellationToken token = CancellationContext.startRun();
        currentToken = token;
        statusPane.startTimer();
        statusPane.updateMode(mode.label);
        appendSystem(mode.label + " 运行中...");
        String output;
        try {
            SnapshotService snapshots = reactAgent.getToolRegistry().getSnapshotService();
            output = captureStdout(() -> snapshots.runTurn(mode.name().toLowerCase(), input, () -> switch (mode) {
                    case REACT -> recordOutcome(reactAgent.runWithOutcome(input, contract));
                    case PLAN -> {
                        PlanExecuteAgent planAgent = new PlanExecuteAgent(
                                llmClient,
                                reactAgent.getToolRegistry(),
                                reactAgent.getMemoryManager(),
                                (goal, plan) -> PlanExecuteAgent.PlanReviewDecision.execute()
                        );
                        planAgent.setConversationLedger(reactAgent.getConversationLedger());
                        yield recordOutcome(planAgent.runWithOutcome(input, contract));
                    }
                    case TEAM -> {
                        AgentOrchestrator orchestrator = new AgentOrchestrator(
                                llmClient,
                                reactAgent.getToolRegistry(),
                                reactAgent.getMemoryManager()
                        );
                        orchestrator.setConversationLedger(reactAgent.getConversationLedger());
                        yield recordOutcome(orchestrator.runWithOutcome(input, contract));
                    }
                }));
        } catch (Exception e) {
            output = "执行失败: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            lastOutcome = new ExecutionOutcome(token.isCancelled() ? ExecutionOutcome.Reason.CANCELLED
                    : ExecutionOutcome.Reason.EXECUTION_ERROR, output);
        } finally {
            CancellationContext.clear(token);
            currentToken = null;
            ui(() -> {
                statusPane.stopTimer();
                statusPane.updateMode("ReAct");
            });
        }
        appendAssistant(cleanOutput(output));
        if (lastOutcome != null && lastOutcome.acceptance() != null)
            appendSystem(lastOutcome.acceptance().terminalSummary());
    }

    private volatile ExecutionOutcome lastOutcome;

    /** Machine state remains available after stdout/display formatting. */
    public ExecutionOutcome getLastOutcome() { return lastOutcome; }

    private String recordOutcome(ExecutionOutcome outcome) {
        lastOutcome = outcome;
        return outcome.displayContent();
    }

    private String formatSnapshots() {
        try {
            List<TurnSnapshot> snapshots = reactAgent.getToolRegistry().getSnapshotService().listSnapshots(20);
            if (snapshots.isEmpty()) {
                return "暂无 Side-Git 快照。";
            }
            StringBuilder sb = new StringBuilder("最近 Side-Git 快照：\n");
            int preTurnIndex = 0;
            for (TurnSnapshot snapshot : snapshots) {
                String restoreHint = "";
                if ("pre-turn".equals(snapshot.phase().label())) {
                    preTurnIndex++;
                    restoreHint = " /restore " + preTurnIndex;
                }
                sb.append(snapshot.shortCommitId())
                        .append(' ')
                        .append(snapshot.phase().label())
                        .append(' ')
                        .append(snapshot.turnId())
                        .append(' ')
                        .append(snapshot.createdAt())
                        .append(restoreHint)
                        .append('\n');
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "读取快照失败: " + e.getMessage();
        }
    }

    private String restoreSnapshot(String payload) {
        int offset = 1;
        if (payload != null && !payload.isBlank()) {
            try {
                offset = Integer.parseInt(payload.trim());
            } catch (NumberFormatException ignored) {
                offset = 1;
            }
        }
        try {
            RestoreResult result = reactAgent.getToolRegistry().getSnapshotService().restorePreTurn(offset);
            return result.formatForCli();
        } catch (Exception e) {
            return "恢复快照失败: " + e.getMessage();
        }
    }

    private static String captureStdout(ThrowingSupplier<String> supplier) throws Exception {
        synchronized (STDOUT_CAPTURE_LOCK) {
            PrintStream originalOut = System.out;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            try (PrintStream capture = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
                System.setOut(capture);
                String response = supplier.get();
                capture.flush();
                String streamed = buffer.toString(StandardCharsets.UTF_8);
                if (response != null && !response.isBlank()) {
                    return streamed + (streamed.endsWith("\n") || streamed.isBlank() ? "" : "\n") + response;
                }
                return streamed;
            } finally {
                System.setOut(originalOut);
            }
        }
    }

    private boolean isTaskRunning() {
        Future<?> task = currentTask;
        return task != null && !task.isDone();
    }

    private void appendUser(String message) {
        saveHistory("user", message);
        ui(() -> centerPane.onUserMessage(message));
    }

    private void appendSystem(String message) {
        saveHistory("system", message);
        ui(() -> centerPane.appendSystemMessage(cleanOutput(message)));
    }

    private void appendAssistant(String message) {
        saveHistory("assistant", message);
        ui(() -> centerPane.appendAssistantOutput(message == null || message.isBlank()
                ? "任务已完成，无额外输出。"
                : message));
    }

    private void saveHistory(String role, String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        try {
            history.append(ConversationSnapshot.MessageRecord.of(role, cleanOutput(message)));
            history.save();
        } catch (Exception e) {
            ui(() -> centerPane.appendSystemMessage("对话历史保存失败: " + e.getMessage()));
        }
    }

    private void ui(Runnable task) {
        uiExecutor.accept(task);
    }

    private static String cleanOutput(String output) {
        if (output == null) {
            return "";
        }
        return output.replaceAll("\\u001B\\[[;\\d]*m", "").trim();
    }

    private static String formatMemoryEntries(List<MemoryEntry> entries, MemoryManager memoryManager) {
        if (entries == null || entries.isEmpty()) {
            return "没有匹配的长期记忆。";
        }
        StringBuilder sb = new StringBuilder("长期记忆：\n");
        for (MemoryEntry entry : entries) {
            sb.append("- ")
                    .append(entry.getId())
                    .append(" [").append(LongTermMemory.scopeOf(entry)).append("] ")
                    .append(memoryManager.isStale(entry) ? "[可能已过时] " : "")
                    .append("true".equals(entry.getMetadata().get("verification_pending"))
                            ? "[自动提取，待核实] " : "")
                    .append(entry.getContent())
                    .append(" (")
                    .append("true".equals(entry.getMetadata().get("verification_pending"))
                            ? "尚未经用户核实" : "最后核实 " + entry.getLastVerifiedAt())
                    .append(")")
                    .append("\n");
        }
        return sb.toString().trim();
    }

    @Override
    public void close() {
        Future<?> task = currentTask;
        if (task != null && !task.isDone()) {
            CancellationToken token = currentToken;
            if (token != null) {
                token.cancel();
            }
            task.cancel(true);
        }
        executor.shutdownNow();
    }

    private enum RunMode {
        REACT("ReAct"),
        PLAN("Plan"),
        TEAM("Team");

        private final String label;

        RunMode(String label) {
            this.label = label;
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}
