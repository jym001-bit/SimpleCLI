package com.simplecli.snapshot;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 待恢复记录目录的统一只读检查组件。
 *
 * <p>目录固定为“规范化的项目根/.simplecli/session-tree/pending”，不接受命令行传入任意目录。
 * 从项目根向下逐级用 NOFOLLOW_LINKS 核对属性，不从不可信子路径取真实路径，也不跟随链接；
 * 只做文件系统检查：不创建目录、不清理记录、不解析 JSON 内容、不改变进程内阻塞状态。
 * CLI 完整扫描、后台 Worker 准入和 HTTP 无界面入口共用同一份磁盘安全判定。
 */
public final class PendingDirectoryInspector {
    private static final String[] LEVEL_LABELS = {
            ".simplecli",
            ".simplecli/session-tree",
            ".simplecli/session-tree/pending"
    };

    /** 目录检查结论：缺失或完整枚举为空才允许磁盘层放行。 */
    public enum DirectoryStatus {
        /** 某一级明确抛出 NoSuchFileException：受控目录尚未建立。 */
        NOT_CREATED,
        /** 各级均为普通目录且完整枚举为空。 */
        EMPTY,
        /** 枚举完整，但存在记录文件或异常/未知条目。 */
        ENTRIES_PRESENT,
        /** 路径层级异常、属性/打开/枚举失败：无法确认，必须保守拒绝。 */
        UNVERIFIABLE
    }

    /** 无法作为普通 JSON 记录使用的目录条目；只保留文件名与诊断，不含正文。 */
    public record AbnormalEntry(String name, String operationId, String kind, String diagnostic) {
    }

    /** 不可变检查结果：目录状态、已验证普通记录文件、异常条目、诊断与枚举完整性。 */
    public record Inspection(DirectoryStatus status,
                             boolean complete,
                             String failureDiagnostic,
                             List<Path> recordFiles,
                             List<AbnormalEntry> abnormalEntries,
                             List<String> diagnostics) {
        public Inspection {
            failureDiagnostic = failureDiagnostic == null ? "" : failureDiagnostic;
            recordFiles = List.copyOf(recordFiles);
            abnormalEntries = List.copyOf(abnormalEntries);
            diagnostics = List.copyOf(diagnostics);
        }

        /** 磁盘层是否允许进入；仍有进程内阻塞时由调用方自行叠加判断。 */
        public boolean diskAllowed() {
            return status == DirectoryStatus.NOT_CREATED || status == DirectoryStatus.EMPTY;
        }

        public boolean hasEntries() {
            return !recordFiles.isEmpty() || !abnormalEntries.isEmpty();
        }

        /** 所有条目名（文件名，不含绝对路径），排序去重后用于简短拒绝原因。 */
        public List<String> entryNames() {
            List<String> names = new ArrayList<>();
            for (Path file : recordFiles) {
                if (file.getFileName() != null) {
                    names.add(file.getFileName().toString());
                }
            }
            for (AbnormalEntry entry : abnormalEntries) {
                if (!entry.name().isEmpty()) {
                    names.add(entry.name());
                }
            }
            names.sort(Comparator.naturalOrder());
            return List.copyOf(names);
        }
    }

    /**
     * 包内可注入文件访问适配器：默认走真实文件系统；测试可替换以确定性模拟逐级属性失败、
     * 链接/联接标记或目录打开失败，覆盖与真实操作系统相同的拒绝分支。
     */
    interface FileAccess {
        BasicFileAttributes readAttributes(Path path) throws IOException;

        boolean isSymlinkOrReparse(Path path);

        DirectoryStream<Path> newDirectoryStream(Path path) throws IOException;
    }

    private static final FileAccess REAL_ACCESS = new FileAccess() {
        @Override
        public BasicFileAttributes readAttributes(Path path) throws IOException {
            return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        }

        @Override
        public boolean isSymlinkOrReparse(Path path) {
            return SnapshotPathPolicy.isSymlinkOrReparse(path);
        }

        @Override
        public DirectoryStream<Path> newDirectoryStream(Path path) throws IOException {
            return Files.newDirectoryStream(path);
        }
    };

