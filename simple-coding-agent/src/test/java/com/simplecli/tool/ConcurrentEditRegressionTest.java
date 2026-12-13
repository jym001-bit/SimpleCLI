package com.simplecli.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1 回归：Plan 并行子任务 / Team worker 同时编辑同一文件时的读-改-写竞态。
 * 修复前 ToolRegistry.editFile 先读全文、本地匹配、再整文件写回，两个并行写入者
 * 各自基于同一份原文，后写者覆盖先写者的修改。修复后同一工作区共用写入协调器，
 * 锁内重新读取，不同位置的修改都保留，同一位置冲突只有一方成功并明确报告冲突。
 */
class ConcurrentEditRegressionTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String MARKER_A = "ALPHA_MARKER_X7Q";
    private static final String MARKER_B = "OMEGA_MARKER_Z3W";

    private static String buildContent() {
        StringBuilder sb = new StringBuilder();
        sb.append("# concurrent edit fixture\n");
        for (int i = 1; i <= 20; i++) {
            sb.append("filler line ").append(i).append(" for read-modify-write window\n");
        }
        sb.append(MARKER_A).append(" = 1\n");
        for (int i = 21; i <= 380; i++) {
            sb.append("filler line ").append(i).append(" for read-modify-write window\n");
        }
        sb.append(MARKER_B).append(" = 2\n");
        for (int i = 381; i <= 400; i++) {
            sb.append("filler line ").append(i).append(" for read-modify-write window\n");
        }
        return sb.toString();
    }

    private static ToolOutput edit(ToolRegistry registry, Path file, String oldText, String newText) {
        try {
            return registry.executeToolOutput("edit_file", MAPPER.writeValueAsString(Map.of(
                    "path", file.toString(), "old_text", oldText, "new_text", newText)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 两个写入者编辑同一文件的不同位置，两处修改必须都保留。 */
    @Test
    void concurrentEditsToDistinctPositionsAreBothPreserved(@TempDir Path tempDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        for (int round = 0; round < 12; round++) {
            Path file = tempDir.resolve("race-" + round + ".md");
            Files.writeString(file, buildContent(), StandardCharsets.UTF_8);
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<ToolOutput> results = new CopyOnWriteArrayList<>();
            Thread first = new Thread(() -> {
                await(barrier);
                results.add(edit(registry, file, MARKER_A, MARKER_A + "_DONE"));
            }, "concurrent-edit-a");
            Thread second = new Thread(() -> {
                await(barrier);
                results.add(edit(registry, file, MARKER_B, MARKER_B + "_DONE"));
            }, "concurrent-edit-b");
            first.start();
            second.start();
            first.join(10_000);
            second.join(10_000);

            String finalContent = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(results.size() == 2 && results.get(0).successful() && results.get(1).successful(),
                    "round " + round + ": 两处编辑都应成功");
            assertTrue(finalContent.contains(MARKER_A + "_DONE"),
                    "round " + round + ": 第一处修改被并发覆盖丢失");
            assertTrue(finalContent.contains(MARKER_B + "_DONE"),
                    "round " + round + ": 第二处修改被并发覆盖丢失");
            assertFalse(finalContent.contains(MARKER_A + " ="), "round " + round + ": 原文残留");
            assertFalse(finalContent.contains(MARKER_B + " ="), "round " + round + ": 原文残留");
        }
    }

    /** 两个写入者编辑同一位置，只允许一方成功，另一方必须明确报告冲突。 */
    @Test
    void samePositionConcurrentEditReportsConflictForExactlyOneLoser(@TempDir Path tempDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        for (int round = 0; round < 12; round++) {
            Path file = tempDir.resolve("conflict-" + round + ".md");
            Files.writeString(file, buildContent(), StandardCharsets.UTF_8);
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<ToolOutput> results = new CopyOnWriteArrayList<>();
            Thread first = new Thread(() -> {
                await(barrier);
                results.add(edit(registry, file, MARKER_A, MARKER_A + "_FIRST"));
            }, "concurrent-edit-a");
            Thread second = new Thread(() -> {
                await(barrier);
                results.add(edit(registry, file, MARKER_A, MARKER_A + "_SECOND"));
            }, "concurrent-edit-b");
            first.start();
            second.start();
            first.join(10_000);
            second.join(10_000);

            long winners = results.stream().filter(ToolOutput::successful).count();
            assertEquals(1, winners, "round " + round + ": 同一处并发冲突只允许一方成功");
            String finalContent = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(finalContent.contains(MARKER_A + "_FIRST") || finalContent.contains(MARKER_A + "_SECOND"),
                    "round " + round + ": 胜者的修改应保留");
            assertFalse(finalContent.contains(MARKER_A + " ="), "round " + round + ": 原文残留");
            ToolOutput loser = results.stream().filter(r -> !r.successful()).findFirst().orElseThrow();
            assertTrue(loser.text().contains("并发修改"),
                    "round " + round + ": 失败方应明确报告并发冲突，实际: " + loser.text());
        }
    }

    /** Windows 大小写不同的路径写法必须命中同一个锁，两处修改都保留。 */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsCaseVariantsShareOneLock(@TempDir Path tempDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        for (int round = 0; round < 12; round++) {
            final int r = round;
            Path file = tempDir.resolve("CaseFile-" + round + ".txt");
            Files.writeString(file, buildContent(), StandardCharsets.UTF_8);
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<ToolOutput> results = new CopyOnWriteArrayList<>();
            Thread first = new Thread(() -> {
                await(barrier);
                results.add(edit(registry, file, MARKER_A, MARKER_A + "_DONE"));
            }, "concurrent-edit-a");
            Thread second = new Thread(() -> {
                await(barrier);
                results.add(edit(registry, tempDir.resolve("CASEFILE-" + r + ".txt"),
                        MARKER_B, MARKER_B + "_DONE"));
            }, "concurrent-edit-b");
            first.start();
            second.start();
            first.join(10_000);
            second.join(10_000);

            String finalContent = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(results.size() == 2 && results.get(0).successful() && results.get(1).successful(),
                    "round " + round + ": 两处编辑都应成功");
            assertTrue(finalContent.contains(MARKER_A + "_DONE"),
                    "round " + round + ": 大小写不同的同一路径，第一处修改丢失");
            assertTrue(finalContent.contains(MARKER_B + "_DONE"),
                    "round " + round + ": 大小写不同的同一路径，第二处修改丢失");
        }
    }

    /**
     * write_file 整文件重写与 edit_file 并发时，串行化后结果必须是两种合法终态之一，
     * 不得出现撕裂内容。（守卫用例：锁定修复后的行为）
     */
    @Test
    void concurrentWriteFileAndEditProduceAWholeValidState(@TempDir Path tempDir) throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        for (int round = 0; round < 8; round++) {
            Path file = tempDir.resolve("mixed-" + round + ".md");
            Files.writeString(file, buildContent(), StandardCharsets.UTF_8);
            String rewritten = buildContent().replace("filler line 200", "rewritten line 200");
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<ToolOutput> results = new CopyOnWriteArrayList<>();
            Thread writer = new Thread(() -> {
                await(barrier);
                try {
                    results.add(registry.executeToolOutput("write_file", MAPPER.writeValueAsString(Map.of(
                            "path", file.toString(), "content", rewritten))));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, "concurrent-write");
            Thread editor = new Thread(() -> {
                await(barrier);
                results.add(edit(registry, file, MARKER_A, MARKER_A + "_DONE"));
            }, "concurrent-edit");
            writer.start();
            editor.start();
            writer.join(10_000);
            editor.join(10_000);

            assertEquals(2, results.size());
            String finalContent = Files.readString(file, StandardCharsets.UTF_8);
            String editOnRewrite = rewritten.replace(MARKER_A, MARKER_A + "_DONE");
            assertTrue(finalContent.equals(rewritten) || finalContent.equals(editOnRewrite),
                    "round " + round + ": 出现了撕裂或非法中间态");
        }
    }

    @Test
    void differentFilesInOneWorkspaceWaitForTheSharedProcessLock(@TempDir Path tempDir) throws Exception {
        ToolRegistry first = new ToolRegistry();
        ToolRegistry second = new ToolRegistry();
        first.setProjectPath(tempDir.toString());
        second.setProjectPath(tempDir.toString());
        CountDownLatch holdingWriteLock = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        first.setWriteFileObserver((path, diff) -> {
            holdingWriteLock.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var left = executor.submit(() -> first.executeToolOutput("write_file", "{\"path\":\"a.txt\",\"content\":\"A\"}"));
            assertTrue(holdingWriteLock.await(5, TimeUnit.SECONDS));
            var right = executor.submit(() -> {
                secondStarted.countDown();
                return second.executeToolOutput("write_file", "{\"path\":\"b.txt\",\"content\":\"B\"}");
            });
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> right.get(250, TimeUnit.MILLISECONDS),
                    "a second file in the same workspace must wait rather than fail to acquire the JVM-overlapping lock");
            release.countDown();
            assertTrue(left.get(5, TimeUnit.SECONDS).successful());
            ToolOutput secondResult = right.get(5, TimeUnit.SECONDS);
            assertTrue(secondResult.successful(), secondResult.text());
            assertEquals("A", Files.readString(tempDir.resolve("a.txt")));
            assertEquals("B", Files.readString(tempDir.resolve("b.txt")));
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    /** 成功编辑后目录中不得残留任何临时文件。 */
    @Test
    void successfulEditLeavesNoTemporaryArtifacts(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("clean.txt");
        Files.writeString(file, buildContent(), StandardCharsets.UTF_8);
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        ToolOutput result = edit(registry, file, MARKER_A, MARKER_A + "_DONE");
        assertTrue(result.successful(), result.text());
        assertEquals(List.of(), listTempArtifacts(tempDir), "编辑后残留了临时文件");
    }

    /** 写入失败（只读目标）时也不得残留临时文件。 */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void failedEditLeavesNoTemporaryArtifacts(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("readonly.txt");
        Files.writeString(file, buildContent(), StandardCharsets.UTF_8);
        DosFileAttributeView view = Files.getFileAttributeView(file, DosFileAttributeView.class);
        if (view == null) {
            return; // 文件系统不支持只读属性时跳过
        }
        view.setReadOnly(true);
        try {
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(tempDir.toString());
            ToolOutput result = edit(registry, file, MARKER_A, MARKER_A + "_DONE");
            assertFalse(result.successful(), "只读目标的编辑应失败");
            assertEquals(List.of(), listTempArtifacts(tempDir), "失败编辑后残留了临时文件");
        } finally {
            view.setReadOnly(false);
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> listTempArtifacts(Path dir) throws Exception {
        List<String> found = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*simplecli-tmp*")) {
            stream.forEach(p -> found.add(p.getFileName().toString()));
        }
        return found;
    }
}
