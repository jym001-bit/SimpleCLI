package com.simplecli.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.agent.ToolExecutionResult;
import com.simplecli.agent.ToolInvocation;
import com.simplecli.llm.LlmClient;
import com.simplecli.tool.ToolOutput;
import com.simplecli.mcp.protocol.McpToolDescriptor;
import com.simplecli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 ToolRegistry 的 MCP 工具注册 / 反注册 / 调用路由。
 *
 * 工具登记后使用调用时取到的登记项校验原始 JSON，验证通过就交给该项自己的执行器。
 */
class McpToolRegistrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void registersAndRoutesMcpToolToInvoker(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            McpToolDescriptor descriptor = sampleDescriptor();
            registry.registerMcpTool(descriptor, args -> "echo:" + args);

            assertTrue(registry.hasTool("mcp__demo__echo"));
            assertTrue(registry.getToolDefinitions().stream().anyMatch(t -> t.name().equals("mcp__demo__echo")));
            assertEquals("echo:{\"text\":\"hi\"}", registry.executeTool("mcp__demo__echo", "{\"text\":\"hi\"}"));
        });
    }

    @Test
    void structuredMcpOutputSurvivesBatchExecution(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            registry.registerMcpToolOutput(sampleDescriptor(), args -> new ToolOutput(
                    "screenshot",
                    List.of(LlmClient.ContentPart.imageBase64("aGVsbG8=", "image/png"))));

            List<ToolExecutionResult> results = registry.executeTools(List.of(
                    new ToolInvocation("call-1", "mcp__demo__echo", "{}")));

            assertEquals("screenshot", results.get(0).result());
            assertTrue(results.get(0).hasImageParts());
            assertEquals("image/png", results.get(0).imageParts().get(0).mimeType());
        });
    }

    @Test
    void unregisterRemovesMcpToolFromBothViews(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            McpToolDescriptor descriptor = sampleDescriptor();
            registry.registerMcpTool(descriptor, args -> "echo:" + args);
            registry.unregisterMcpTool("mcp__demo__echo");

            assertFalse(registry.hasTool("mcp__demo__echo"));
            assertTrue(registry.getToolDefinitions().stream().noneMatch(t -> t.name().equals("mcp__demo__echo")));
        });
    }

    @Test
    void invokerExceptionsAreReportedAsToolErrorWithoutCrashingRegistry(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            registry.registerMcpTool(sampleDescriptor(), args -> {
                throw new RuntimeException("upstream broke");
            });

            String result = registry.executeTool("mcp__demo__echo", "{}");
            assertTrue(result.contains("upstream broke"), "结果应包含 invoker 抛出的错误信息: " + result);
        });
    }

    @Test
    void registerMcpToolRejectsNullArgs(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            assertThrows(NullPointerException.class,
                    () -> registry.registerMcpTool(null, args -> "x"));
            assertThrows(NullPointerException.class,
                    () -> registry.registerMcpTool(sampleDescriptor(), null));
        });
    }

    @Test
    void replaceMcpToolsForServerAtomicallyReplacesOnlyThatServer(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            registry.registerMcpTool(sampleDescriptor("demo", "old"), args -> "old");
            registry.registerMcpTool(sampleDescriptor("other", "keep"), args -> "keep");

            registry.replaceMcpToolsForServer("demo",
                    List.of(sampleDescriptor("demo", "new")),
                    descriptor -> args -> "new:" + descriptor.name());

            assertFalse(registry.hasTool("mcp__demo__old"));
            assertTrue(registry.hasTool("mcp__demo__new"));
            assertTrue(registry.hasTool("mcp__other__keep"));
            assertEquals("new:new", registry.executeTool("mcp__demo__new", "{}"));
        });
    }

    @Test
    void readersSeeOneCompleteGenerationDuringServerRefresh(@TempDir Path tempDir) throws Exception {
        withAuditDir(tempDir, () -> {
            ToolRegistry registry = new ToolRegistry();
            McpToolDescriptor old = sampleDescriptor();
            McpToolDescriptor replacement = new McpToolDescriptor(old.serverName(), old.name(), old.namespacedName(),
                    "Updated echo", old.inputSchema(), MAPPER.readTree("""
                    {"type":"object","required":["text"],"properties":{"text":{"type":"integer"}}}
                    """));
            registry.registerMcpTool(old, args -> "old");
            registry.registerMcpTool(sampleDescriptor("demo", "retired"), args -> "retired");
            var added = sampleDescriptor("demo", "added");
            CountDownLatch preparing = new CountDownLatch(1);
            CountDownLatch finish = new CountDownLatch(1);
            var worker = Executors.newSingleThreadExecutor();
            try {
                var refresh = worker.submit(() -> registry.replaceMcpToolOutputsForServer("demo",
                        List.of(replacement, added), descriptor -> {
                            if (descriptor == added) {
                                preparing.countDown();
                                try {
                                    assertTrue(finish.await(5, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(e);
                                }
                            }
                            return args -> ToolOutput.text("new:" + descriptor.name());
                        }));
                assertTrue(preparing.await(5, TimeUnit.SECONDS));
                assertEquals("old", registry.executeTool(old.namespacedName(), "{\"text\":\"before\"}"));
                assertEquals(List.of("mcp__demo__echo", "mcp__demo__retired"), serverToolNames(registry));

                finish.countDown();
                refresh.get(5, TimeUnit.SECONDS);
                assertEquals(List.of("mcp__demo__added", "mcp__demo__echo"), serverToolNames(registry));
                assertFalse(registry.executeToolOutput(old.namespacedName(), "{\"text\":\"before\"}").successful());
                assertEquals("new:echo", registry.executeTool(old.namespacedName(), "{\"text\":7}"));
                assertEquals(old.inputSchema(), registry.getToolDefinitions().stream()
                        .filter(tool -> tool.name().equals(old.namespacedName())).findFirst().orElseThrow().parameters());
            } finally {
                finish.countDown();
                worker.shutdownNow();
                assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
            }
        });
    }

    private static List<String> serverToolNames(ToolRegistry registry) {
        return registry.getToolDefinitions().stream().map(LlmClient.Tool::name)
                .filter(name -> name.startsWith("mcp__demo__")).toList();
    }

    private static McpToolDescriptor sampleDescriptor() throws Exception {
        return sampleDescriptor("demo", "echo");
    }

    private static McpToolDescriptor sampleDescriptor(String server, String name) throws Exception {
        return new McpToolDescriptor(
                server,
                name,
                "mcp__" + server + "__" + name,
                "Echo input",
                MAPPER.readTree("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}")
        );
    }

    private static void withAuditDir(Path tempDir, ThrowingRunnable body) throws Exception {
        String previous = System.getProperty("simplecli.audit.dir");
        System.setProperty("simplecli.audit.dir", tempDir.resolve("audit").toString());
        try {
            body.run();
        } finally {
            if (previous == null) {
                System.clearProperty("simplecli.audit.dir");
            } else {
                System.setProperty("simplecli.audit.dir", previous);
            }
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
