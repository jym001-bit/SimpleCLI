package com.simplecli.eval.benchmark;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 测试专用的套件目录定位。
 *
 * <p>聚合工程改造后 surefire 的工作目录是模块目录（simple-coding-agent），而套件数据
 * benchmarks/simplecli-native-agentbench-v0.1 仍然放在仓库根；这里从当前工作目录向上找，
 * 从仓库根、模块目录或 IDE 里启动测试都能定位到同一份套件。找不到时退回旧的相对路径，
 * 让失败信息仍然指向启动时的工作目录，便于排查。</p>
 */
final class SuitePaths {
    private static final String SUITE_DIR = "benchmarks/simplecli-native-agentbench-v0.1";

    private SuitePaths() {
    }

    static Path suiteDir() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4 && dir != null; i++, dir = dir.getParent()) {
            Path candidate = dir.resolve(SUITE_DIR);
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return Path.of(SUITE_DIR).toAbsolutePath();
    }
}