    /** 仅测试使用：替换文件访问适配器；随 resetTestHooks 清理，避免污染其他用例。 */
    static volatile FileAccess testFileAccess;

    /** 仅测试使用：复用旧测试里的逐条目故障注入钩子，确保旧用例真实命中新检查路径。 */
    static volatile Consumer<Path> testEnumerationEntryHookOverride;

    static void resetTestHooks() {
        testFileAccess = null;
        testEnumerationEntryHookOverride = null;
    }

    private final Path projectRoot;
    private final Path pendingDir;

    public PendingDirectoryInspector(Path projectRoot) {
        if (projectRoot == null) {
            throw new IllegalArgumentException("缺少项目根目录");
        }
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.pendingDir = this.projectRoot.resolve(".simplecli").resolve("session-tree").resolve("pending");
    }

    public Path projectRoot() {
        return projectRoot;
    }

    public Path pendingDirectory() {
        return pendingDir;
    }

    /** 只读检查固定待恢复目录；任何异常都不抛出，而是返回 UNVERIFIABLE 与诊断。 */
    public Inspection inspect() {
        Supplier<IOException> listingFailure = WorkspaceRestoreService.testPendingListingFailureHook;
        if (listingFailure != null) {
            try {
                IOException injected = listingFailure.get();
                if (injected != null) {
                    return unverifiable("待恢复记录目录无法读取: " + safeFailure(injected));
                }
            } catch (RuntimeException hookFailure) {
                return unverifiable("待恢复记录目录无法读取: " + safeFailure(hookFailure));
            }
        }
        FileAccess access = testFileAccess == null ? REAL_ACCESS : testFileAccess;
        Path[] levels = {
                projectRoot.resolve(".simplecli"),
                projectRoot.resolve(".simplecli").resolve("session-tree"),
                pendingDir
        };
        for (int index = 0; index < levels.length; index++) {
            Path level = levels[index];
            String label = LEVEL_LABELS[index];
            boolean last = index == levels.length - 1;
            BasicFileAttributes attributes;
            try {
                attributes = access.readAttributes(level);
            } catch (NoSuchFileException missing) {
                return notCreated(); // 该级受控目录尚未建立，磁盘层可放行
            } catch (IOException | RuntimeException unavailable) {
                return unverifiable((last ? "待恢复记录目录无法读取" : "内部记录路径无法读取")
                        + "（层级 " + label + "）: " + safeFailure(unavailable));
            }
            boolean link;
            try {
                link = attributes.isSymbolicLink() || attributes.isOther()
                        || access.isSymlinkOrReparse(level);
            } catch (RuntimeException unavailable) {
                return unverifiable((last ? "待恢复记录目录无法确认属性" : "内部记录路径无法确认属性")
                        + "（层级 " + label + "）: " + safeFailure(unavailable));
            }
            if (link) {
                return unverifiable((last ? "待恢复记录目录包含符号链接或目录联接"
                        : "内部记录路径包含符号链接或目录联接") + "（层级 " + label + "）");
            }
            if (!attributes.isDirectory()) {
                return unverifiable((last ? "待恢复记录路径不是目录" : "内部记录路径不是目录")
                        + "（层级 " + label + "）");
            }
        }

        DirectoryStream<Path> stream;
        try {
            stream = access.newDirectoryStream(pendingDir);
        } catch (NoSuchFileException missing) {
            return notCreated(); // 核对与打开之间被删除：明确的缺失仍可放行
        } catch (IOException | RuntimeException openFailure) {
            return unverifiable("打开待恢复记录目录失败: " + safeFailure(openFailure));
        }
        List<Path> recordFiles = new ArrayList<>();
        List<AbnormalEntry> abnormal = new ArrayList<>();
        try (DirectoryStream<Path> ignored = stream) {
            for (Path entry : stream) {
                Consumer<Path> entryHook = testEnumerationEntryHookOverride != null
                        ? testEnumerationEntryHookOverride
                        : WorkspaceRestoreService.testPendingEnumerationEntryHook;
                if (entryHook != null) {
                    entryHook.accept(entry);
                }
                classifyEntry(entry, access, recordFiles, abnormal);
            }
        } catch (DirectoryIteratorException lateFailure) {
            return unverifiable("枚举待恢复记录中途失败: " + safeFailure(lateFailure.getCause()));
        } catch (IOException | RuntimeException enumerateFailure) {
            // 包含迭代、关闭 IOException，以及注入钩子抛出的异常；部分结果不得解除保护。
            return unverifiable("枚举待恢复记录失败: " + safeFailure(enumerateFailure));
        }

        recordFiles.sort(Comparator.comparing(path -> fileName(path)));
        abnormal.sort(Comparator.comparing(AbnormalEntry::name));
        List<String> diagnostics = new ArrayList<>();
        for (AbnormalEntry entry : abnormal) {
            diagnostics.add(entry.diagnostic());
        }
        DirectoryStatus status = recordFiles.isEmpty() && abnormal.isEmpty()
                ? DirectoryStatus.EMPTY
                : DirectoryStatus.ENTRIES_PRESENT;
        return new Inspection(status, true, "", recordFiles, abnormal, diagnostics);
    }

