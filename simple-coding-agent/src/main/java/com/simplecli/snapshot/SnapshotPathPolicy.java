package com.simplecli.snapshot;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 快照采集与工作区恢复共用的路径保护规则。
 * 这里只做确定性判断，不访问 Git，也不修改文件。
 */
public final class SnapshotPathPolicy {
    private static final Set<String> WINDOWS_RESERVED = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

    private SnapshotPathPolicy() {
    }

    public static String validateRelativePath(String relative) {
        if (relative == null || relative.isEmpty()) {
            return "路径为空";
        }
        if (relative.indexOf('\0') >= 0) {
            return "路径包含 NUL 字符";
        }
        if (relative.contains("\\")) {
            return "路径包含反斜杠";
        }
        if (relative.startsWith("/") || relative.endsWith("/")) {
            return "路径包含绝对或空尾段";
        }
        String[] segments = relative.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return "路径包含不安全的段: " + relative;
            }
            if (segment.endsWith(" ") || segment.endsWith(".")) {
                return "路径段以空格或点结尾: " + relative;
            }
            for (int i = 0; i < segment.length(); i++) {
                char ch = segment.charAt(i);
                if (ch < 0x20 || ch == 0x7f) {
                    return "路径包含控制字符: " + relative;
                }
                if ("<>:\"|?*".indexOf(ch) >= 0) {
                    return "路径包含跨平台不支持的字符: " + relative;
                }
            }
            String base = segment;
            int dot = base.indexOf('.');
            if (dot > 0) {
                base = base.substring(0, dot);
            }
            if (WINDOWS_RESERVED.contains(base.toLowerCase(Locale.ROOT))) {
                return "路径包含系统保留名称: " + relative;
            }
        }
        return "";
    }

    /** 项目 .git、嵌套 Git 元数据、.simplecli 控制与历史目录以及常见秘密文件永远不参与恢复。 */
    public static boolean isProtected(String relative) {
        if (relative == null || relative.isBlank()) {
            return true;
        }
        String normalized = relative.replace('\\', '/');
        String[] segments = normalized.split("/");
        for (String segment : segments) {
            String lower = segment.toLowerCase(Locale.ROOT);
            if (".git".equals(lower) || ".simplecli".equals(lower) || ".ssh".equals(lower)) {
                return true;
            }
        }
        String name = segments.length == 0 ? normalized : segments[segments.length - 1];
        String lowerName = name.toLowerCase(Locale.ROOT);
        if (".gitmodules".equals(lowerName)) {
            return true;
        }
        if (".env".equals(lowerName) || lowerName.startsWith(".env.")) {
            return true;
        }
        if (lowerName.endsWith(".pem") || lowerName.endsWith(".key")
                || lowerName.endsWith(".p12") || lowerName.endsWith(".pfx")
                || lowerName.endsWith(".jks") || lowerName.endsWith(".keystore")
                || lowerName.endsWith(".secret")) {
            return true;
        }
        if ("id_rsa".equals(lowerName) || lowerName.startsWith("id_rsa.")
                || "id_ed25519".equals(lowerName) || lowerName.startsWith("id_ed25519.")
                || ".npmrc".equals(lowerName) || ".pypirc".equals(lowerName)
                || ".netrc".equals(lowerName) || "credentials.json".equals(lowerName)
                || "secrets.json".equals(lowerName)) {
            return true;
        }
        return false;
    }

    public static boolean isExcludedFromCapture(Path projectRoot, SnapshotConfig config,
                                                String relative) {
        if (isProtected(relative) || !validateRelativePath(relative).isEmpty()) {
            return true;
        }
        if (matchesConfiguredExcludes(config, relative)) {
            return true;
        }
        return isInsideSnapshotsRoot(projectRoot, config, relative);
    }

    public static boolean isExcludedFromRestore(Path projectRoot, SnapshotConfig config,
                                                String relative) {
        if (isProtected(relative) || !validateRelativePath(relative).isEmpty()) {
            return true;
        }
        if (matchesConfiguredExcludes(config, relative)) {
            return true;
        }
        return isInsideSnapshotsRoot(projectRoot, config, relative);
    }

    public static boolean matchesConfiguredExcludes(SnapshotConfig config, String relative) {
        if (config == null || config.excludes() == null) {
            return false;
        }
        for (String raw : config.excludes()) {
            if (matchesPattern(raw, relative)) {
                return true;
            }
        }
        return false;
    }

    public static boolean matchesPattern(String raw, String relative) {
        String normalized = relative.replace('\\', '/');
        String pattern = raw == null ? "" : raw.trim().replace('\\', '/');
        if (pattern.isEmpty()) {
            return false;
        }
        if (pattern.endsWith("/")) {
            pattern = pattern.substring(0, pattern.length() - 1);
        }
        if (normalized.equals(pattern) || normalized.startsWith(pattern + "/")) {
            return true;
        }
        if (pattern.contains("*")) {
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
            Path fileName = Path.of(normalized).getFileName();
            if (fileName != null && matcher.matches(fileName)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isInsideSnapshotsRoot(Path projectRoot, SnapshotConfig config,
                                                String relative) {
        if (projectRoot == null || config == null || config.snapshotsRoot() == null) {
            return false;
        }
        Path root = projectRoot.toAbsolutePath().normalize();
        Path snapshots = config.snapshotsRoot().toAbsolutePath().normalize();
        if (!snapshots.startsWith(root)) {
            return false;
        }
        Path rel = root.relativize(snapshots);
        String prefix = rel.toString().replace('\\', '/');
        if (prefix.isEmpty()) {
            return true;
        }
        String normalized = relative.replace('\\', '/');
        return normalized.equals(prefix) || normalized.startsWith(prefix + "/");
    }

    /** 所有固定保护项，写入 Side-Git exclude 时一并附加。 */
    public static List<String> hardExcludePatterns(Path projectRoot, SnapshotConfig config) {
        List<String> patterns = new ArrayList<>(List.of(
                ".git", ".simplecli", ".gitmodules",
                ".env", ".env.*", "*.pem", "*.key", "*.p12", "*.pfx", "*.jks",
                "*.keystore", ".npmrc", ".pypirc", ".netrc",
                "credentials.json", "secrets.json", "id_rsa", "id_rsa.*",
                "id_ed25519", "id_ed25519.*"));
        if (projectRoot != null && config != null && config.snapshotsRoot() != null) {
            Path root = projectRoot.toAbsolutePath().normalize();
            Path snapshots = config.snapshotsRoot().toAbsolutePath().normalize();
            if (snapshots.startsWith(root) && !snapshots.equals(root)) {
                String rel = root.relativize(snapshots).toString().replace('\\', '/');
                if (!rel.isEmpty()) {
                    patterns.add(rel);
                }
            }
        }
        return patterns;
    }

    /**
     * 解析受保护路径并拒绝符号链接、目录联接与父目录越界。
     * 调用方必须传入已经核对过的项目根。
     */
    public static Path resolveSafe(Path projectRoot, String relative) throws IOException {
        String problem = validateRelativePath(relative);
        if (!problem.isEmpty()) {
            throw new IOException(problem);
        }
        if (isProtected(relative)) {
            throw new IOException("受保护路径禁止修改: " + relative);
        }
        Path root = projectRoot.toAbsolutePath().normalize();
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root) || candidate.equals(root)) {
            throw new IOException("路径越出项目根: " + relative);
        }
        Path current = root;
        for (Path segment : root.relativize(candidate)) {
            current = current.resolve(segment);
            if (isSymlinkOrReparse(current)) {
                throw new IOException("路径包含符号链接、目录联接或重解析点: " + relative);
            }
        }
        return candidate;
    }

    public static boolean isSymlinkOrReparse(Path path) {
        try {
            if (Files.isSymbolicLink(path)) {
                return true;
            }
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            // Windows 目录联接（Junction）在 NIO 中不是 symbolic link，而是 reparse point：
            // BasicFileAttributes.isOther() 为 true（同时 isDirectory() 也为 true）。
            // JDK 的 dos:reparsePoint 属性在部分版本不受支持，必须用标准属性识别，否则会漏判联接。
            try {
                java.nio.file.attribute.BasicFileAttributes basic =
                        Files.readAttributes(path,
                                java.nio.file.attribute.BasicFileAttributes.class,
                                LinkOption.NOFOLLOW_LINKS);
                if (basic.isSymbolicLink() || basic.isOther()) {
                    return true;
                }
            } catch (IOException | RuntimeException unreadable) {
                return true; // 无法确认属性时按不安全处理
            }
            try {
                Object reparse = Files.getAttribute(path, "dos:reparsePoint", LinkOption.NOFOLLOW_LINKS);
                if (Boolean.TRUE.equals(reparse)) {
                    return true;
                }
            } catch (UnsupportedOperationException | IllegalArgumentException | IOException ignored) {
                // 非 Windows 或无 dos 属性视图
            }
            try {
                Object attrs = Files.getAttribute(path, "dos", LinkOption.NOFOLLOW_LINKS);
                if (attrs instanceof java.util.Map<?, ?> map
                        && Boolean.TRUE.equals(map.get("reparsePoint"))) {
                    return true;
                }
            } catch (UnsupportedOperationException | IllegalArgumentException | IOException ignored) {
                // 忽略
            }
            return false;
        } catch (RuntimeException e) {
            // 无法确认时按不安全处理
            return true;
        }
    }

    public static String caseFold(String relative) {
        return relative.toLowerCase(Locale.ROOT);
    }
}
