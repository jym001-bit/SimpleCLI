package com.simplecli.tool;

import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.ai.runtime.CancellationToken;
import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.policy.PathGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pi 式两阶段调度的收口测试：整批准备先于任何执行，写段结果按原输入索引收集，
 * 准备后工作区变化时继续 fail closed。
 */
class ToolExecutionSchedulerTest {
    @AfterEach
    void clearProbes() {
        WriteCoordinator.fileCriticalEntryProbe = null;
        WriteCoordinator.fileCriticalExitProbe = null;
        WriteCoordinator.beforeFileReplaceProbe = null;
    }

    @Test
    void preparesWholeBatchBeforeAnyToolExecutes(@TempDir Path root) throws Exception {
        RecordingRegistry registry = new RecordingRegistry();
        registry.setProjectPath(root.toString());
        WriteCoordinator.fileCriticalEntryProbe =
                target -> registry.events.add("write-enter:" + target.getFileName());

        List<ToolExecutionResult> results = policy().execute(registry, List.of(
                write("a", "a.txt", "A"),
                write("b", "b.txt", "B"),
                new ToolInvocation("cmd", "execute_command", "{\"command\":\"echo barrier\"}"),
                write("c", "c.txt", "C")), exposure(registry));

        assertTrue(results.stream().allMatch(ToolExecutionResult::successful), results.toString());
        assertEquals(List.of("write_file", "write_file", "write_file"), registry.prepared);
        int lastPrepare = lastIndexOfPrefix(registry.events, "prepare:");
        int firstExecute = firstIndexOfPrefix(registry.events, "start:");
        assertTrue(lastPrepare >= 0 && firstExecute > lastPrepare,
                "整批写入必须在第一个工具开始执行前全部准备: " + registry.events);

        int commandStart = registry.events.indexOf("command-start");
        int aEnter = registry.events.indexOf("write-enter:a.txt");
        int bEnter = registry.events.indexOf("write-enter:b.txt");
        int cEnter = registry.events.indexOf("write-enter:c.txt");
        assertTrue(aEnter >= 0 && bEnter >= 0 && cEnter >= 0, registry.events.toString());
        assertTrue(commandStart > aEnter && commandStart > bEnter,
                "命令屏障必须等前面的写段结束: " + registry.events);
        assertTrue(cEnter > commandStart,
                "命令之后的写段必须在命令结束后再开始: " + registry.events);
    }

