package com.simplecli.eval.benchmark.formal;

import com.simplecli.eval.benchmark.BenchmarkArtifactStore;
import com.simplecli.eval.benchmark.BenchmarkPosix;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.io.IOException;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FormalVerifierBundleMaterializerTest {
    @Test
    void copiesOnlyRegisteredDependenciesAndFreezesRelativeLayout(@TempDir Path tempDir)
            throws Exception {
        FormalBenchmarkPreflightTest.Fixture fixture =
                FormalBenchmarkPreflightTest.Fixture.create(tempDir.resolve("fixture"));
        FormalExecutionPlan plan = FormalExecutionPlan.from(
                fixture.verify(fixture.preflight()));
        FormalExecutionPlan.CasePlan first = plan.cases().get(0);
        BenchmarkArtifactStore store = BenchmarkArtifactStore.create(
                tempDir.resolve("artifacts"), "formal-dry-run");
        BenchmarkArtifactStore.EpisodeArtifacts episode =
                store.episode(first.id(), "deepseek-v4-flash", 1, 1);

        FormalVerifierBundleMaterializer.TrustedVerifierBundle bundle =
                FormalVerifierBundleMaterializer.materialize(first, episode);
        bundle.verifyUnchanged();

        assertEquals(first.verifier().bundleSha256(), bundle.bundleSha256());
        assertEquals(2, bundle.dependencies().size());
        assertTrue(Files.isRegularFile(bundle.root().resolve(
                "validators/final/case-01.sh")));
        assertTrue(Files.isRegularFile(bundle.root().resolve(
                "validators/final/case-01.verify.py")));
        assertFalse(Files.exists(bundle.root().resolve("suite.json")));
        if (BenchmarkPosix.supported()) {
            // Windows 没有 POSIX 权限位；冻结意图由 DENY ACE 表达，逐位断言只在 POSIX 上做。
            assertEquals(Set.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_EXECUTE),
                    Files.getPosixFilePermissions(bundle.root()));
            assertEquals(Set.of(PosixFilePermission.OWNER_READ),
                    Files.getPosixFilePermissions(bundle.root().resolve(
                            "validators/final/case-01.verify.py")));
        } else {
            assertFalse(Files.isWritable(bundle.root()));
            assertFalse(com.simplecli.eval.benchmark.BenchmarkPosix.isExecutable(
                    bundle.root().resolve("validators/final/case-01.verify.py")));
        }

        Path workspace = Files.createDirectories(tempDir.resolve("workspace"))
                .toAbsolutePath().normalize();
        Path evidence = Files.writeString(tempDir.resolve("evidence.json"), "{}")
                .toAbsolutePath().normalize();
        FormalExecutionPlan.MaterializedVerifier command =
                bundle.command(workspace, evidence);
        assertEquals(bundle.root(), command.workingDirectory());
        assertEquals(List.of(
                        "validators/final/case-01.sh",
                        workspace.toString(),
                        evidence.toString()),
                command.arguments());
    }

    @Test
    void detectsSourceDriftBeforeCopy(@TempDir Path tempDir) throws Exception {
        FormalBenchmarkPreflightTest.Fixture fixture =
                FormalBenchmarkPreflightTest.Fixture.create(tempDir.resolve("drift-fixture"));
        FormalExecutionPlan plan = FormalExecutionPlan.from(
                fixture.verify(fixture.preflight()));
        FormalExecutionPlan.CasePlan first = plan.cases().get(0);
        Files.writeString(first.verifier().dependencies().get(1).sourcePath(), "changed helper\n");
        BenchmarkArtifactStore.EpisodeArtifacts episode = BenchmarkArtifactStore.create(
                        tempDir.resolve("drift-artifacts"), "formal-drift")
                .episode(first.id(), "deepseek-v4-flash", 1, 1);

        FormalVerifierBundleMaterializer.MaterializationException error = assertThrows(
                FormalVerifierBundleMaterializer.MaterializationException.class,
                () -> FormalVerifierBundleMaterializer.materialize(first, episode));
        assertEquals(FormalVerifierBundleMaterializer.FailureKind.DATASET, error.kind());
        assertFalse(error.getMessage().contains(first.verifier().dependencies().get(1)
                .sourcePath().toString()));
    }

    @Test
    void recheckRejectsPermissionExtraMissingAndLinkedDependencies(@TempDir Path tempDir) throws Exception {
        for (String mutation : List.of("permissions", "extra", "missing", "symlink", "hardlink")) {
            if ("hardlink".equals(mutation) && !BenchmarkPosix.supported()) {
                continue; // NTFS 文件不支持 createLink 的 POSIX 硬链接断言路径。
            }
            if ("permissions".equals(mutation) && !BenchmarkPosix.supported()) {
                // 该 mutation 的可观测语义是"多出 OTHERS 执行位"的 POSIX 位差异；
                // entry 是 0500，NTFS 上 rwx------ 与原状态在 isExecutable 上无差别，
                // deny-execute ACE 表达不出"多余权限"。逐位断言由正式评测环境承担。
                continue;
            }
            var fixture = FormalBenchmarkPreflightTest.Fixture.create(tempDir.resolve(mutation));
            var first = FormalExecutionPlan.from(fixture.verify(fixture.preflight())).cases().get(0);
            var episode = BenchmarkArtifactStore.create(tempDir.resolve(mutation + "-output"), "run")
                    .episode(first.id(), "deepseek-v4-flash", 1, 1);
            var bundle = FormalVerifierBundleMaterializer.materialize(first, episode);
            bundle.verifyUnchanged();
            Path entry = bundle.entry();
            if ("permissions".equals(mutation)) {
                BenchmarkPosix.setMode(entry, "rwx------");
                if (!BenchmarkPosix.supported()) {
                    // Windows 的 0400 依赖 deny-execute ACE；rwx 的 boolean 开关翻不回执行位，
                    // 需要 ACE 路径让 isExecutable 重新为 true 才算"权限被改"。
                    java.nio.file.attribute.AclFileAttributeView view = Files.getFileAttributeView(
                            entry, java.nio.file.attribute.AclFileAttributeView.class);
                    var acl = new java.util.ArrayList<>(view.getAcl());
                    acl.removeIf(e -> e.type() == java.nio.file.attribute.AclEntryType.DENY
                            && e.permissions().contains(java.nio.file.attribute.AclEntryPermission.EXECUTE));
                    view.setAcl(acl);
                }
            } else if ("hardlink".equals(mutation)) {
                Files.createLink(tempDir.resolve("external-hardlink"), entry);
            } else {
                Path parent = "extra".equals(mutation) ? bundle.root() : entry.getParent();
                BenchmarkPosix.setMode(parent, "rwx------");
                if (!BenchmarkPosix.supported()) {
                    java.nio.file.attribute.AclFileAttributeView view = Files.getFileAttributeView(
                            parent, java.nio.file.attribute.AclFileAttributeView.class);
                    var acl = new java.util.ArrayList<>(view.getAcl());
                    acl.removeIf(e -> e.type() == java.nio.file.attribute.AclEntryType.DENY);
                    view.setAcl(acl);
                }
                if ("extra".equals(mutation)) Files.createDirectory(parent.resolve("undeclared"));
                else {
                    if ("symlink".equals(mutation)) {
                        com.simplecli.eval.benchmark.SymlinkAssumptions.requireSymlinkPrivilege();
                    }
                    // setNonWritable 冻结了 parent；删除条目需要先剥掉 DENY-write ACE。
                    if (!BenchmarkPosix.supported()) {
                        java.nio.file.attribute.AclFileAttributeView dview = Files.getFileAttributeView(
                                parent, java.nio.file.attribute.AclFileAttributeView.class);
                        var dacl = new java.util.ArrayList<>(dview.getAcl());
                        dacl.removeIf(e -> e.type() == java.nio.file.attribute.AclEntryType.DENY);
                        dview.setAcl(dacl);
                        // 0500 entry 被 setMode 的 setWritable(false) 打了 DOS 只读属性，
                        // Windows 的 Files.delete 被它挡住，先解除。
                        Files.getFileAttributeView(entry,
                                        java.nio.file.attribute.DosFileAttributeView.class)
                                .setReadOnly(false);
                    }
                    Files.delete(entry); // Only this test's generated dependency.
                    if ("symlink".equals(mutation))
                        Files.createSymbolicLink(entry, first.verifier().dependencies().get(0).sourcePath());
                }
                BenchmarkPosix.setMode(parent, "r-x------");
            }
            assertThrows(IOException.class, bundle::verifyUnchanged, mutation);
        }
    }
}
