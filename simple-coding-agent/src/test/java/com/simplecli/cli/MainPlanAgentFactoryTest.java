package com.simplecli.cli;

import com.simplecli.agent.Agent;
import com.simplecli.agent.AgentOrchestrator;
import com.simplecli.agent.PlanExecuteAgent;
import com.simplecli.history.ConversationLedger;
import com.simplecli.llm.GLMClient;
import com.simplecli.llm.LlmClient;
import com.simplecli.memory.MemoryManager;
import com.simplecli.runtime.ModeAgents;
import com.simplecli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Plan / Team 的实际生产构造路径是 {@link ModeAgents}：交互式 CLI 与全屏 TUI 的入口
 * 都经它装配。这里断言依赖取自当前 ReAct 会话、入口的审阅回调原样保留、构造过程不向
 * 任何输出流写内容（模式提示由入口自己打印）。
 */
class MainPlanAgentFactoryTest {

    @Test
    void planModeReusesReactToolRegistryMemoryManagerAndLedger(@TempDir Path tempDir)
            throws Exception {
        LlmClient llmClient = new GLMClient("test-key");
        ToolRegistry sharedToolRegistry = new ToolRegistry();
        Agent reactAgent = new Agent(llmClient, sharedToolRegistry);
        ConversationLedger ledger =
                ConversationLedger.open(tempDir.resolve("history"), "shared-session");
        reactAgent.setConversationLedger(ledger);
        MemoryManager sharedMemoryManager = reactAgent.getMemoryManager();
        PlanExecuteAgent.PlanReviewHandler entryReviewHandler =
                (goal, plan) -> PlanExecuteAgent.PlanReviewDecision.cancel();

        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        PlanExecuteAgent planAgent = ModeAgents.planAgent(
                llmClient,
                reactAgent,
                entryReviewHandler,
                new PrintStream(sink, true, StandardCharsets.UTF_8));

        assertSame(sharedToolRegistry, readField(planAgent, "toolRegistry"));
        assertSame(sharedMemoryManager, readField(planAgent, "memoryManager"));
        assertSame(ledger, readField(planAgent, "conversationLedger"));
        assertSame(ledger, readField(readField(planAgent, "planner"), "conversationLedger"));
        assertSame(entryReviewHandler, readField(planAgent, "reviewHandler"));
        assertEquals(0, sink.size(), "构造本身不应产生输出，模式提示由入口打印");
    }

    @Test
    void teamModeReusesReactToolRegistryMemoryManagerAndLedger(@TempDir Path tempDir)
            throws Exception {
        LlmClient llmClient = new GLMClient("test-key");
        ToolRegistry sharedToolRegistry = new ToolRegistry();
        Agent reactAgent = new Agent(llmClient, sharedToolRegistry);
        ConversationLedger ledger =
                ConversationLedger.open(tempDir.resolve("history"), "shared-session");
        reactAgent.setConversationLedger(ledger);
        MemoryManager sharedMemoryManager = reactAgent.getMemoryManager();

        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        AgentOrchestrator orchestrator = ModeAgents.teamAgent(
                llmClient, reactAgent, new PrintStream(sink, true, StandardCharsets.UTF_8));

        assertSame(sharedToolRegistry, readField(orchestrator, "toolRegistry"));
        assertSame(sharedMemoryManager, readField(orchestrator, "memoryManager"));
        assertSame(ledger, readField(orchestrator, "conversationLedger"));
        assertEquals(0, sink.size(), "构造本身不应产生输出，模式提示由入口打印");
    }

    private static Object readField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(target);
    }
}