    @Test
    void returnsResultsInInputOrderWhenIndependentWriteFinishesFirst(@TempDir Path root) throws Exception {
        RecordingRegistry registry = new RecordingRegistry();
        registry.setProjectPath(root.toString());
        CountDownLatch bFinished = new CountDownLatch(1);
        List<String> completionOrder = new CopyOnWriteArrayList<>();
        WriteCoordinator.fileCriticalEntryProbe = target -> {
            if (target.getFileName().toString().equals("a.txt")) {
                try {
                    assertTrue(bFinished.await(5, TimeUnit.SECONDS), "独立文件 b 应先完成");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        WriteCoordinator.fileCriticalExitProbe = target -> {
            String name = target.getFileName().toString();
            completionOrder.add(name);
            if (name.equals("b.txt")) bFinished.countDown();
        };

        List<ToolExecutionResult> results = policy().execute(registry, List.of(
                write("a", "a.txt", "A"), write("b", "b.txt", "B")), exposure(registry));

        assertEquals(List.of("b.txt", "a.txt"), completionOrder, "b 先完成，a 后完成");
        assertEquals(List.of("a", "b"), results.stream().map(ToolExecutionResult::id).toList(),
                "返回结果仍按输入顺序");
        assertEquals(List.of("a", "b"), registry.observedIds, "策略观察结果也按输入顺序");
        assertEquals("A", Files.readString(root.resolve("a.txt")));
        assertEquals("B", Files.readString(root.resolve("b.txt")));
    }

    @Test
    void preparedWritesFailClosedWhenWorkspaceChangesBeforeExecution(@TempDir Path root) throws Exception {
        Path otherRoot = Files.createDirectory(root.resolve("other-workspace"));
        RecordingRegistry registry = new RecordingRegistry();
        registry.setProjectPath(root.toString());
        CountDownLatch changed = new CountDownLatch(1);
        WriteCoordinator.fileCriticalEntryProbe = target -> {
            String name = target.getFileName().toString();
            if (name.equals("a.txt")) {
                registry.setProjectPath(otherRoot.toString());
                changed.countDown();
            } else if (name.equals("b.txt")) {
                try {
                    changed.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        List<ToolExecutionResult> results = policy().execute(registry, List.of(
                write("a", "a.txt", "A"), write("b", "b.txt", "B")), exposure(registry));

        assertFalse(results.get(0).successful(), results.get(0).result());
        assertFalse(results.get(1).successful(), results.get(1).result());
        assertFalse(Files.exists(root.resolve("a.txt")));
        assertFalse(Files.exists(root.resolve("b.txt")));
        assertFalse(Files.exists(otherRoot.resolve("a.txt")));
        assertFalse(Files.exists(otherRoot.resolve("b.txt")));
    }

    @Test
    void batchLockWaitRespectsDeadlineWhenWorkspaceIsBusy(@TempDir Path root) throws Exception {
        Path realRoot = new PathGuard(root.toString()).getRootPath();
        ToolRegistry registry = new ToolRegistry(1, 1); // 写段预算 1 秒
        registry.setProjectPath(root.toString());
        CountDownLatch workspaceHeld = new CountDownLatch(1);
        CountDownLatch releaseWorkspace = new CountDownLatch(1);
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            Future<?> rollback = holder.submit(() -> {
                try {
                    WriteCoordinator.forRoot(realRoot).withWorkspaceLock(() -> {
                        workspaceHeld.countDown();
                        try {
                            releaseWorkspace.await(8, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return null;
                    });
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            });
            assertTrue(workspaceHeld.await(5, TimeUnit.SECONDS));
            long started = System.nanoTime();
            List<ToolExecutionResult> results = policy().execute(registry, List.of(
                    write("a", "a.txt", "A"), write("b", "b.txt", "B")), exposure(registry));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(results.stream().allMatch(ToolExecutionResult::timedOut), results.toString());
            assertTrue(elapsedMillis < 3_000, "等待回滚占用的工作区锁不能超过写段预算: " + elapsedMillis + "ms");
            assertFalse(Files.exists(root.resolve("a.txt")));
            assertFalse(Files.exists(root.resolve("b.txt")));
            releaseWorkspace.countDown();
            rollback.get(5, TimeUnit.SECONDS);
            assertTrue(registry.executeTools(List.of(write("next", "next.txt", "ok"))).get(0).successful());
        } finally {
            releaseWorkspace.countDown();
            holder.shutdownNow();
        }
    }

    @Test
    void cancellationAfterTempWritePreventsAtomicReplace(@TempDir Path root) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(root.toString());
        AtomicReference<CancellationToken> tokenRef = new AtomicReference<>();
        AtomicBoolean firstProbe = new AtomicBoolean(true);
        CountDownLatch cancelled = new CountDownLatch(1);
        WriteCoordinator.beforeFileReplaceProbe = target -> {
            if (firstProbe.compareAndSet(true, false)) {
                tokenRef.get().cancel();
                cancelled.countDown();
            } else {
                try {
                    assertTrue(cancelled.await(5, TimeUnit.SECONDS), "等待同批取消信号");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        ExecutorService runner = Executors.newSingleThreadExecutor();
        try {
            Future<List<ToolExecutionResult>> future = runner.submit(() -> {
                CancellationToken token = CancellationContext.startRun();
                tokenRef.set(token);
                try {
                    return policy().execute(registry, List.of(
                            write("a", "a.txt", "A"), write("b", "b.txt", "B")), exposure(registry));
                } finally {
                    CancellationContext.clear(token);
                }
            });
            List<ToolExecutionResult> results = future.get(10, TimeUnit.SECONDS);
            assertFalse(results.get(0).successful(), results.get(0).result());
            assertFalse(results.get(1).successful(), results.get(1).result());
            assertFalse(Files.exists(root.resolve("a.txt")), "取消后不得原子替换目标文件");
            assertFalse(Files.exists(root.resolve("b.txt")), "取消后不得原子替换目标文件");
            try (var files = Files.list(root)) {
                assertTrue(files.noneMatch(path -> path.getFileName().toString().contains(".simplecli-tmp-")),
                        "未替换的临时文件必须清理");
            }
        } finally {
            WriteCoordinator.beforeFileReplaceProbe = null;
            runner.shutdownNow();
        }
    }

    private static TurnToolPolicy policy() {
        return TurnToolPolicy.fromUserInput("在临时工作区中读写本地文件并执行本地命令");
    }

    private static TurnToolPolicy.ToolExposure exposure(ToolRegistry registry) {
        return policy().expose(registry.getToolDefinitions());
    }

    private static ToolInvocation write(String id, String path, String content) {
        return new ToolInvocation(id, "write_file",
                "{\"path\":\"" + path + "\",\"content\":\"" + content + "\"}");
    }

    private static int firstIndexOfPrefix(List<String> events, String prefix) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).startsWith(prefix)) return i;
        }
        return -1;
    }

    private static int lastIndexOfPrefix(List<String> events, String prefix) {
        for (int i = events.size() - 1; i >= 0; i--) {
            if (events.get(i).startsWith(prefix)) return i;
        }
        return -1;
    }

    /** 记录准备和实际执行事件；只对测试里的内置写操作声明无需审批。 */
    private static final class RecordingRegistry extends ToolRegistry {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> prepared = new CopyOnWriteArrayList<>();
        final List<String> observedIds = new CopyOnWriteArrayList<>();

        @Override
        protected boolean isDefinitelyApprovalFree(String toolName, String argumentsJson) {
            prepared.add(toolName);
            events.add("prepare:" + toolName + ":" + pathOf(argumentsJson));
            return "write_file".equals(toolName) || "edit_file".equals(toolName);
        }

        @Override
        public ToolOutput executeToolOutput(String name, String argumentsJson) {
            events.add("execute_command".equals(name)
                    ? "command-start"
                    : "start:" + name + ":" + pathOf(argumentsJson));
            return super.executeToolOutput(name, argumentsJson);
        }

        @Override
        public void onPolicyToolResults(List<ToolExecutionResult> results) {
            results.forEach(result -> observedIds.add(result.id()));
        }

        private static String pathOf(String json) {
            int marker = json.indexOf("\"path\":\"");
            if (marker < 0) return "";
            int start = marker + 8;
            int end = json.indexOf('"', start);
            return end < 0 ? json.substring(start) : json.substring(start, end);
        }
    }
}
