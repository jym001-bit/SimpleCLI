package com.simplecli.tool;

import com.simplecli.core.ToolExecutionResult;
import com.simplecli.core.ToolInvocation;
import com.simplecli.policy.PathGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 第二 JVM 真正竞争工作区 write.lock，不能用同一 JVM 的线程模拟跨进程互斥。 */
class WriteBatchProcessLockTest {
    @AfterEach
    void clearProbe() {
        WriteCoordinator.fileCriticalEntryProbe = null;
    }

    @Test
    void secondJvmCannotAcquireLockUntilRealWriteSegmentExits(@TempDir Path tempDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        WriteCoordinator.fileCriticalEntryProbe = target -> {
            if (target.getFileName().toString().equals("a.txt")) {
                firstEntered.countDown();
                try { release.await(8, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        };
        ExecutorService runner = Executors.newFixedThreadPool(2);
        Process child = null;
        try {
            Future<List<ToolExecutionResult>> batch = runner.submit(() -> {
                TurnToolPolicy policy = TurnToolPolicy.fromUserInput("写入临时工作区的两个文件");
                List<ToolInvocation> calls = List.of(
                        WriteBatchConcurrencyTest.invocation("a", "write_file", "a.txt", "A"),
                        WriteBatchConcurrencyTest.invocation("b", "write_file", "b.txt", "B"));
                return policy.execute(registry, calls, policy.expose(registry.getToolDefinitions()));
            });
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "第一个文件已在真实临界区内");
            Path lockFile = tempDir.resolve(".simplecli/write.lock");
            assertTrue(Files.isRegularFile(lockFile), "协调线程已获取跨进程锁文件");
            String classpath = System.getProperty("surefire.test.class.path",
                    System.getProperty("java.class.path"));
            child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", classpath, LockChild.class.getName(), lockFile.toString())
                    .redirectErrorStream(true).start();
            Process liveChild = child;
            Future<String> firstLine = runner.submit(() -> readLine(liveChild));
            assertEquals("BLOCKED", firstLine.get(5, TimeUnit.SECONDS),
                    "第二 JVM 必须确认当前 write.lock 不可获取");
            release.countDown();
            assertTrue(batch.get(10, TimeUnit.SECONDS).stream().allMatch(ToolExecutionResult::successful));
            Future<String> nextLine = runner.submit(() -> readLine(liveChild));
            assertEquals("ACQUIRED", nextLine.get(5, TimeUnit.SECONDS),
                    "批次与所有工作线程退出后第二 JVM 必须获得同一锁");
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
        } finally {
            release.countDown();
            if (child != null && child.isAlive()) child.destroyForcibly();
            runner.shutdownNow();
        }
    }

    @Test
    void batchLockWaitTimesOutWhenAnotherJvmHoldsWriteLock(@TempDir Path tempDir) throws Exception {
        Path realRoot = new PathGuard(tempDir.toString()).getRootPath();
        Path lockFile = realRoot.resolve(".simplecli").resolve("write.lock");
        Files.createDirectories(lockFile.getParent());
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        Process holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, LockHolder.class.getName(), lockFile.toString())
                .redirectErrorStream(true).start();
        try {
            BufferedReader output = new BufferedReader(new InputStreamReader(holder.getInputStream()));
            assertEquals("HELD", output.readLine(), "第二个 JVM 必须先真正持有跨进程锁");
            ToolRegistry registry = new ToolRegistry(1, 1); // 写段预算 1 秒
            registry.setProjectPath(tempDir.toString());
            TurnToolPolicy policy = TurnToolPolicy.fromUserInput("写入临时工作区的两个文件");
            List<ToolInvocation> calls = List.of(
                    WriteBatchConcurrencyTest.invocation("a", "write_file", "a.txt", "A"),
                    WriteBatchConcurrencyTest.invocation("b", "write_file", "b.txt", "B"));
            long started = System.nanoTime();
            List<ToolExecutionResult> results = policy.execute(registry, calls,
                    policy.expose(registry.getToolDefinitions()));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(results.stream().allMatch(ToolExecutionResult::timedOut), results.toString());
            assertTrue(elapsedMillis < 3_000, "跨进程锁等待不能超过写段预算: " + elapsedMillis + "ms");
            assertFalse(Files.exists(tempDir.resolve("a.txt")));
            assertFalse(Files.exists(tempDir.resolve("b.txt")));
            holder.getOutputStream().close();
            assertTrue(holder.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, holder.exitValue());
            assertTrue(registry.executeTools(calls.subList(0, 1)).get(0).successful(),
                    "持锁进程退出后下一批应能正常写入");
            assertEquals("A", Files.readString(tempDir.resolve("a.txt")));
        } finally {
            if (holder.isAlive()) holder.destroyForcibly();
        }
    }

    private static String readLine(Process child) throws IOException {
        // 同一条进程 stdout 流由两次顺序读取使用；不会关闭流直到子进程已退出。
        return new BufferedReader(new InputStreamReader(child.getInputStream())).readLine();
    }

    /** 独立 JVM 持有跨进程写入锁，直到父进程关闭标准输入。 */
    public static final class LockHolder {
        public static void main(String[] args) throws Exception {
            try (FileChannel channel = FileChannel.open(Path.of(args[0]),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock held = channel.lock()) {
                System.out.println("HELD");
                System.out.flush();
                new BufferedReader(new InputStreamReader(System.in)).readLine();
            }
        }
    }

    /** 独立 JVM 的一次性测试程序，先 tryLock 验证正在占用，再 lock 等待释放。 */
    public static final class LockChild {
        public static void main(String[] args) throws Exception {
            Path lockFile = Path.of(args[0]);
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
                 FileLock attempt = channel.tryLock()) {
                if (attempt != null) {
                    System.out.println("ACQUIRED_EARLY");
                    System.out.flush();
                    return;
                }
            }
            System.out.println("BLOCKED");
            System.out.flush();
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
                 FileLock acquired = channel.lock()) {
                System.out.println("ACQUIRED");
                System.out.flush();
            }
        }
    }
}
