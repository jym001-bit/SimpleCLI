package com.simplecli.wechat;

import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.config.LlmClientFactory;
import com.simplecli.config.SimpleCliConfig;
import com.simplecli.history.ConversationLedger;
import com.simplecli.llm.LlmClient;
import com.simplecli.render.Renderer;
import com.simplecli.runtime.ExecutionService;
import com.simplecli.runtime.RootTaskLlmClient;
import com.simplecli.runtime.RootTaskScope;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public class WechatAgentSession implements AutoCloseable {
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(null, r, "simplecli-wechat-agent", 0, false);
        thread.setDaemon(true);
        return thread;
    });
    private final WechatTerminalRenderer renderer;
    private final Agent agent;
    private Future<ExecutionOutcome> running;
    private RootTaskScope runningRoot;

    public WechatAgentSession(WechatAccount account, WechatMessageSender sender) {
        this(account, sender, null);
    }

    public WechatAgentSession(WechatAccount account, WechatMessageSender sender, Renderer localRenderer) {
        this(account, sender, localRenderer, LlmClientFactory.createFromConfig(SimpleCliConfig.load()));
    }

    WechatAgentSession(WechatAccount account, WechatMessageSender sender, Renderer localRenderer, LlmClient client) {
        Objects.requireNonNull(account, "account");
        if (client == null) {
            throw new IllegalStateException("未找到可用的 API Key，无法启动微信 Agent 会话");
        }
        Path workspace = Path.of(account.workspace() == null || account.workspace().isBlank() ? "." : account.workspace())
                .toAbsolutePath().normalize();
        WechatPolicyConfig policyConfig = WechatPolicyConfig.forWorkspace(workspace);
        WechatToolRegistry registry = new WechatToolRegistry(new WechatPolicyDecider(policyConfig));
        registry.setProjectPath(workspace.toString());
        // 与 CLI 共用 SIMPLECLI_COMMAND_SANDBOX；默认 OFF 时行为不变。
        registry.configureCommandSandbox(com.simplecli.tool.CommandSandboxMode.fromConfiguration(), workspace);
        this.renderer = new WechatTerminalRenderer(localRenderer, sender);
        this.agent = new Agent(RootTaskLlmClient.wrap(client), registry);
        try {
            this.agent.setConversationLedger(ConversationLedger.openDefault(
                    Path.of(System.getProperty("user.home"))));
        } catch (IOException ignored) {
            // Keep the remote channel available if local audit storage is temporarily unavailable.
        }
        this.agent.setRenderer(renderer);
        this.agent.setReturnFinalResponseWhenStreamed(true);
    }

    public synchronized boolean isRunning() {
        return running != null && !running.isDone();
    }

    public synchronized boolean hasCompletedRun() {
        return running != null && running.isDone();
    }

    synchronized boolean hasPendingRun() {
        return running != null;
    }

    public synchronized Future<ExecutionOutcome> submit(String prompt) {
        if (running != null) {
            throw new IllegalStateException("上一轮微信任务尚未收尾");
        }
        if (executor.isShutdown()) {
            throw new IllegalStateException("微信会话已关闭");
        }
        renderer.resetWechatStream();
        RootTaskScope root = new RootTaskScope();
        runningRoot = root;
        running = executor.submit(() -> {
            try {
                return ExecutionService.runScoped(root, () -> agent.runWithOutcome(prompt));
            } finally {
                try {
                    // 本轮收尾时发完剩余分段，避免它们串进下一条消息的回复。
                    renderer.finishAssistantContent();
                } finally {
                    root.confirmStopped();
                }
            }
        });
        return running;
    }

    public String awaitCurrent() {
        Future<ExecutionOutcome> task;
        synchronized (this) {
            task = running;
        }
        if (task == null) {
            return "";
        }
        ExecutionOutcome outcome;
        try {
            outcome = task.get();
        } catch (CancellationException e) {
            outcome = new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED, "已取消当前任务。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "当前任务被中断。"; // 等待方被中断，尚未取走任务结果。
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            outcome = new ExecutionOutcome(ExecutionOutcome.Reason.EXECUTION_ERROR,
                    "执行失败: " + (cause == null || cause.getMessage() == null ? "未知错误" : cause.getMessage()));
        }
        synchronized (this) {
            if (running != task) {
                return "";
            }
            boolean streamed = renderer.consumeSentContentFlag();
            running = null;
            runningRoot = null;
            return switch (outcome.reason()) {
                case CANCELLED -> "已取消当前任务。";
                case MODEL_REQUEST_BUDGET_EXCEEDED -> "⚠️ 根任务模型请求预算已耗尽。";
                case TOKEN_BUDGET_EXCEEDED -> streamed ? "" : outcome.displayContent();
                default -> streamed || outcome.displayContent() == null ? "" : outcome.displayContent();
            };
        }
    }

    public synchronized void cancel() {
        if (runningRoot != null && !runningRoot.isStopped()) {
            runningRoot.requestCancel();
        }
    }

    public void clear() {
        agent.clearHistory();
    }

    public String compact() {
        Agent.CompactionResult result = agent.compactHistoryNow();
        if (result.error() != null && !result.error().isBlank()) {
            return "手动压缩失败: " + result.error();
        }
        if (result.compacted()) {
            return "已手动压缩历史上下文: " + result.beforeTokens() + " -> " + result.afterTokens() + " tokens";
        }
        return "当前没有需要压缩的历史上下文";
    }

    public String status() {
        return agent.currentStatus(isRunning() ? "running" : "idle").toString();
    }

    @Override
    public synchronized void close() {
        cancel();
        executor.shutdown();
    }
}
