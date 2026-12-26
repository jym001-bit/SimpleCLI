package com.simplecli.tool;

import com.simplecli.policy.PathGuard;
import com.simplecli.policy.PolicyException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.simplecli.tool.ToolArguments.parseInt;

/** 项目文件的读写和精确替换。写入和回滚共用同一个工作区协调器。 */
final class FileTools {
    private static final int MAX_READ_FILE_LINES = 2_000;
    // write_file / edit_file 单次写入字节数上限。LLM 想塞超大内容时通常是误生成（重复粘贴 / hallucinate 大段日志），
    // 5MB 对常规代码生成 / 文档撰写完全够用，超过即拒，避免磁盘灌满与误覆盖。
    private static final int MAX_WRITE_FILE_BYTES = 5 * 1024 * 1024;

    private final Supplier<PathGuard> pathGuard;
    private final AfterWrite afterWrite;

    FileTools(Supplier<PathGuard> pathGuard, AfterWrite afterWrite) {
        this.pathGuard = pathGuard;
        this.afterWrite = afterWrite;
    }

    String read(Map<String, String> args) {
        Path safe = pathGuard.get().resolveSafe(args.get("path"));
        try {
            return readResolvedFile(safe, args);
        } catch (Exception e) {
            return "读取文件失败: " + e.getMessage();
        }
    }

    String write(Map<String, String> args) {
        String path = args.get("path");
        String content = args.get("content") == null ? "" : args.get("content");
        int contentBytes = content.getBytes(StandardCharsets.UTF_8).length;
        if (contentBytes > MAX_WRITE_FILE_BYTES) {
            throw new PolicyException("写入内容 " + contentBytes + " 字节超过 "
                    + (MAX_WRITE_FILE_BYTES / 1024 / 1024) + "MB 上限");
        }
        PathGuard guard = pathGuard.get();
        Path safe = guard.resolveSafe(path);
        try {
            // 写入协调：与 edit_file / revert_turn 串行化，锁内读取前文并原子替换
            WriteCoordinator coordinator = WriteCoordinator.forRoot(guard.getRootPath());
            return coordinator.withFileLock(safe, () -> {
                String before = null;
                try {
                    if (Files.exists(safe) && Files.isRegularFile(safe)) {
                        before = Files.readString(safe);
                    }
                } catch (Exception ignored) {
                    // 二进制 / 大文件 / 编码错读不出来时，前文当 null 处理（diff 退化为长度提示）
                }
                coordinator.checkBeforeBatchMutation();
                coordinator.recheckBatchPath(guard, path, safe);
                Path parent = safe.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                coordinator.checkBeforeBatchMutation();
                coordinator.recheckBatchPath(guard, path, safe);
                coordinator.writeAtomically(safe, content, StandardCharsets.UTF_8,
                        new int[][]{{0, content.length()}},
                        () -> coordinator.recheckBatchPath(guard, path, safe));
                String capturedBefore = before;
                coordinator.publishAfterWrite(() -> afterWrite.accept(path, safe, capturedBefore, content));
                return "文件已写入: " + path;
            });
        } catch (Exception e) {
            return "写入文件失败: " + e.getMessage();
        }
    }

