package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.agent.ExecutionOutcome;
import com.paicli.agent.TaskContract;
import com.paicli.config.PaiCliConfig;
import com.paicli.history.ConversationLedger;
import com.paicli.llm.LlmClient;
import com.paicli.config.LlmClientFactory;
import com.paicli.runtime.ExecutionService;
import com.paicli.runtime.RootTaskLlmClient;
import com.paicli.observability.LangfuseTelemetry;
import com.paicli.runtime.api.RuntimeApiServer;
import com.paicli.runtime.api.RuntimeThreadStore;
import com.paicli.runtime.task.DurableTaskManager;
import com.paicli.tool.ToolRegistry;
import com.paicli.wechat.WechatCommandMain;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * PaiCLI 的启动入口：只负责配置日志、按参数选择入口（微信 wechat 子命令、HTTP Runtime API 的 serve 模式、
 * 默认交互命令行）和进程退出。交互会话的装配与主循环在 {@link InteractiveCliSession}，
 * 交互输入、结果展示、配置命令等机器在 com.paicli.cli 的各分工类里（CliTerminalInput、CliStatusDisplay、
 * CliModelConfigCommands、BrowserChannelCommands、WechatChannelControl），执行一律经
 * com.paicli.runtime.ExecutionService。无界面入口（后台任务、HTTP）在本类的 runHeadlessTask 汇聚。
 * 版本显示 v16.1.0，Maven 打出的 jar 叫 paicli-1.0-SNAPSHOT.jar，两者不一致是正常的。
 */
public class Main {
    private static final String ENV_FILE = ".env";
    private static final String LOG_DIR_PROPERTY = "paicli.log.dir";
    private static final String LOG_LEVEL_PROPERTY = "paicli.log.level";
    private static final String LOG_MAX_HISTORY_PROPERTY = "paicli.log.maxHistory";
    private static final String LOG_MAX_FILE_SIZE_PROPERTY = "paicli.log.maxFileSize";
    private static final String LOG_TOTAL_SIZE_CAP_PROPERTY = "paicli.log.totalSizeCap";

    public static void main(String[] args) {
        configureAwtForCli();
        if (WechatCommandMain.isWechatCommand(args)) {
            configureLogging();
            int code = WechatCommandMain.run(args);
            if (code != 0) {
                System.exit(code);
            }
            return;
        }
        if (isRuntimeServeCommand(args)) {
            configureLogging();
            startRuntimeApiAndBlock(args);
            return;
        }

        configureLogging();

        try {
            new InteractiveCliSession().run();
        } catch (IOException e) {
            System.err.println("❌ 终端初始化失败: " + e.getMessage());
            System.exit(1);
        } finally {
            com.paicli.observability.LangfuseTelemetry.shutdown();
        }
    }

    private static boolean isRuntimeServeCommand(String[] args) {
        return args != null
                && args.length >= 1
                && "serve".equalsIgnoreCase(args[0])
                && java.util.Arrays.stream(args).anyMatch("--http"::equalsIgnoreCase);
    }

