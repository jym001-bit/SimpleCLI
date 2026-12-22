package com.simplecli.tool;

import com.simplecli.policy.PathGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 写段依赖规划：按输入顺序登记，每个资源记住最后一次写入，独立资源不建立依赖。
 * 对应 Pi file-mutation-queue 的注册顺序语义，不涉及执行和加锁。
 */
class DependencyPlannerTest {
    @TempDir
    Path root;

    @Test
    void disjointResourcesHaveNoPredecessors() {
        assertEquals(List.of(List.of(), List.of(), List.of()), plan("a.txt", "b.txt", "c.txt"));
    }

    @Test
    void sameResourceChainsToThePreviousWriteOnly() {
        assertEquals(List.of(List.of(), List.of(0), List.of(1)), plan("a.txt", "a.txt", "a.txt"));
    }

    @Test
    void ancestorAndDescendantResourcesWaitConservatively() {
        // 2 与 1 是同目录下的兄弟，不互相等待；3 与 0（祖先）和 1（同文件）冲突。
        assertEquals(
                List.of(List.of(), List.of(0), List.of(0), List.of(0, 1)),
                plan("node", "node/child.txt", "node/other.txt", "node/child.txt"));
    }

    @Test
    void siblingsAndStringPrefixLookalikesAreIndependent() {
        assertEquals(
                List.of(List.of(), List.of(), List.of(), List.of()),
                plan("dir/a.txt", "dir/b.txt", "dir-other.txt", "node-other.txt"));
    }

    @Test
    void registrationOrderMatchesEarlierTasksPerResource() {
        // 类似 Pi withFileMutationQueues 测试：a、b、a 之后，c 独立，b 只等最后一次 b（下标 1）。
        assertEquals(
                List.of(List.of(), List.of(), List.of(0), List.of(), List.of(1)),
                plan("a", "b", "a", "c", "b"));
    }

    private List<List<Integer>> plan(String... paths) {
        PathGuard guard = new PathGuard(root.toString());
        List<ToolAccessResolver.WriteTarget> targets = java.util.Arrays.stream(paths)
                .map(path -> {
                    Path resolved = root.resolve(path).toAbsolutePath().normalize();
                    return new ToolAccessResolver.WriteTarget(
                            resolved, WriteCoordinator.normalizedLockKey(resolved), guard);
                })
                .toList();
        return DependencyPlanner.plan(targets);
    }
}
