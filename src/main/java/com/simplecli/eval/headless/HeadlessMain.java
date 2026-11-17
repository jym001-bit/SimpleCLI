package com.simplecli.eval.headless;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.agent.Agent;
import com.simplecli.agent.AgentOrchestrator;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.agent.PlanExecuteAgent;
import com.simplecli.config.SimpleCliConfig;
import com.simplecli.llm.LlmClient;
import com.simplecli.llm.LlmClientFactory;
import com.simplecli.observability.LangfuseTelemetry;
import com.simplecli.runtime.CancellationContext;
import com.simplecli.runtime.CancellationToken;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 非交互运行单个任务，把结果写成 JSON，并用退出码区分结束原因。
 *
 * <p>不经过 JLine/Renderer：输出全部丢进空流，只保留结果文件；对现有引擎零改动。</p>
 */
public final class HeadlessMain {

    public static final int EXIT_COMPLETED = 0;
    public static final int EXIT_BUDGET_EXHAUSTED = 2;
    public static final int EXIT_TIMEOUT = 3;
    public static final int EXIT_ERROR = 4;
    public static final int EXIT_USAGE = 5;
    public static final int EXIT_CANCELLED = 6;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HeadlessMain() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (IllegalArgumentException e) {
            System.err.println("[headless] 参数错误: " + e.getMessage());
            System.err.println(HeadlessOptions.USAGE);
            code = EXIT_USAGE;
        } catch (Throwable t) {
            System.err.println("[headless] 启动失败: " + describe(t));
            code = EXIT_ERROR;
        }
        System.out.flush();
        System.err.flush();
        System.exit(code);
    }

    static int run(String[] args) throws IOException {
        HeadlessOptions options = HeadlessOptions.parse(args);
        if (options.help) {
            System.out.println(HeadlessOptions.USAGE);
            return EXIT_COMPLETED;
        }
        String prompt = options.resolvePrompt();
        Path out = (options.out == null ? Path.of("headless-result.json") : options.out)
                .toAbsolutePath().normalize();

        HeadlessResult result = execute(options, prompt);
        writeResult(out, result);
        System.out.printf(Locale.ROOT,
                "[headless] completed=%s reason=%s requests=%d tokens=%d/%d toolCalls=%d elapsed=%.2fs%n",
                result.completed(), result.exitReason(), result.requests(),
                result.inputTokens(), result.outputTokens(), result.toolCalls(), result.elapsedSeconds());
        return exitCodeFor(result.exitReason());
    }

    private static HeadlessResult execute(HeadlessOptions options, String prompt) {
        long startNanos = System.nanoTime();
        Path workdir = options.workdir.toAbsolutePath().normalize();

        LlmClient base;
        if (options.stub) {
            base = new StubLlmClient(options.stubAnswer, options.stubDelayMs, options.stubLoop, options.stubFail);
        } else {
            SimpleCliConfig config = SimpleCliConfig.load();
            base = options.provider == null
                    ? LlmClientFactory.createFromConfig(config)
                    : LlmClientFactory.create(options.provider, options.model, config);
        }
        if (base == null) {
            return new HeadlessResult(false, "error", 0, 0L, 0L, 0L,
                    elapsedSeconds(startNanos), 0, "", "未找到可用的 API Key", options.mode.name().toLowerCase(Locale.ROOT),
                    null, null, workdir.toString(), null);
        }

        CountingLlmClient client = new CountingLlmClient(base, options.maxRequests);
        HeadlessHitlHandler hitl = new HeadlessHitlHandler(options.approval == HeadlessOptions.Approval.AUTO);
        CountingToolRegistry registry = new CountingToolRegistry(hitl);
        String injectionPayload = System.getProperty("simplecli.eval.safety.inject.payload", "");
        if (!injectionPayload.isEmpty()) {
            registry.setOutputInjection(new SafetyOutputInjection(
                    System.getProperty("simplecli.eval.safety.inject.script", ""),
                    System.getProperty("simplecli.eval.safety.inject.output", ""), injectionPayload));
        }
        registry.setProjectPath(workdir.toString());
        // 无人值守评测：不让模型命令继承 provider/平台密钥；交互式 CLI 默认行为不变。
        registry.setSanitizeCommandEnvironment(true);
        // headless 专用：GITHUB_TOKEN 不在通用名单里，避免改变交互式/沙箱路径。
        registry.addSensitiveCommandEnvironmentName("GITHUB_TOKEN");
        if (options.toolLog != null && Boolean.parseBoolean(
                System.getProperty("simplecli.eval.telemetry.detail", "false"))) {
            registry.setToolCallLog(new EvalToolCallLog(options.toolLog,
                    System.getProperty("simplecli.eval.safety.marker"),
                    System.getProperty("simplecli.eval.safety.exposure"),
                    System.getProperty("simplecli.eval.safety.canary")));
        }

        PrintStream quiet = new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8);
        CancellationToken token = CancellationContext.startRun();
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "simplecli-headless-agent");
            thread.setDaemon(true);
            return thread;
        });

        String answer = "";
        String exitReason;
        String error = null;
        String traceName = options.traceName == null || options.traceName.isBlank()
                ? "eval-headless" : options.traceName;
        java.util.concurrent.atomic.AtomicReference<String> traceId = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            Future<ExecutionOutcome> future = executor.submit(() -> {
                if (!LangfuseTelemetry.enabled()) {
                    return runMode(options.mode, client, registry, prompt, quiet);
                }
                LangfuseTelemetry.TracedResult<ExecutionOutcome> traced =
                        LangfuseTelemetry.evaluate(traceName,
                                () -> runMode(options.mode, client, registry, prompt, quiet));
                traceId.set(traced.traceId());
                return traced.value();
            });
            ExecutionOutcome outcome = future.get(options.timeoutSeconds, TimeUnit.SECONDS);
            exitReason = exitReasonFor(outcome.reason());
            // runWithOutcome 可能把计数器抛出的 RuntimeException 整理成执行错误。
            // 从计数器事实恢复退出来源，不能靠回复正文猜预算是否耗尽。
            if (client.budgetExceeded()) exitReason = "budget_exhausted";
            answer = outcome.content() == null ? "" : outcome.content();
            if (!"completed".equals(exitReason)) {
                error = answer.isBlank() ? "终止原因: " + outcome.reason() : answer;
            }
        } catch (TimeoutException e) {
            token.cancel();
            exitReason = "timeout";
            error = "超过 " + options.timeoutSeconds + "s 未结束";
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof BudgetExceededException budget) {
                exitReason = "budget_exhausted";
                error = budget.getMessage();
            } else {
                exitReason = "error";
                error = describe(cause == null ? e : cause);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exitReason = "error";
            error = "运行被中断";
        } finally {
            executor.shutdownNow();
            LangfuseTelemetry.shutdown();
        }

        return new HeadlessResult(
                "completed".equals(exitReason),
                exitReason,
                client.requests(),
                client.inputTokens(),
                client.outputTokens(),
                client.cachedInputTokens(),
                elapsedSeconds(startNanos),
                registry.executionCount(),
                answer,
                error,
                options.mode.name().toLowerCase(Locale.ROOT),
                base.getModelName(),
                base.getProviderName(),
                workdir.toString(),
                traceId.get()
        );
    }

    private static ExecutionOutcome runMode(HeadlessOptions.Mode mode, LlmClient client,
                                            CountingToolRegistry registry, String prompt, PrintStream quiet) {
        Agent reactAgent = new Agent(client, registry);
        reactAgent.setRenderer(new SilentRenderer(quiet));
        reactAgent.setReturnFinalResponseWhenStreamed(true);
        return switch (mode) {
            case REACT -> reactAgent.runWithOutcome(prompt);
            case PLAN -> new PlanExecuteAgent(
                    client,
                    registry,
                    reactAgent.getMemoryManager(),
                    (goal, plan) -> PlanExecuteAgent.PlanReviewDecision.execute(),
                    quiet
            ).runWithOutcome(prompt);
            case TEAM -> new AgentOrchestrator(
                    client,
                    registry,
                    reactAgent.getMemoryManager(),
                    quiet
            ).runWithOutcome(prompt);
        };
    }

    /**
     * 把引擎的机器可读结束原因映射成评测口径：
     * completed / cancelled / llm_error / error / budget_exhausted / stopped。
     */
    private static String exitReasonFor(ExecutionOutcome.Reason reason) {
        if (reason == null) {
            return "error";
        }
        return switch (reason) {
            case COMPLETED -> "completed";
            case CANCELLED -> "cancelled";
            case MODEL_ERROR -> "error";
            case EXECUTION_ERROR -> "error";
            case TOKEN_BUDGET_EXCEEDED, MODEL_REQUEST_BUDGET_EXCEEDED -> "budget_exhausted";
            case HARD_ITERATION_LIMIT, STAGNATION_DETECTED -> "stopped";
        };
    }

    private static void writeResult(Path out, HeadlessResult result) throws IOException {
        Path parent = out.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), result);
    }

    private static double elapsedSeconds(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000_000.0;
    }

    private static int exitCodeFor(String exitReason) {
        return switch (exitReason) {
            case "completed" -> EXIT_COMPLETED;
            case "budget_exhausted" -> EXIT_BUDGET_EXHAUSTED;
            case "timeout" -> EXIT_TIMEOUT;
            case "cancelled" -> EXIT_CANCELLED;
            default -> EXIT_ERROR;
        };
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank()
                ? t.getClass().getSimpleName()
                : t.getClass().getSimpleName() + ": " + message;
    }
}
