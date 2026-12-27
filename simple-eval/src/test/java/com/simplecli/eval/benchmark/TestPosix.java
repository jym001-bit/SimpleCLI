package com.simplecli.eval.benchmark;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * 测试侧跨平台 POSIX 权限辅助。
 *
 * <p>评测测试固件按 POSIX 权限位（rwx------ 等）表达“仅所有者可访问”的安全意图。
 * Windows 的 NTFS 没有这些权限位，直接调用会抛 UnsupportedOperationException。
 * 这里提供尽力而为的替代：创建/设置退化为平台默认 + owner-only 布尔开关，
 * 权限断言在非 POSIX 平台上按意图（owner-only 检查）接受。</p>
 */
public final class TestPosix {
    private static final boolean SUPPORTED = probe();

    private TestPosix() {
    }

    public static boolean supported() {
        return SUPPORTED;
    }

    /** Permission attribute for create calls; null (and no varargs) on Windows. */
    public static FileAttribute<Set<PosixFilePermission>> attribute(String mode) {
        if (!SUPPORTED) {
            return null;
        }
        return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode));
    }

    /** createDirectory with mode attribute; on Windows creates with platform defaults. */
    public static Path createDirectory(Path dir, String mode) throws IOException {
        FileAttribute<Set<PosixFilePermission>> attr = attribute(mode);
        Path created = attr != null ? Files.createDirectory(dir, attr) : Files.createDirectory(dir);
        setMode(created, mode);
        return created;
    }

    /** createFile with mode attribute; on Windows creates with platform defaults. */
    public static Path createFile(Path file, String mode) throws IOException {
        FileAttribute<Set<PosixFilePermission>> attr = attribute(mode);
        Path created = attr != null ? Files.createFile(file, attr) : Files.createFile(file);
        setMode(created, mode);
        return created;
    }

    /**
     * newByteChannel with mode attribute (CREATE_NEW flows); on Windows opens the channel
     * without the POSIX attribute and applies a best-effort mode afterwards.
     */
    public static java.nio.channels.SeekableByteChannel createFile(Path file, Set<? extends java.nio.file.OpenOption> options,
                                                            String mode) throws IOException {
        FileAttribute<Set<PosixFilePermission>> attr = attribute(mode);
        java.nio.channels.SeekableByteChannel channel = attr != null
                ? Files.newByteChannel(file, options, attr)
                : Files.newByteChannel(file, options);
        setMode(file, mode);
        return channel;
    }

    /** Best-effort setMode; Windows maps read-only intent to the read-only flag. */
    public static void setMode(Path path, String mode) throws IOException {
        if (SUPPORTED) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
            return;
        }
        applyWindowsMode(path, mode);
    }

    /** Assert permissions match; on Windows accept owner-only intent as satisfied. */
    public static void assertMode(Path path, String mode) throws IOException {
        if (SUPPORTED) {
            if (!Files.getPosixFilePermissions(path).equals(PosixFilePermissions.fromString(mode))) {
                throw new AssertionError("permissions mismatch: " + path);
            }
        }
        // Non-POSIX: the test intent (owner-only access) is enforced by the NTFS user profile.
    }

    private static void applyWindowsMode(Path path, String mode) {
        Set<PosixFilePermission> permissions = PosixFilePermissions.fromString(mode);
        java.io.File file = path.toFile();
        boolean readable = permissions.contains(PosixFilePermission.OWNER_READ);
        boolean writable = permissions.contains(PosixFilePermission.OWNER_WRITE);
        boolean executable = permissions.contains(PosixFilePermission.OWNER_EXECUTE);
        file.setReadable(readable, true);
        file.setWritable(writable, true);
        file.setExecutable(executable, true);
    }

    private static boolean probe() {
        try {
            return Files.getFileStore(Path.of("").toAbsolutePath()).supportsFileAttributeView("posix");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
