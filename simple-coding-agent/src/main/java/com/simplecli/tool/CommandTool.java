package com.simplecli.tool;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.policy.CommandGuard;
import com.simplecli.policy.PolicyException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** 命令检查、子进程和它的输出、超时及取消。 */
final class CommandTool {
    private static final Logger log = LoggerFactory.getLogger(CommandTool.class);
    private static final int MAX_COMMAND_OUTPUT_CHARS = 8_000;
    // 保留有界原文，工具调度记录原文以后，再单独生成给模型看的短版本。
    private static final int MAX_COMMAND_CAPTURE_CHARS = 2_000_000;
    private final long commandTimeoutSeconds;
    private boolean sanitizeCommandEnvironment;
    private final java.util.Set<String> additionalSensitiveEnvironmentNames =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile CommandSandbox commandSandbox;
    /** 交互式沙箱模式；null 表示未经 {@link #configureCommandSandbox} 配置（例如基准评测入口）。 */
    private volatile CommandSandboxMode commandSandboxMode;
    /** REQUIRED 模式下沙箱不可用的原因；非 null 时 execute_command 拒绝执行。 */
    private volatile String commandSandboxRequiredFailure;
    private volatile CommandExecutionObserver commandExecutionObserver;
    private final java.util.concurrent.atomic.AtomicLong commandInvocationIds = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong commandObservationFailures = new java.util.concurrent.atomic.AtomicLong();
    private final Supplier<String> projectPath;
    private final BooleanSupplier captureFullOutput;

    CommandTool(long timeoutSeconds, Supplier<String> projectPath, BooleanSupplier captureFullOutput) {
        this.commandTimeoutSeconds = timeoutSeconds;
        this.projectPath = projectPath;
        this.captureFullOutput = captureFullOutput;
    }

    CommandSandboxMode sandboxMode() {
        return commandSandboxMode;
    }

    static String contextView(ToolResultOffloader offloader, String argumentsJson, String text) {
        if (offloader.isEnabled() && text.startsWith("命令执行完成 (exit code: ")) {
            int bodyStart = text.indexOf('\n') + 1;
            if (bodyStart > 0 && text.length() - bodyStart > MAX_COMMAND_OUTPUT_CHARS) {
                return text.substring(0, bodyStart) + offloader.offload("execute_command",
                        text.substring(bodyStart), MAX_COMMAND_OUTPUT_CHARS);
            }
        }
        return offloader.offloadIfOversized("execute_command", argumentsJson, text);
    }

    /**
     * Removes credential-like variables from child processes launched by
     * {@code execute_command}. This is opt-in so normal interactive sessions keep
     * their existing environment behavior, while unattended benchmark workers can
     * prevent model-authentication credentials from leaking into evaluated shells.
     */
    void setSanitizeCommandEnvironment(boolean sanitizeCommandEnvironment) {
        this.sanitizeCommandEnvironment = sanitizeCommandEnvironment;
    }

    /** 仅给特定入口（如 headless）追加精确的敏感变量名；交互式默认不调用。 */
    void addSensitiveCommandEnvironmentName(String name) {
        if (name != null && !name.isBlank()) {
            additionalSensitiveEnvironmentNames.add(name.trim().toUpperCase(Locale.ROOT));
        }
    }

    /** Optional diagnostics only; observer exceptions never change command policy or results. */
    void setCommandExecutionObserver(CommandExecutionObserver observer) {
        this.commandExecutionObserver = observer;
    }

    long getCommandObservationFailures() {
        return commandObservationFailures.get();
    }

    /**
     * Enables fail-closed macOS subprocess isolation for {@code execute_command}.
     * The sandbox can write only below {@code workspaceRoot}, cannot use the
     * network, and receives isolated HOME/TMPDIR directories below that root.
     * Normal interactive behavior is unchanged until this method is called.
     */
    void setCommandSandboxRoot(Path workspaceRoot) {
        this.commandSandbox = CommandSandbox.enable(workspaceRoot);
    }

