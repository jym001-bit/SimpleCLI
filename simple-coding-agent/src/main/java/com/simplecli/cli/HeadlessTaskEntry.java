package com.simplecli.cli;

import com.simplecli.agent.Agent;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.agent.TaskAcceptance;
import com.simplecli.agent.TaskContract;
import com.simplecli.config.LlmClientFactory;
import com.simplecli.config.SimpleCliConfig;
import com.simplecli.history.ConversationLedger;
import com.simplecli.llm.LlmClient;
import com.simplecli.runtime.ExecutionService;
import com.simplecli.runtime.RootTaskLlmClient;
import com.simplecli.runtime.api.RuntimeApiServer;
import com.simplecli.runtime.api.RuntimeThreadStore;
import com.simplecli.runtime.task.DurableTaskManager;
import com.simplecli.tool.CommandSandboxMode;
import com.simplecli.tool.CommandSandboxStatus;
import com.simplecli.tool.ToolRegistry;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/** HTTP 与后台任务的装配。两种入口都运行 ReAct，不等待人工确认。 */
final class HeadlessTaskEntry {
    private HeadlessTaskEntry() {
    }

    static boolean isRuntimeServeCommand(String[] args) {
        return args != null
                && args.length >= 1
                && "serve".equalsIgnoreCase(args[0])
                && Arrays.stream(args).anyMatch("--http"::equalsIgnoreCase);
    }

    static int startRuntimeApiAndBlock(String[] args) {
        SimpleCliConfig config = SimpleCliConfig.load();
        LlmClient client = LlmClientFactory.createFromConfig(config);
        if (client == null) {
            System.err.println("❌ 错误: 未找到可用的 API Key");
            return 1;
        }
        int port = parseServePort(args, 8080);
        try {
            RuntimeThreadStore store = new RuntimeThreadStore(RuntimeThreadStore.defaultDbPath());
            RuntimeApiServer server = new RuntimeApiServer(
                    store,
                    prompt -> runHeadlessTask(prompt, client),
                    port,
                    RuntimeApiServer.configuredApiKey());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.close();
                store.close();
            }, "simplecli-runtime-api-shutdown"));
            server.start();
            System.out.println("✅ SimpleCLI Runtime API 已启动: http://127.0.0.1:" + server.port());
            System.out.println("   认证: Authorization: Bearer <SIMPLECLI_RUNTIME_API_KEY>");
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("❌ Runtime API 启动失败: " + e.getMessage());
            return 1;
        }
        return 0;
    }

    private static int parseServePort(String[] args, int defaultPort) {
        if (args == null) {
            return defaultPort;
        }
        for (int i = 0; i < args.length - 1; i++) {
            if ("--port".equalsIgnoreCase(args[i])) {
                try {
                    return Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException ignored) {
                    return defaultPort;
                }
            }
        }
        return defaultPort;
    }

    // 包内可见：预算回归测试直接调用无界面执行入口，验证请求计数与终止原因
    static ExecutionOutcome runHeadlessTask(String prompt, LlmClient llmClient) {
        return runHeadlessTask(prompt, llmClient, currentWorkingDirectory());
    }

    /**
     * 按明确的项目根运行无界面任务：检查的目录与实际写入的目录必须是同一个根，
     * 不能把当前 CLI 的检查结果套到另一个根（HTTP 入口使用实际工作目录）。
     */
    static ExecutionOutcome runHeadlessTask(String prompt, LlmClient llmClient, Path projectRoot) {
        // 统一请求预算：HTTP Runtime API、后台任务共用这个无界面入口，请求一律经根任务计数；
        // 根任务的复用与创建、停止条件到终止原因的映射由 ExecutionService 统一持有
        // 独立进程不经过 InteractiveCliSession：先按实际工作目录独立识别磁盘未决状态，
        // 恢复入口存在待处理记录时拒绝运行并给出可诊断结果，不发任何模型请求。
        Path root = projectRoot == null ? currentWorkingDirectory() : projectRoot.toAbsolutePath().normalize();
        LlmClient counted = RootTaskLlmClient.wrap(llmClient);
        return ExecutionService.runHeadless(() -> {
            String denial = WorkspaceRecoveryGate.checkProjectRoot(root);
            if (denial != null) {
                return new ExecutionOutcome(ExecutionOutcome.Reason.EXECUTION_ERROR,
                        denial, denial, TaskAcceptance.notEvaluated());
            }
            return runHeadlessAgent(prompt, counted, root);
        });
    }

    private static Path currentWorkingDirectory() {
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
    }

    private static ExecutionOutcome runHeadlessAgent(String prompt, LlmClient llmClient, Path projectRoot) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectRoot.toString());
        CommandSandboxStatus sandboxStatus = registry.configureCommandSandbox(
                CommandSandboxMode.fromConfiguration(),
                projectRoot);
        if (!sandboxStatus.message().isBlank()) {
            System.err.println(sandboxStatus.message());
        }
        Agent agent = new Agent(llmClient, registry);
        try {
            agent.setConversationLedger(ConversationLedger.openDefault(
                    Path.of(System.getProperty("user.home"))));
        } catch (IOException ignored) {
            // A background task should still run if its audit directory is temporarily unavailable.
        }
        TaskContract contract = TaskContract.understand(prompt);
        if (contract.needsConfirmation()) {
            return new ExecutionOutcome(ExecutionOutcome.Reason.EXECUTION_ERROR,
                    contract.confirmationSummary() + "\n请提供完整任务后重新提交。",
                    contract.confirmationSummary() + "\n请提供完整任务后重新提交。",
                    TaskAcceptance.notEvaluated());
        }
        return agent.runWithOutcome(prompt, contract);
    }

    static DurableTaskManager openTaskManager(AtomicReference<LlmClient> llmClientRef, Path projectRoot) {
        try {
            Path root = projectRoot.toAbsolutePath().normalize();
            DurableTaskManager manager = DurableTaskManager.openDefault(
                    prompt -> runHeadlessTask(prompt, llmClientRef.get(), root));
            manager.setWorkspaceRoot(root);
            return manager;
        } catch (Exception e) {
            throw new IllegalStateException("后台任务管理器初始化失败: " + e.getMessage(), e);
        }
    }
}
