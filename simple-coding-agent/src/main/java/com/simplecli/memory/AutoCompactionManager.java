package com.simplecli.memory;

import com.simplecli.context.CompactionReason;
import com.simplecli.context.CompactionSettings;
import com.simplecli.llm.LlmClient;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * 自动压缩协调器，按代价从小到大执行：
 * <ol>
 *   <li>超大工具输出在回灌时已由 {@code ToolResultOffloader} 卸载（不在本类）；</li>
 *   <li>达到较低的清理阈值时，{@link ToolResultClearer} 把旧工具结果换成占位说明（可恢复）；</li>
 *   <li>仍达到摘要阈值时，优先使用实验性的会话记忆摘要，失败后回退到完整对话摘要（有损）。</li>
 * </ol>
 *
 * <p>主动压缩（{@link #compactIfNeeded}）和被动溢出恢复（{@link #forceCompact}）共用同一套
 * 清理器与完整摘要器，避免两条路径各自维护一份压缩逻辑或重复调用模型。被动恢复跳过阈值判断、
 * 不走会话记忆实验路径，并返回详细报告供会话记录与遥测使用。</p>
 */
public class AutoCompactionManager {
    public static final String SESSION_MEMORY_PROPERTY = "simplecli.compaction.session-memory.enabled";
    public static final String SESSION_MEMORY_ENV = "SIMPLECLI_SESSION_MEMORY_COMPACTION_ENABLED";

    private final ConversationHistoryCompactor fullCompactor;
    private final SessionMemoryCompactor sessionMemoryCompactor;
    private final ToolResultClearer toolResultClearer;
    private volatile CompactionSettings settings;

    public AutoCompactionManager(LlmClient llmClient) {
        this(llmClient, sessionMemoryEnabledByConfiguration(), CompactionSettings.fromConfiguration());
    }

    AutoCompactionManager(LlmClient llmClient, boolean sessionMemoryEnabled) {
        this(llmClient, sessionMemoryEnabled, CompactionSettings.defaults());
    }

    private AutoCompactionManager(LlmClient llmClient, boolean sessionMemoryEnabled,
                                  CompactionSettings settings) {
        this(new ConversationHistoryCompactor(llmClient, settings),
                new SessionMemoryCompactor(llmClient, sessionMemoryEnabled),
                ToolResultClearer.fromConfiguration(),
                settings);
    }

    /** 测试入口：不启用旧工具结果清理，只验证摘要路径。 */
    AutoCompactionManager(
            ConversationHistoryCompactor fullCompactor,
            SessionMemoryCompactor sessionMemoryCompactor) {
        this(fullCompactor, sessionMemoryCompactor,
                new ToolResultClearer(new ToolResultClearer.Config(false, 0, 0, java.util.Set.of())),
                CompactionSettings.defaults());
    }

    AutoCompactionManager(
            ConversationHistoryCompactor fullCompactor,
            SessionMemoryCompactor sessionMemoryCompactor,
            ToolResultClearer toolResultClearer) {
        this(fullCompactor, sessionMemoryCompactor, toolResultClearer, CompactionSettings.defaults());
    }

    AutoCompactionManager(
            ConversationHistoryCompactor fullCompactor,
            SessionMemoryCompactor sessionMemoryCompactor,
            ToolResultClearer toolResultClearer,
            CompactionSettings settings) {
        this.fullCompactor = fullCompactor;
        this.sessionMemoryCompactor = sessionMemoryCompactor;
        this.toolResultClearer = toolResultClearer;
        this.settings = settings == null ? CompactionSettings.defaults() : settings;
        if (this.fullCompactor != null) {
            this.fullCompactor.setSettings(this.settings);
        }
    }

    public void setLlmClient(LlmClient llmClient) {
        fullCompactor.setLlmClient(llmClient);
        sessionMemoryCompactor.setLlmClient(llmClient);
    }

    public void setSettings(CompactionSettings settings) {
        this.settings = settings == null ? CompactionSettings.defaults() : settings;
        if (fullCompactor != null) {
            fullCompactor.setSettings(this.settings);
        }
    }

    public CompactionSettings settings() {
        return settings;
    }

    /**
     * @param triggerTokens 摘要阈值；旧工具结果清理阈值由 {@link ToolResultClearer#triggerTokens(int)}
     *                      从它派生，始终更低，所以清理先于摘要发生
     */
    public Result compactIfNeeded(List<LlmClient.Message> history, int triggerTokens) {
        return compactIfNeeded(history, triggerTokens, -1);
    }

    /**
     * 主动压缩入口，允许传入结合供应商真实用量估算出的完整上下文占用。
     *
     * @param estimatedContextTokens 包含 system/tools 的上下文估算；<=0 时退回只按消息列表估算
     */
    public Result compactIfNeeded(List<LlmClient.Message> history, int triggerTokens,
                                  int estimatedContextTokens) {
        return compactIfNeeded(history, triggerTokens, estimatedContextTokens, TokenUsageRecorder.NONE);
    }

    /** 带摘要用量回调的主动压缩入口；每次摘要模型响应的 token 只回调一次。 */
    public Result compactIfNeeded(List<LlmClient.Message> history, int triggerTokens,
                                  int estimatedContextTokens, TokenUsageRecorder usageRecorder) {
        CompactionSettings active = settings;
        TokenUsageRecorder recorder = usageRecorder == null ? TokenUsageRecorder.NONE : usageRecorder;
        if (!active.autoCompactionEnabled() || triggerTokens <= 0) return Result.none();
        int beforeHistoryTokens = TokenBudget.estimateMessagesTokens(history);
        int beforeContextTokens = estimatedContextTokens > 0 ? estimatedContextTokens : beforeHistoryTokens;

        // 1. 先尝试清理旧工具结果，直接修改 history
        ToolResultClearer.Result clearedResult =
                toolResultClearer.clearIfNeeded(history, triggerTokens, beforeContextTokens);
        int cleared = clearedResult.clearedCount();
        int historyTokensAfterClear = TokenBudget.estimateMessagesTokens(history);
        int reduction = Math.max(0, beforeHistoryTokens - historyTokensAfterClear);
        int contextAfterClear = estimatedContextTokens > 0
                ? Math.max(0, estimatedContextTokens - reduction)
                : historyTokensAfterClear;
        if (cleared > 0) {
            // 工具结果正文已被替换，之前基于旧正文准备的会话记忆不再可信，必须重新生成。
            sessionMemoryCompactor.clear(history);
        }
        prepareSessionMemory(history, triggerTokens, recorder);

        // 2. 用清理后的占用重新判断：降回阈值以下就不需要摘要
        if (contextAfterClear < triggerTokens) {
            return cleared > 0 ? new Result(false, Strategy.TOOL_RESULT_CLEARING, cleared) : Result.none();
        }

        // 3. 清理后仍达到摘要阈值，尝试会话摘要
        if (sessionMemoryCompactor.compactIfReady(history, triggerTokens)) {
            int after = TokenBudget.estimateMessagesTokens(history);
            CompactionReport report = new CompactionReport(true, CompactionReason.THRESHOLD,
                    "session_memory", beforeHistoryTokens, after, false, -1, null,
                    null, null, 0L, 0, null);
            return new Result(true, Strategy.SESSION_MEMORY, cleared, report);
        }

        // 4. 回退到完整摘要。若真实用量显示已经达到阈值、但纯消息估算还低于阈值，
        //    直接强制摘要，避免“真实用量说快满了、估算却认为不用压缩”的错判。
        boolean useForcePath = estimatedContextTokens > 0
                && TokenBudget.estimateMessagesTokens(history) < triggerTokens;
        boolean compacted;
        CompactionReport report;
        if (useForcePath) {
            report = forceFullCompact(history, active, CompactionReason.THRESHOLD, recorder);
            compacted = report != null && report.compacted();
        } else {
            fullCompactor.clearLastReport();
            compacted = compactFull(history, triggerTokens, recorder);
            report = fullCompactor.takeLastReport();
            if (report == null) {
                report = CompactionReport.legacy(compacted, CompactionReason.THRESHOLD,
                        beforeHistoryTokens, TokenBudget.estimateMessagesTokens(history), 0L);
            }
        }
        if (compacted) {
            sessionMemoryCompactor.clear(history);
            return new Result(true, Strategy.FULL_SUMMARY, cleared, report);
        }
        return cleared > 0
                ? new Result(false, Strategy.TOOL_RESULT_CLEARING, cleared, report)
                : new Result(false, Strategy.NONE, 0, report);
    }

    /** 当前模型下旧工具结果清理的触发阈值；未启用时返回 0。 */
    public int toolResultClearTriggerTokens(int compactionTriggerTokens) {
        return toolResultClearer.config().enabled()
                ? toolResultClearer.triggerTokens(compactionTriggerTokens)
                : 0;
    }

    public ToolResultClearer.Config toolResultClearingConfig() {
        return toolResultClearer.config();
    }

    /** 手动 /compact 始终使用稳定的完整摘要路径。 */
    public Result compactNow(List<LlmClient.Message> history) {
        return compactNow(history, TokenUsageRecorder.NONE);
    }

    /** 带摘要用量回调的手动压缩入口。 */
    public Result compactNow(List<LlmClient.Message> history, TokenUsageRecorder usageRecorder) {
        TokenUsageRecorder recorder = usageRecorder == null ? TokenUsageRecorder.NONE : usageRecorder;
        int before = TokenBudget.estimateMessagesTokens(history);
        sessionMemoryCompactor.clear(history);
        fullCompactor.clearLastReport();
        boolean compacted = compactManual(history, recorder);
        CompactionReport report = fullCompactor.takeLastReport();
        if (report == null) {
            report = CompactionReport.legacy(compacted, CompactionReason.MANUAL,
                    before, TokenBudget.estimateMessagesTokens(history), 0L);
        }
        return compacted
                ? new Result(true, Strategy.FULL_SUMMARY, 0, report)
                : new Result(false, Strategy.NONE, 0, report);
    }

    /**
     * 被动溢出恢复：不做阈值判断，先清理旧工具结果，再强制完整摘要。
     * 不调用会话记忆实验路径，避免后台异步摘要状态干扰恢复。
     */
    public Result forceCompact(List<LlmClient.Message> history, CompactionReason reason) {
        return forceCompact(history, reason, TokenUsageRecorder.NONE);
    }

    /** 带摘要用量回调的被动恢复入口。 */
    public Result forceCompact(List<LlmClient.Message> history, CompactionReason reason,
                               TokenUsageRecorder usageRecorder) {
        TokenUsageRecorder recorder = usageRecorder == null ? TokenUsageRecorder.NONE : usageRecorder;
        CompactionSettings active = settings;
        CompactionReason effectiveReason = reason == null ? CompactionReason.OVERFLOW : reason;
        int before = TokenBudget.estimateMessagesTokens(history);
        int cleared = toolResultClearer.config().enabled()
                ? toolResultClearer.clearNow(history).clearedCount()
                : 0;
        if (cleared > 0) {
            // 恢复路径不做阈值判断；清理后旧会话记忆同样失效，避免后续误用。
            sessionMemoryCompactor.clear(history);
        }
        CompactionReport report = forceFullCompact(history, active, effectiveReason, recorder);
        if (report == null) {
            report = CompactionReport.legacy(false, effectiveReason, before,
                    TokenBudget.estimateMessagesTokens(history), 0L);
        }
        if (report.compacted()) {
            sessionMemoryCompactor.clear(history);
            return new Result(true, Strategy.FULL_SUMMARY, cleared, report);
        }
        if (cleared > 0) {
            return new Result(false, Strategy.TOOL_RESULT_CLEARING, cleared, report);
        }
        return new Result(false, Strategy.NONE, 0, report);
    }

    public void clear(List<LlmClient.Message> history) {
        sessionMemoryCompactor.clear(history);
    }

    public boolean isSessionMemoryEnabled() {
        return sessionMemoryCompactor.isEnabled();
    }

    /*
     * 兼容旧测试替身：它们只重写不带 recorder 的两参方法。正式路径总会传入非空 recorder，
     * 从而走带用量回调的新重载；没有预算的调用保持旧签名行为。
     */
    private boolean prepareSessionMemory(List<LlmClient.Message> history, int triggerTokens,
                                         TokenUsageRecorder recorder) {
        return recorder == TokenUsageRecorder.NONE
                ? sessionMemoryCompactor.prepareIfNeeded(history, triggerTokens)
                : sessionMemoryCompactor.prepareIfNeeded(history, triggerTokens, recorder);
    }

    private boolean compactFull(List<LlmClient.Message> history, int triggerTokens,
                                TokenUsageRecorder recorder) {
        return recorder == TokenUsageRecorder.NONE
                ? fullCompactor.compactIfNeeded(history, triggerTokens)
                : fullCompactor.compactIfNeeded(history, triggerTokens, recorder);
    }

    private boolean compactManual(List<LlmClient.Message> history, TokenUsageRecorder recorder) {
        return recorder == TokenUsageRecorder.NONE
                ? fullCompactor.compactNow(history)
                : fullCompactor.compactNow(history, recorder);
    }

    private CompactionReport forceFullCompact(List<LlmClient.Message> history,
                                              CompactionSettings effective, CompactionReason reason,
                                              TokenUsageRecorder recorder) {
        return recorder == TokenUsageRecorder.NONE
                ? fullCompactor.forceCompact(history, effective, reason)
                : fullCompactor.forceCompact(history, effective, reason, recorder);
    }

    public enum Strategy {
        NONE,
        /** 只清理了旧工具结果，没有做摘要。 */
        TOOL_RESULT_CLEARING,
        SESSION_MEMORY,
        FULL_SUMMARY
    }

    /**
     * @param compacted          是否做了摘要压缩（会话记忆或完整摘要）
     * @param clearedToolResults 本次在摘要之前清理的旧工具结果条数
     * @param report             完整摘要的详细结果；仅清理或测试替身可能为空
     */
    public record Result(boolean compacted, Strategy strategy, int clearedToolResults,
                         CompactionReport report) {
        public Result(boolean compacted, Strategy strategy) {
            this(compacted, strategy, 0, null);
        }

        public Result(boolean compacted, Strategy strategy, int clearedToolResults) {
            this(compacted, strategy, clearedToolResults, null);
        }

        static Result none() {
            return new Result(false, Strategy.NONE, 0, null);
        }
    }

    static boolean sessionMemoryEnabledByConfiguration() {
        String property = System.getProperty(SESSION_MEMORY_PROPERTY);
        if (property != null) return truthy(property);
        String env = System.getenv(SESSION_MEMORY_ENV);
        if (env != null) return truthy(env);
        String projectDotEnv = readDotEnv(new File(".env"), SESSION_MEMORY_ENV);
        if (projectDotEnv != null) return truthy(projectDotEnv);
        return truthy(readDotEnv(new File(System.getProperty("user.home"), ".env"), SESSION_MEMORY_ENV));
    }

    private static boolean truthy(String value) {
        if (value == null) return false;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return "1".equals(normalized) || "true".equals(normalized)
                || "yes".equals(normalized) || "on".equals(normalized);
    }

    private static String readDotEnv(File file, String key) {
        if (file == null || !file.isFile()) return null;
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                if (trimmed.startsWith(key + "=")) {
                    return trimmed.substring(key.length() + 1).trim();
                }
            }
        } catch (IOException ignored) {
            // 配置读取失败时保持默认关闭，完整摘要路径仍然可用。
        }
        return null;
    }
}
