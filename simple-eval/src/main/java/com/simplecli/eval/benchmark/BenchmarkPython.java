package com.simplecli.eval.benchmark;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 跨平台解析 Python 3 启动器。
 *
 * <p>评测的校验器和 fixture 脚本统一用 {@code python3} 作为命令名（Linux/macOS 的惯例）。
 * Windows 官方安装只提供 {@code python.exe} 和 {@code py} 启动器，没有 {@code python3}，
 * 直接执行会报 CreateProcess error=2。这里在进程启动的统一入口
 * （{@link BenchmarkSubprocess#run}）把 argv 里的 {@code python3} 替换为本机可用的等价启动器；
 * 找不到时保留原样，让下游仍收到明确的“命令不存在”失败，而不是静默换成别的解释器。</p>
 */
public final class BenchmarkPython {
    private static volatile List<String> resolvedPrefix;

    private BenchmarkPython() {
    }

    /** Returns the argv prefix that replaces a literal "python3" on this machine. */
    public static List<String> prefix() {
        List<String> cached = resolvedPrefix;
        if (cached == null) {
            cached = resolve();
            resolvedPrefix = cached;
        }
        return cached;
    }

    /** Rewrites the first element of {@code command} when it is the literal "python3". */
    public static void rewriteCommand(List<String> command) {
        if (command != null && !command.isEmpty() && "python3".equals(command.get(0))) {
            List<String> prefix = prefix();
            command.set(0, prefix.get(0));
            if (prefix.size() > 1) {
                command.add(1, prefix.get(1));
            }
        }
    }

    private static List<String> resolve() {
        if (!isWindows()) {
            return List.of("python3");
        }
        for (String name : List.of("python.exe", "py.exe")) {
            Path found = findOnPath(name);
            if (found != null) {
                return found.getFileName().toString().equalsIgnoreCase("py.exe")
                        ? List.of(found.toString(), "-3")
                        : List.of(found.toString());
            }
        }
        // Keep the historical command so the failure mode stays a clear "cannot run python3".
        return List.of("python3");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("windows");
    }

    private static Path findOnPath(String executable) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return null;
        }
        for (String directory : path.split(File.pathSeparator)) {
            if (directory.isBlank()) {
                continue;
            }
            Path candidate = Path.of(directory.trim()).resolve(executable);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }
}
