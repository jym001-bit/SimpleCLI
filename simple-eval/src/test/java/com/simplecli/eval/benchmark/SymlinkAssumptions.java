package com.simplecli.eval.benchmark;

import java.nio.file.Files;
import java.nio.file.Path;

/** 跳过需要符号链接特权的环境（默认 Windows 账户没有 SeCreateSymbolicLinkPrivilege）。 */
public final class SymlinkAssumptions {
    private static final boolean PRIVILEGED = probe();

    private SymlinkAssumptions() {
    }

    /** Aborts the current test when symlinks cannot be created on this host. */
    public static void requireSymlinkPrivilege() {
        org.junit.jupiter.api.Assumptions.assumeTrue(PRIVILEGED,
                "symlink privilege unavailable on this host (typical on Windows accounts without developer mode)");
    }

    private static boolean probe() {
        try {
            Path dir = Files.createTempDirectory("simplecli-symlink-probe");
            try {
                Path link = dir.resolve("probe-link");
                Files.createSymbolicLink(link, dir);
                Files.deleteIfExists(link);
                return true;
            } finally {
                Files.delete(dir);
            }
        } catch (Exception e) {
            return false;
        }
    }
}
