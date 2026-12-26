package com.simplecli.agent;

import com.simplecli.context.CompactionReason;
import com.simplecli.context.CompactionSettings;
import com.simplecli.core.ContextRecoveryDecision;
import com.simplecli.core.ContextRecoveryTrigger;
import com.simplecli.llm.LlmClient;
import com.simplecli.memory.AutoCompactionManager;
import com.simplecli.memory.CompactionReport;
import com.simplecli.memory.TokenUsageRecorder;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 溢出恢复状态机单测：禁用开关、每独立恢复最多一次、模型切换重置、持久化失败回滚和仅清理路径。
 */
class ContextRecoveryControllerTest {

    private static final CompactionSettings ENABLED =
            new CompactionSettings(true, true, 16_384, 40);

    @Test
    void disabledOverflowRecoveryLeavesHistoryAndCompactorUntouched() {
        StubHost host = new StubHost(ENABLED.withOverflowRecoveryEnabled(false));
        ContextRecoveryController controller = new ContextRecoveryController();

        ContextRecoveryDecision decision = controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host);

        assertEquals(ContextRecoveryDecision.Action.NOT_HANDLED, decision.action());
        assertEquals(0, host.manager.calls);
        assertEquals(List.of("system", "user", "assistant"), roles(host.history));
        assertEquals(0, host.commits);
    }

    @Test
    void eachIndependentRecoveryUsesAtMostOneCompactionRetry() {
        StubHost host = new StubHost(ENABLED);
        ContextRecoveryController controller = new ContextRecoveryController();

        ContextRecoveryDecision first = controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host);

        assertEquals(ContextRecoveryDecision.Action.RETRY, first.action());
        assertEquals(1, host.manager.calls);
        assertEquals(1, host.commits);
        assertEquals(1, host.lastReport.recoveryAttempts());
        assertEquals(1, host.prepareRetries);
        assertTrue(host.history.get(1).content().contains("[已压缩的历史对话摘要]"));

        ContextRecoveryDecision second = controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host);

        assertEquals(ContextRecoveryDecision.Action.FAILED, second.action());
        assertNotNull(second.failure());
        assertTrue(second.failure().getMessage().contains("已完成一次压缩重试后仍然超出"));
        assertEquals(1, host.manager.calls, "第二次溢出不再压缩");
        assertEquals(1, host.commits);

        // 重试成功后拿到有效响应，下一次独立失败可以再恢复一次。
        controller.onModelTurnAccepted();
        ContextRecoveryDecision afterProgress = controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host);
        assertEquals(ContextRecoveryDecision.Action.RETRY, afterProgress.action());
        assertEquals(2, host.manager.calls);
    }

    @Test
    void modelSwitchAndNewTaskResetAttemptState() {
        StubHost host = new StubHost(ENABLED);
        ContextRecoveryController controller = new ContextRecoveryController();
        controller.onNewTask(host.modelKey());

        assertEquals(ContextRecoveryDecision.Action.RETRY, controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host)
                .action());
        assertEquals(ContextRecoveryDecision.Action.FAILED, controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host)
                .action());

        host.modelKey = "provider/other-model";
        assertEquals(ContextRecoveryDecision.Action.RETRY, controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host)
                .action(), "模型切换后旧恢复状态失效，允许重新尝试一次");
        assertEquals(2, host.manager.calls);

        controller.onNewTask("provider/other-model");
        assertEquals(ContextRecoveryDecision.Action.RETRY, controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host)
                .action(), "新任务拥有独立的恢复次数");
        assertEquals(3, host.manager.calls);
    }

    @Test
    void persistenceFailureRestoresOriginalHistory() {
        StubHost host = new StubHost(ENABLED);
        host.failCommit = true;
        List<LlmClient.Message> snapshot = List.copyOf(host.history);
        ContextRecoveryController controller = new ContextRecoveryController();

        ContextRecoveryDecision decision = controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), host);

        assertEquals(ContextRecoveryDecision.Action.FAILED, decision.action());
        assertNotNull(decision.failure());
        assertTrue(decision.failure().getMessage().contains("保存会话检查点失败"),
                decision.failure().getMessage());
        assertEquals(snapshot, host.history, "检查点写入失败必须恢复原始上下文");
        assertEquals(1, host.manager.calls);
        assertEquals(0, host.commits);
        assertTrue(host.invalidations >= 2, "压缩后和回滚后都应使用量锚点失效");
    }

    @Test
    void clearedOnlyRecoveryIsAcceptedOnlyWhenContextDropsBelowTrigger() {
        StubHost accepted = new StubHost(ENABLED);
        accepted.manager.mode = StubCompactionManager.Mode.CLEAR_ONLY;
        accepted.triggerTokens = 1_000;
        accepted.contextTokens = 5_000;
        accepted.manager.afterMutate = () -> accepted.contextTokens = 600;
        ContextRecoveryController controller = new ContextRecoveryController();

        ContextRecoveryDecision decision = controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), accepted);

        assertEquals(ContextRecoveryDecision.Action.RETRY, decision.action());
        assertEquals(1, accepted.commits);
        assertEquals("tool_result_clearing", accepted.lastReport.strategy());
        assertTrue(accepted.lastReport.compacted());

        StubHost stillOver = new StubHost(ENABLED);
        stillOver.manager.mode = StubCompactionManager.Mode.CLEAR_ONLY;
        stillOver.triggerTokens = 1_000;
        stillOver.contextTokens = 5_000;
        stillOver.manager.afterMutate = () -> stillOver.contextTokens = 1_500;
        List<LlmClient.Message> snapshot = List.copyOf(stillOver.history);

        ContextRecoveryDecision rejected = controller.recover(
                ContextRecoveryTrigger.CONTEXT_OVERFLOW, new IOException("maximum context length"), stillOver);

        assertEquals(ContextRecoveryDecision.Action.FAILED, rejected.action());
        assertEquals(snapshot, stillOver.history, "清理后仍高于阈值时恢复原上下文");
        assertEquals(0, stillOver.commits);
    }

    @Test
    void compactionFailureRestoresHistoryAndReportsReason() {
        StubHost host = new StubHost(ENABLED);
        host.manager.mode = StubCompactionManager.Mode.FAIL;
        List<LlmClient.Message> snapshot = List.copyOf(host.history);
        ContextRecoveryController controller = new ContextRecoveryController();

        ContextRecoveryDecision decision = controller.recover(
                ContextRecoveryTrigger.TRUNCATED_RESPONSE, new IOException("truncated"), host);

        assertEquals(ContextRecoveryDecision.Action.FAILED, decision.action());
        assertTrue(decision.failure().getMessage().contains("模型输出被截断"),
                decision.failure().getMessage());
        assertEquals(snapshot, host.history);
        assertEquals(0, host.commits);
    }

    private static List<String> roles(List<LlmClient.Message> history) {
        return history.stream().map(LlmClient.Message::role).toList();
    }

    private static final class StubHost implements ContextRecoveryController.RecoveryHost {
        private final List<LlmClient.Message> history = new ArrayList<>(List.of(
                LlmClient.Message.system("system"),
                LlmClient.Message.user("old input"),
                LlmClient.Message.assistant("old answer")));
        private final StubCompactionManager manager = new StubCompactionManager();
        private CompactionSettings settings;
        private String modelKey = "provider/model-a";
        private boolean failCommit;
        private int contextTokens = 5_000;
        private int triggerTokens = 1_000;
        private int commits;
        private int prepareRetries;
        private int invalidations;
        private CompactionReport lastReport;

        private StubHost(CompactionSettings settings) {
            this.settings = settings;
            this.manager.host = this;
        }

        @Override public List<LlmClient.Message> history() { return history; }
        @Override public CompactionSettings settings() { return settings; }
        @Override public String modelKey() { return modelKey; }
        @Override public int estimateContextTokens() { return contextTokens; }
        @Override public int triggerTokens() { return triggerTokens; }
        @Override public AutoCompactionManager compactionManager() { return manager; }
        @Override public TokenUsageRecorder tokenUsageRecorder() { return TokenUsageRecorder.NONE; }
        @Override public void invalidateUsage() { invalidations++; }

        @Override
        public void commitRecovery(CompactionReport report, CompactionReason reason, String trigger,
                                   int contextTokensBefore, int contextTokensAfter, int attempts,
                                   int beforeMessages) throws IOException {
            if (failCommit) {
                throw new IOException("disk full");
            }
            commits++;
            lastReport = report;
        }

        @Override
        public void prepareRetry() {
            prepareRetries++;
        }
    }

    private static final class StubCompactionManager extends AutoCompactionManager {
        private enum Mode { COMPACT, CLEAR_ONLY, FAIL }

        private StubHost host;
        private int calls;
        private Mode mode = Mode.COMPACT;
        private Runnable afterMutate = () -> { };

        private StubCompactionManager() {
            super(null);
        }

        @Override
        public Result forceCompact(List<LlmClient.Message> history, CompactionReason reason,
                                   TokenUsageRecorder usageRecorder) {
            calls++;
            if (mode == Mode.FAIL) {
                return new Result(false, Strategy.NONE, 0,
                        CompactionReport.failed(reason, "none", 500, 500, 3L,
                                "history summary failed: timeout"));
            }
            if (mode == Mode.CLEAR_ONLY) {
                host.history.subList(1, host.history.size()).clear();
                host.history.add(LlmClient.Message.user("[已清理旧工具结果]"));
                afterMutate.run();
                return new Result(false, Strategy.TOOL_RESULT_CLEARING, 1,
                        CompactionReport.failed(reason, "none", 500, 100, 3L, null));
            }
            host.history.subList(1, host.history.size()).clear();
            host.history.add(LlmClient.Message.user("[已压缩的历史对话摘要]\n摘要"));
            host.contextTokens = 500;
            return new Result(true, Strategy.FULL_SUMMARY, 0,
                    new CompactionReport(true, reason, "full_summary", 500, 50,
                            false, 1, "msg-1", "摘要", null, 5L, 0, null));
        }
    }
}