    private void classifyEntry(Path entry, FileAccess access,
                               List<Path> recordFiles, List<AbnormalEntry> abnormal) {
        String name = fileName(entry);
        String operationId = name.endsWith(".json") ? name.substring(0, name.length() - 5) : name;
        BasicFileAttributes attributes;
        try {
            attributes = access.readAttributes(entry);
        } catch (IOException | RuntimeException unreadable) {
            abnormal.add(new AbnormalEntry(name, operationId, "unreadable",
                    operationId + ": 记录条目无法读取（" + safeFailure(unreadable) + "），已保留原样"));
            return;
        }
        boolean link;
        try {
            link = attributes.isSymbolicLink() || attributes.isOther()
                    || access.isSymlinkOrReparse(entry);
        } catch (RuntimeException unreadable) {
            abnormal.add(new AbnormalEntry(name, operationId, "unreadable",
                    operationId + ": 记录条目无法读取（" + safeFailure(unreadable) + "），已保留原样"));
            return;
        }
        if (link) {
            abnormal.add(new AbnormalEntry(name, operationId, "link",
                    operationId + ": 记录条目是不安全链接，已保留原样"));
            return;
        }
        if (!attributes.isRegularFile()) {
            abnormal.add(new AbnormalEntry(name, operationId, "not-regular-file",
                    operationId + ": 记录条目不是普通文件，已保留原样"));
            return;
        }
        if (name.endsWith(".json")) {
            recordFiles.add(entry);
            return;
        }
        // 写入协议先在同目录创建 .tmp 再原子改名；扫描时看到临时残留或未知文件保守拒绝并保留原样。
        abnormal.add(new AbnormalEntry(name, operationId, "unexpected-name",
                name + ": 待恢复目录存在非 JSON 条目或临时残留，已保留原样"));
    }

    private Inspection notCreated() {
        return new Inspection(DirectoryStatus.NOT_CREATED, true, "", List.of(), List.of(), List.of());
    }

    private Inspection unverifiable(String diagnostic) {
        return new Inspection(DirectoryStatus.UNVERIFIABLE, false, diagnostic,
                List.of(), List.of(), List.of(diagnostic));
    }

    private static String fileName(Path path) {
        return path.getFileName() == null ? "" : path.getFileName().toString();
    }

    /** 诊断只保留相对层级/文件名，不输出项目根绝对路径、记录正文或历史消息。 */
    private String safeFailure(Throwable failure) {
        if (failure == null) {
            return "未知错误";
        }
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            message = failure.getClass().getSimpleName();
        }
        String root = projectRoot.toString();
        if (!root.isEmpty()) {
            message = message.replace(root, "<项目根>");
            String slashed = root.replace('\\', '/');
            if (!slashed.equals(root)) {
                message = message.replace(slashed, "<项目根>");
            }
        }
        return message;
    }
}
