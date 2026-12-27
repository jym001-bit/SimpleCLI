package com.simplecli.eval.benchmark;

import java.nio.file.Path;

/** Benchmark option/path parsing helpers shared by coordinator, worker and verifier gates. */
public final class BenchmarkPaths {
    private BenchmarkPaths() {
    }

    /**
     * 路径必须是“有根”的绝对写法：有根（root != null）就排除了相对路径，这是各道
     * 校验真正要拦的东西。Windows 上 {@link Path#isAbsolute()} 还要求带盘符，
     * 会让 POSIX 风格的 /usr/local/bin/docker 这类无歧义路径被误拒；这里统一按
     * “有根即视为绝对”判定，Windows 相对路径与 Linux 相对路径仍然都被拒绝。
     */
    public static boolean isRootedAbsolute(Path path) {
        return path != null && path.getRoot() != null;
    }

    /** 路径必须与自身 normalize 相等（没有 .. / . 段）。 */
    public static boolean isNormalized(Path path) {
        return path.normalize().equals(path);
    }
}