    private static void startRuntimeApiAndBlock(String[] args) {
        PaiCliConfig config = PaiCliConfig.load();
        LlmClient client = LlmClientFactory.createFromConfig(config);
        if (client == null) {
            System.err.println("❌ 错误: 未找到可用的 API Key");
            System.exit(1);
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
            }, "paicli-runtime-api-shutdown"));
            server.start();
            System.out.println("✅ PaiCLI Runtime API 已启动: http://127.0.0.1:" + server.port());
            System.out.println("   认证: Authorization: Bearer <PAICLI_RUNTIME_API_KEY>");
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("❌ Runtime API 启动失败: " + e.getMessage());
            System.exit(1);
        }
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
    static com.paicli.agent.ExecutionOutcome runHeadlessTask(String prompt, LlmClient llmClient) {
        // 统一请求预算：HTTP Runtime API、后台任务共用这个无界面入口，请求一律经根任务计数；
        // 根任务的复用与创建、停止条件到终止原因的映射由 ExecutionService 统一持有
        LlmClient counted = RootTaskLlmClient.wrap(llmClient);
        return ExecutionService.runHeadless(() -> runHeadlessAgent(prompt, counted));
    }

    private static com.paicli.agent.ExecutionOutcome runHeadlessAgent(String prompt, LlmClient llmClient) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(Path.of(".").toAbsolutePath().normalize().toString());
        com.paicli.tool.CommandSandboxStatus sandboxStatus = registry.configureCommandSandbox(
                com.paicli.tool.CommandSandboxMode.fromConfiguration(),
                Path.of(registry.getProjectPath()));//配置命令沙箱
        if (!sandboxStatus.message().isBlank()) {
            System.err.println(sandboxStatus.message());
        }
        Agent agent = new Agent(llmClient, registry);//真正执行任务的Agent 怎样请求模型 怎样执行工具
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
                    com.paicli.agent.TaskAcceptance.notEvaluated());
        }
        return agent.runWithOutcome(prompt, contract);
    }

    /**
     * /index 的索引目标选择：只把目标记进 ToolRegistry 的独立索引位，不改工作区。
     * 路径不存在视为索引失败，保留先前选择。包内可见供回归测试直接调用。
     */
    static String applyIndexSelection(String requestedPath, ToolRegistry toolRegistry) {
        Path root = Path.of(requestedPath).toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            return toolRegistry.ragIndexTarget() != null
                    ? toolRegistry.ragIndexTarget() : toolRegistry.getProjectPath();
        }
        toolRegistry.setRagIndexTarget(root.toString());
        return root.toString();
    }

    static DurableTaskManager openTaskManager(AtomicReference<LlmClient> llmClientRef) {
        try {
            return DurableTaskManager.openDefault(prompt -> runHeadlessTask(prompt, llmClientRef.get()));
        } catch (Exception e) {
            throw new IllegalStateException("后台任务管理器初始化失败: " + e.getMessage(), e);
        }
    }

    static void configureAwtForCli() {
        if (!isMacOs()) {
            return;
        }
        System.setProperty("java.awt.headless", "true");
    }

    static boolean isMacOs() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    private static void configureLogging() {
        configureLogProperty(LOG_DIR_PROPERTY, "PAICLI_LOG_DIR",
                Path.of(System.getProperty("user.home"), ".paicli", "logs").toString());
        configureLogProperty(LOG_LEVEL_PROPERTY, "PAICLI_LOG_LEVEL", "INFO");
        configureLogProperty(LOG_MAX_HISTORY_PROPERTY, "PAICLI_LOG_MAX_HISTORY", "7");
        configureLogProperty(LOG_MAX_FILE_SIZE_PROPERTY, "PAICLI_LOG_MAX_FILE_SIZE", "10MB");
        configureLogProperty(LOG_TOTAL_SIZE_CAP_PROPERTY, "PAICLI_LOG_TOTAL_SIZE_CAP", "100MB");

        try {
            Files.createDirectories(Path.of(System.getProperty(LOG_DIR_PROPERTY)));
        } catch (IOException e) {
            System.err.println("⚠️ 创建日志目录失败: " + e.getMessage());
        }
    }

    private static void configureLogProperty(String propertyName, String envKey, String defaultValue) {
        String configuredValue = System.getProperty(propertyName);
        if (configuredValue == null || configuredValue.isBlank()) {
            configuredValue = loadConfigValue(envKey, defaultValue);
        }
        if (configuredValue != null && !configuredValue.isBlank()) {
            if (LOG_DIR_PROPERTY.equals(propertyName)) {
                configuredValue = expandHome(configuredValue.trim());
            }
            System.setProperty(propertyName, configuredValue.trim());
        }
    }

    private static String expandHome(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        if (value.equals("~")) {
            return System.getProperty("user.home");
        }
        if (value.startsWith("~/")) {
            return Path.of(System.getProperty("user.home"), value.substring(2)).toString();
        }
        return value;
    }

    static String loadConfigValue(String key, String defaultValue) {
        String sysValue = System.getProperty(key);
        if (sysValue != null && !sysValue.isBlank()) {
            return sysValue.trim();
        }

        String envValue = System.getenv(key);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        File currentEnv = new File(ENV_FILE);
        if (currentEnv.exists()) {
            String value = readValueFromFile(currentEnv, key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }

        File homeEnv = new File(System.getProperty("user.home"), ENV_FILE);
        if (homeEnv.exists()) {
            String value = readValueFromFile(homeEnv, key);
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }

        return defaultValue;
    }

    private static String readValueFromFile(File file, String key) {
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith(key + "=")) {
                    return line.substring((key + "=").length()).trim();
                }
            }
        } catch (IOException e) {
            System.err.println("读取 .env 文件失败: " + e.getMessage());
        }
        return null;
    }
}