    String edit(Map<String, String> args) {
        String path = args.get("path");
        String oldText = args.get("old_text");
        String newText = args.get("new_text");
        boolean replaceAll = Boolean.parseBoolean(args.get("replace_all"));
        if (oldText == null || oldText.isEmpty() || newText == null) {
            throw new IllegalArgumentException("old_text 必须非空，new_text 必须提供");
        }
        PathGuard guard = pathGuard.get();
        Path safe = guard.resolveSafe(path);
        if (!Files.isRegularFile(safe)) {
            throw new IllegalArgumentException("目标不是已有的普通文件: " + path);
        }
        WriteCoordinator coordinator = WriteCoordinator.forRoot(guard.getRootPath());
        long versionBeforeLock = coordinator.currentVersion(safe);
        try {
            // 写入协调：锁内重新读取再匹配写回，并行批次编辑同一文件不会互相覆盖
            return coordinator.withFileLock(safe, () -> {
                String before = Files.readString(safe, StandardCharsets.UTF_8);
                TextEditMatcher.Result edit;
                try {
                    edit = TextEditMatcher.apply(before, oldText, newText, replaceAll, path);
                } catch (IllegalArgumentException matchFailure) {
                    if (coordinator.currentVersion(safe) != versionBeforeLock) {
                        throw new IllegalArgumentException(
                                "编辑冲突: 文件在本次编辑期间已被并发修改，请重新 read_file 后重试。原错误: "
                                        + matchFailure.getMessage(), matchFailure);
                    }
                    throw matchFailure;
                }
                // 匹配命中的区段刚被并发写入改过（例如对方把同一处改成了包含 old_text 的新文本，
                // 字面匹配仍能命中）：按同一处冲突处理，只有先拿到锁的一方成功
                if (coordinator.conflictsWithConcurrentWrite(safe, versionBeforeLock, edit.matchSpans(), before)) {
                    throw new IllegalArgumentException(
                            "编辑冲突: 目标位置刚被并发修改，请重新 read_file 后再编辑: " + path);
                }
                String after = edit.content();
                if (after.equals(before)) {
                    throw new IllegalArgumentException("替换前后内容相同，文件未修改: " + path);
                }
                int contentBytes = after.getBytes(StandardCharsets.UTF_8).length;
                if (contentBytes > MAX_WRITE_FILE_BYTES) {
                    throw new PolicyException("编辑后文件 " + contentBytes + " 字节超过 "
                            + (MAX_WRITE_FILE_BYTES / 1024 / 1024) + "MB 上限");
                }
                coordinator.checkBeforeBatchMutation();
                coordinator.recheckBatchPath(guard, path, safe);
                coordinator.writeAtomically(safe, after, StandardCharsets.UTF_8, edit.replacementSpans(),
                        () -> coordinator.recheckBatchPath(guard, path, safe));
                coordinator.publishAfterWrite(() -> afterWrite.accept(path, safe, before, after));
                return replaceAll ? "文件已编辑: " + path + "（替换 " + edit.replacements() + " 处）" : "文件已编辑: " + path;
            });
        } catch (IOException e) {
            throw new IllegalStateException("编辑文件失败: " + e.getMessage(), e);
        }
    }

    static String readResolvedFile(Path file, Map<String, String> args) throws IOException {
        if (!Files.isRegularFile(file)) {
            return "读取文件失败: 不是普通文件";
        }
        boolean ranged = args.containsKey("offset") || args.containsKey("limit");
        if (!ranged) {
            return "文件内容:\n" + Files.readString(file);
        }

        int offset = Math.max(1, parseInt(args.get("offset"), 1));
        int limit = Math.max(1, Math.min(parseInt(args.get("limit"), 200), MAX_READ_FILE_LINES));
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int total = lines.size();
        if (offset > total) {
            return "文件内容: " + file.getFileName() + " 共 " + total + " 行，offset 超出范围";
        }

        int from = offset - 1;
        int to = Math.min(from + limit, total);
        StringBuilder sb = new StringBuilder();
        sb.append("文件内容: ").append(file.getFileName())
                .append(" (lines ").append(offset).append("-").append(to)
                .append(" of ").append(total).append(")\n");
        for (int i = from; i < to; i++) {
            sb.append(String.format("%5d | %s%n", i + 1, lines.get(i)));
        }
        if (to < total) {
            sb.append("...(已截断，可用 offset=").append(to + 1).append(" 继续读取)");
        }
        return sb.toString().trim();
    }

    @FunctionalInterface
    interface AfterWrite {
        void accept(String displayPath, Path path, String before, String after);
    }
}
