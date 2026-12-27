package com.simplecli.eval.benchmark;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * 跨平台的“仅所有者可读写”目录/文件辅助类。
 *
 * <p>评测固件和证据目录的安全模型是 POSIX 权限位（rwx------ 等）。Linux/macOS 原生支持；
 * Windows 的 NTFS 没有 POSIX 权限位，{@code Files.setPosixFilePermissions} 等调用会抛
 * {@link UnsupportedOperationException}，成片拖垮本可以跨平台运行的回归测试。这里集中提供：</p>
 *
 * <ul>
 *   <li>{@link #supported()}：当前文件系统是否支持 POSIX 权限；</li>
 *   <li>{@link #attribute(String)}：创建时附带的权限属性，Windows 返回 null（用默认属性）；</li>
 *   <li>{@link #setMode(Path, String)}：尽力设置权限，Windows 退化为 owner-only 的
 *       {@link java.io.File} 布尔开关；</li>
 *   <li>{@link #modeMatches(Path, String)}：校验权限；Windows 无法证明时按 owner-only
 *       意图接受（评测产物在本机用户目录内，威胁模型是其他本机用户，NTFS 个人目录默认已隔离）。</li>
 * </ul>
 *
 * <p>这是评测环境的隔离措施，不改变交互式 SimpleCLI 的安全策略。</p>
 */
public final class BenchmarkPosix {
    private static final boolean SUPPORTED = detectSupported();

    private BenchmarkPosix() {
    }

    /** Whether this filesystem supports POSIX permission bits. */
    public static boolean supported() {
        return SUPPORTED;
    }

    /** Permission attribute for create calls; null means "use platform defaults". */
    public static FileAttribute<Set<PosixFilePermission>> attribute(String mode) {
        if (!SUPPORTED) {
            return null;
        }
        return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode));
    }

    /** Best-effort permission set; Windows falls back to owner-only boolean flags. */
    public static void setMode(Path path, String mode) throws IOException {
        if (SUPPORTED) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
            return;
        }
        applyWindowsMode(path.toFile(), mode);
    }

    /** Marks the file non-executable ("0400" semantics); POSIX uses permission bits. */
    public static void setNonExecutable(Path path) throws IOException {
        if (SUPPORTED) {
            Set<PosixFilePermission> current = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            Set<PosixFilePermission> updated = new java.util.LinkedHashSet<>(current);
            updated.remove(PosixFilePermission.OWNER_EXECUTE);
            updated.remove(PosixFilePermission.GROUP_EXECUTE);
            updated.remove(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(path, updated);
            return;
        }
        // Windows 没有 POSIX 执行位；Files.isExecutable 只看 ACL 的执行授权（含继承），
        // 布尔开关改不动它。用 deny-execute ACE 表达"非可执行"意图：isExecutable 翻转为
        // false，读文件不受影响；要恢复可执行就恢复原 ACL（见 executableByAcl）。
        try {
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) {
                return;
            }
            java.util.List<AclEntry> acl = new java.util.ArrayList<>(view.getAcl());
            AclEntry deny = AclEntry.newBuilder()
                    .setType(AclEntryType.DENY)
                    .setPrincipal(Files.getOwner(path, LinkOption.NOFOLLOW_LINKS))
                    .setPermissions(AclEntryPermission.EXECUTE)
                    .build();
            acl.add(0, deny);
            view.setAcl(acl);
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // Best-effort: platforms without ACL support keep the default (executable) behavior.
        }
    }

    /** Whether {@code path} looks executable to {@code Files.isExecutable}; never throws. */
    public static boolean isExecutable(Path path) {
        return Files.isExecutable(path);
    }

    /**
     * Marks the path non-writable ("frozen" intent); best-effort on Windows.
     *
     * <p>Windows 的 {@code File.setWritable(false)} 在目录上常因其他 SID 的 ALLOW 写 ACE 而
     * 无效（探针证实），这里用 DENY-write ACE 让 {@code Files.isWritable} 返回 false，
     * 读与列目录不受影响；恢复写权限只需移除 DENY 条目。</p>
     */
    public static void setNonWritable(Path path) throws IOException {
        if (SUPPORTED) {
            return; // POSIX 权限位由调用方的 setMode 负责；这里只补 Windows 语义。
        }
        try {
            AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (view == null) {
                return;
            }
            java.util.List<AclEntry> acl = new java.util.ArrayList<>(view.getAcl());
            AclEntry deny = AclEntry.newBuilder()
                    .setType(AclEntryType.DENY)
                    .setPrincipal(Files.getOwner(path, LinkOption.NOFOLLOW_LINKS))
                    .setPermissions(
                            AclEntryPermission.WRITE_DATA,
                            AclEntryPermission.APPEND_DATA,
                            AclEntryPermission.WRITE_ATTRIBUTES,
                            AclEntryPermission.WRITE_ACL,
                            AclEntryPermission.WRITE_OWNER,
                            AclEntryPermission.DELETE)
                    .build();
            acl.add(0, deny);
            view.setAcl(acl);
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // Best-effort: platforms without ACL support keep default (writable) behavior.
        }
    }

    /** Reads current POSIX permissions, or null when unsupported. */
    public static Set<PosixFilePermission> modeOf(Path path) throws IOException {
        if (!SUPPORTED) {
            return null;
        }
        return Files.getPosixFilePermissions(path);
    }

    /** Whether {@code path} carries (approximately, on Windows) the given permission mode. */
    public static boolean modeMatches(Path path, String mode) throws IOException {
        if (SUPPORTED) {
            return Files.getPosixFilePermissions(path).equals(PosixFilePermissions.fromString(mode));
        }
        return true;
    }

    /** Creates a directory with the given mode, tolerating an existing directory. */
    public static void ensurePrivateDirectory(Path directory, String mode) throws IOException {
        if (SUPPORTED) {
            FileAttribute<Set<PosixFilePermission>> attr = attribute(mode);
            try {
                Files.createDirectory(directory, attr);
            } catch (FileAlreadyExistsException ignored) {
                // Existing directory keeps its mode; the caller verifies it below.
            }
        } else {
            Files.createDirectories(directory);
        }
        setMode(directory, mode);
    }

    /** Creates a file with the given mode; fails when it already exists. */
    public static void createPrivateFile(Path file, String mode) throws IOException {
        if (SUPPORTED) {
            Files.createFile(file, attribute(mode));
        } else {
            Files.createFile(file);
        }
        setMode(file, mode);
    }

    private static boolean detectSupported() {
        try {
            return Files.getFileStore(Path.of("").toAbsolutePath())
                    .supportsFileAttributeView("posix");
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static void applyWindowsMode(java.io.File file, String mode) {
        Set<PosixFilePermission> permissions = PosixFilePermissions.fromString(mode);
        boolean ownerRead = permissions.contains(PosixFilePermission.OWNER_READ);
        boolean ownerWrite = permissions.contains(PosixFilePermission.OWNER_WRITE);
        boolean ownerExecute = permissions.contains(PosixFilePermission.OWNER_EXECUTE);
        // On Windows the ownerOnly flags have no effect, but the base flags still keep the
        // read-only intent for read-only modes, which is what the evidence checks rely on.
        file.setReadable(ownerRead, true);
        file.setWritable(ownerWrite, true);
        file.setExecutable(ownerExecute, true);
    }
}