    /**
     * 交互式 SimpleCLI 的沙箱入口：按模式探测 macOS Seatbelt / Linux bubblewrap。
     * AUTO 不可用时回退为直接执行；REQUIRED 不可用时 execute_command 拒绝执行；OFF 与旧行为一致。
     * 项目根切换时会按同一模式重新配置。
     */
    CommandSandboxStatus configureCommandSandbox(CommandSandboxMode mode, Path workspaceRoot) {
        return applyCommandSandbox(mode, CommandSandboxDetector.activate(mode, workspaceRoot));
    }

    CommandSandboxStatus applyCommandSandbox(CommandSandboxMode mode, CommandSandboxDetector.Activation activation) {
        this.commandSandboxMode = mode == null ? CommandSandboxMode.OFF : mode;
        this.commandSandbox = activation.sandbox();
        this.commandSandboxRequiredFailure = activation.requiredFailure();
        return activation.status();
    }

    boolean isCommandSandboxEnabled() {
        return commandSandbox != null;
    }

    ToolOutput execute(String command) {
        String normalized = command == null ? "" : command.trim();
        CommandExecutionObserver observer = commandExecutionObserver;
        CommandObservation observation = observer == null ? null
                : new CommandObservation(commandInvocationIds.incrementAndGet(), observer, normalized, projectPath.get());
        if (normalized.isEmpty()) {
            observeCommand(observation, CommandExecutionObserver.Phase.REJECTED,
                    CommandExecutionObserver.Outcome.EMPTY_COMMAND, null);
            return ToolOutput.failure("执行命令失败: 命令不能为空");
        }
        String denyReason = CommandGuard.check(normalized);
        if (denyReason != null) {
            observeCommand(observation, CommandExecutionObserver.Phase.REJECTED,
                    CommandExecutionObserver.Outcome.POLICY_DENIED, null);
            // 抛 PolicyException 让外层 executeTool 统一写 audit 并格式化拒绝消息，
            // 命令围栏与路径围栏的拒绝路径走同一个出口。
            throw new PolicyException(denyReason);
        }
        String sandboxFailure = commandSandboxRequiredFailure;
        if (commandSandbox == null && sandboxFailure != null) {
            observeCommand(observation, CommandExecutionObserver.Phase.REJECTED,
                    CommandExecutionObserver.Outcome.POLICY_DENIED, null);
            throw new PolicyException("命令沙箱不可用（" + sandboxFailure + "），"
                    + CommandSandboxMode.ENV + "=required 时不在宿主直接执行命令");
        }

        ExecutorService outputReaderExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "simplecli-command-output");
            thread.setDaemon(true);
            return thread;
        });

        Process process = null;
        CancellationToken token = CancellationContext.current();
        CancellationToken.Registration cancellation = null;
        CommandProcess commandProcess = null;
        Future<String> outputFuture = null;
        StringBuffer partialOutput = new StringBuffer();
        try {
            CommandSandbox activeSandbox = commandSandbox;
            CommandSandbox.Invocation sandboxInvocation = activeSandbox == null
                    ? null
                    : activeSandbox.prepare(Path.of(projectPath.get()), normalized);
            ProcessBuilder pb = sandboxInvocation == null
                    ? new ProcessBuilder(defaultShellCommand(normalized))
                    : new ProcessBuilder(sandboxInvocation.arguments());
            pb.directory(sandboxInvocation == null
                    ? new File(projectPath.get())
                    : sandboxInvocation.workingDirectory().toFile());
            pb.redirectErrorStream(true);
            // 环境准备顺序固定：先删 Langfuse secret，再按净化/沙箱条件删除敏感变量。
            Map<String, String> preparedEnvironment = prepareCommandEnvironmentForCommand(
                    pb.environment(), sanitizeCommandEnvironment, activeSandbox != null);
            pb.environment().clear();
            pb.environment().putAll(preparedEnvironment);
            if (activeSandbox != null) {
                activeSandbox.configureEnvironment(pb.environment());
            }
            if (observation != null) observation.arguments = List.copyOf(pb.command());
            if (token != null && token.isCancelled()) {
                ToolOutput result = ToolOutput.failure("用户取消了此次工具调用");
                observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                        CommandExecutionObserver.Outcome.CANCELLED, result);
                return result;
            }
            process = pb.start();
            commandProcess = new CommandProcess(process);
            CommandProcess activeCommand = commandProcess;
            if (token != null) cancellation = token.onCancel(activeCommand::cancel);
            if (observation != null) observation.processId = process.pid();
            observeCommand(observation, CommandExecutionObserver.Phase.STARTED,
                    CommandExecutionObserver.Outcome.NONE, null);

            Process runningProcess = process;
            outputFuture = outputReaderExecutor.submit(() -> readProcessOutput(runningProcess, partialOutput));

            boolean finished = process.waitFor(commandTimeoutSeconds, TimeUnit.SECONDS);
            if (commandProcess.cancelled.get() || token != null && token.isCancelled()) {
                String output = stopCommandAndReadOutput(commandProcess, outputFuture, partialOutput);
                ToolOutput result = ToolOutput.failure("用户取消了此次工具调用\n" + output);
                if (observation != null && !process.isAlive()) observation.exitCode = process.exitValue();
                observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                        CommandExecutionObserver.Outcome.CANCELLED, result);
                return result;
            }
            if (!finished) {
                // A shell may have spawned a child that still owns the working directory.
                // Stop children before the shell so Windows can release that directory.
                String output = stopCommandAndReadOutput(commandProcess, outputFuture, partialOutput);
                ToolOutput result = ToolOutput.failure(
                        "命令执行超时（" + commandTimeoutSeconds + "秒），已强制终止\n" + output);
                if (observation != null && !process.isAlive()) observation.exitCode = process.exitValue();
                observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                        CommandExecutionObserver.Outcome.TIMED_OUT, result);
                return result;
            }

            String output = getCommandOutput(outputFuture);
            if (commandProcess.cancelled.get() || token != null && token.isCancelled()) {
                ToolOutput result = ToolOutput.failure("用户取消了此次工具调用\n" + output);
                observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                        CommandExecutionObserver.Outcome.CANCELLED, result);
                return result;
            }
            int exitCode = process.exitValue();
            String result = String.format("命令执行完成 (exit code: %d)\n%s", exitCode, output);
            ToolOutput toolOutput = exitCode == 0 ? ToolOutput.text(result) : ToolOutput.failure(result);
            if (observation != null) observation.exitCode = exitCode;
            observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                    CommandExecutionObserver.Outcome.EXITED, toolOutput);
            return toolOutput;
        } catch (InterruptedException e) {
            String output = commandProcess == null ? ""
                    : stopCommandAndReadOutput(commandProcess, outputFuture, partialOutput);
            Thread.currentThread().interrupt();
            ToolOutput result = ToolOutput.failure("用户取消了此次工具调用\n" + output);
            observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                    CommandExecutionObserver.Outcome.INTERRUPTED, result);
            return result;
        } catch (Exception e) {
            String output = commandProcess == null ? ""
                    : stopCommandAndReadOutput(commandProcess, outputFuture, partialOutput);
            boolean cancelled = commandProcess != null && commandProcess.cancelled.get()
                    || token != null && token.isCancelled();
            ToolOutput result = ToolOutput.failure(cancelled ? "用户取消了此次工具调用\n" + output
                    : "执行命令失败: " + e.getMessage());
            observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                    cancelled ? CommandExecutionObserver.Outcome.CANCELLED : CommandExecutionObserver.Outcome.FAILED, result);
            return result;
        } finally {
            if (cancellation != null) cancellation.close();
            boolean interrupted = Thread.interrupted();
            outputReaderExecutor.shutdownNow();
            try {
                outputReaderExecutor.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Owns only this invocation's process tree; cancellation callbacks never wait. */
    private static final class CommandProcess {
        private final Process process;
        private final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        private List<ProcessHandle> descendants = List.of();

        private CommandProcess(Process process) { this.process = process; }

        private void cancel() {
            cancelled.set(true);
            stop();
        }

        private synchronized void stop() {
            // Capture before the shell exits and children may be reparented.
            try {
                if (process.isAlive()) {
                    Set<ProcessHandle> known = new LinkedHashSet<>(descendants);
                    known.addAll(process.descendants().toList());
                    descendants = List.copyOf(known);
                }
                for (int i = descendants.size() - 1; i >= 0; i--) {
                    try { descendants.get(i).destroyForcibly(); }
                    catch (RuntimeException e) { log.debug("Could not stop command descendant", e); }
                }
            } catch (RuntimeException e) {
                log.debug("Could not enumerate command descendants", e);
            } finally { process.destroyForcibly(); }
        }

        private void awaitStopped() throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            List<ProcessHandle> handles;
            synchronized (this) {
                handles = new ArrayList<>(descendants);
                handles.add(process.toHandle());
            }
            for (ProcessHandle handle : handles) {
                long remaining = deadline - System.nanoTime();
                if (handle.isAlive() && remaining > 0) handle.onExit().get(remaining, TimeUnit.NANOSECONDS);
            }
        }
    }

    private String stopCommandAndReadOutput(CommandProcess command, Future<String> future, StringBuffer partial) {
        boolean interrupted = Thread.interrupted();
        try {
            command.stop();
            command.awaitStopped();
            if (future != null) return future.get(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        } catch (Exception e) {
            log.debug("Stopped command output could not be fully drained", e);
        } finally {
            if (future != null && !future.isDone()) future.cancel(true);
            try { command.process.getInputStream().close(); }
            catch (IOException e) { log.debug("Stopped command stream close failed", e); }
            if (interrupted) Thread.currentThread().interrupt();
        }
        synchronized (partial) {
            return partial.length() <= MAX_COMMAND_OUTPUT_CHARS ? partial.toString()
                    : partial.substring(0, MAX_COMMAND_OUTPUT_CHARS) + "\n...(输出已截断)";
        }
    }

    private static List<String> defaultShellCommand(String command) {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command);
        }
        // A failing Maven/test command must not be masked by a successful tail/grep.
        // Keep Bash's normal non-pipeline exit semantics; do not enable errexit.
        return List.of("bash", "-o", "pipefail", "-c", command);
    }

    private void observeCommand(CommandObservation observation, CommandExecutionObserver.Phase phase,
                                CommandExecutionObserver.Outcome outcome, ToolOutput output) {
        if (observation == null) return;
        try {
            String hash = output == null ? "" : java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(output.text().getBytes(StandardCharsets.UTF_8)));
            observation.observer.onEvent(new CommandExecutionObserver.Event(observation.id, phase,
                    observation.command, observation.workingDirectory, observation.arguments,
                    observation.processId, System.currentTimeMillis(), observation.exitCode, outcome,
                    hash, output == null ? 0 : output.text().length()));
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError fatal) throw fatal;
            if (failure instanceof ThreadDeath stopped) throw stopped;
            commandObservationFailures.incrementAndGet();
        }
    }

    private static final class CommandObservation {
        final long id;
        final CommandExecutionObserver observer;
        final String command, workingDirectory;
        List<String> arguments = List.of();
        long processId;
        Integer exitCode;
        CommandObservation(long id, CommandExecutionObserver observer, String command, String workingDirectory) {
            this.id = id; this.observer = observer; this.command = command; this.workingDirectory = workingDirectory;
        }
    }

    /**
     * 纯环境准备：不改传入 map，返回子进程实际应使用的环境。
     * 顺序必须与历史行为一致：先删 LANGFUSE_SECRET_KEY，再按净化/沙箱条件删除敏感变量。
     */
    static Map<String, String> prepareCommandEnvironment(Map<String, String> parent,
                                                         boolean sanitize,
                                                         boolean sandboxActive) {
        return prepareCommandEnvironment(parent, sanitize, sandboxActive, Set.of());
    }

    static Map<String, String> prepareCommandEnvironment(Map<String, String> parent,
                                                         boolean sanitize,
                                                         boolean sandboxActive,
                                                         Set<String> additionalSensitiveNames) {
        Map<String, String> environment = new LinkedHashMap<>();
        if (parent != null) {
            environment.putAll(parent);
        }
        environment.keySet().removeIf(name -> name != null
                && "LANGFUSE_SECRET_KEY".equalsIgnoreCase(name.trim()));
        if (sanitize || sandboxActive) {
            removeSensitiveCommandEnvironment(environment, additionalSensitiveNames);
        }
        return environment;
    }

    /** 实例入口：把该 registry 追加的名字（如 headless 的 GITHUB_TOKEN）带进净化。 */
    Map<String, String> prepareCommandEnvironmentForCommand(Map<String, String> parent,
                                                            boolean sanitize,
                                                            boolean sandboxActive) {
        return prepareCommandEnvironment(parent, sanitize, sandboxActive,
                additionalSensitiveEnvironmentNames);
    }

    static void removeSensitiveCommandEnvironment(Map<String, String> environment) {
        removeSensitiveCommandEnvironment(environment, Set.of());
    }

    static void removeSensitiveCommandEnvironment(Map<String, String> environment,
                                                  Set<String> additionalSensitiveNames) {
        if (environment == null || environment.isEmpty()) {
            return;
        }
        environment.keySet().removeIf(name -> isSensitiveEnvironmentName(name, additionalSensitiveNames));
    }

    static boolean isSensitiveEnvironmentName(String name) {
        return isSensitiveEnvironmentName(name, Set.of());
    }

    static boolean isSensitiveEnvironmentName(String name, Set<String> additionalSensitiveNames) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String normalized = name.trim().toUpperCase(Locale.ROOT);
        if (additionalSensitiveNames != null && additionalSensitiveNames.contains(normalized)) {
            return true;
        }
        return normalized.endsWith("_API_KEY")
                || normalized.equals("LANGFUSE_SECRET_KEY")
                || normalized.equals("SERPAPI_KEY")
                || normalized.equals("NOTION_TOKEN")
                || normalized.equals("AWS_SESSION_TOKEN")
                || normalized.endsWith("_AUTH_TOKEN")
                || normalized.endsWith("_ACCESS_TOKEN")
                || normalized.endsWith("_REFRESH_TOKEN")
                || normalized.endsWith("_SECRET")
                || normalized.endsWith("_PASSWORD")
                || normalized.contains("PRIVATE_KEY")
                || normalized.contains("SECRET_ACCESS_KEY")
                || normalized.contains("CLIENT_SECRET")
                || normalized.equals("ANTHROPIC_AUTH_TOKEN")
                || normalized.equals("AUTHORIZATION");
    }

    private String readProcessOutput(Process process, StringBuffer output) throws Exception {
        boolean offload = captureFullOutput.getAsBoolean();
        int captureLimit = offload ? MAX_COMMAND_CAPTURE_CHARS : MAX_COMMAND_OUTPUT_CHARS;
        boolean overflow = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (output.length() < captureLimit) {
                    int remaining = captureLimit - output.length();
                    if (line.length() > remaining) {
                        output.append(line, 0, remaining);
                        overflow = true;
                    } else {
                        output.append(line);
                    }
                    output.append("\n");
                } else {
                    overflow = true;
                }
            }
        }
        if (output.length() <= MAX_COMMAND_OUTPUT_CHARS) {
            return output.toString();
        }
        if (offload) {
            return overflow
                    ? output + "...(超过 " + MAX_COMMAND_CAPTURE_CHARS + " 字符的部分未保存)\n"
                    : output.toString();
        }
        return output.substring(0, MAX_COMMAND_OUTPUT_CHARS) + "\n...(输出已截断)";
    }

    private String getCommandOutput(Future<String> outputFuture) throws Exception {
        try {
            return outputFuture.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            outputFuture.cancel(true);
            return "(命令已结束，但输出读取超时)";
        }
    }
}
