package com.simplecli.snapshot;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.errors.IncorrectObjectTypeException;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class SideGitManager {
    private static final PersonIdent SNAPSHOT_IDENT = new PersonIdent("SimpleCLI Snapshot", "snapshot@simplecli.local");

    /** 快照树中的单个文件条目，保留原始 Git 模式和原始对象内容摘要。 */
    public record SnapshotEntry(String path, int mode, String objectId, long size, String sha256) {
        public boolean regularFile() {
            return mode == FileMode.REGULAR_FILE.getBits();
        }

        public boolean executableFile() {
            return mode == FileMode.EXECUTABLE_FILE.getBits();
        }

        public boolean symlink() {
            return mode == FileMode.SYMLINK.getBits();
        }

        public boolean gitlink() {
            return mode == FileMode.GITLINK.getBits();
        }
    }

    /** 按完整提交 ID 只读核对后的快照树。 */
    public record SnapshotTree(TurnSnapshot snapshot, Map<String, SnapshotEntry> entries) {
        public SnapshotEntry entry(String path) {
            return entries.get(path);
        }
    }

    private final Path projectRoot;
    private final SnapshotConfig config;
    private final Path gitDir;

    public SideGitManager(Path projectRoot) {
        this(projectRoot, SnapshotConfig.fromEnvironment());
    }

    public SideGitManager(Path projectRoot, SnapshotConfig config) {
        this.projectRoot = normalizeProjectRoot(projectRoot);
        this.config = config == null ? SnapshotConfig.fromEnvironment() : config;
        this.gitDir = this.config.snapshotsRoot()
                .resolve(hash(parentKey(this.projectRoot)))
                .resolve(hash(this.projectRoot.toString()))
                .resolve(".git");
    }

    public synchronized TurnSnapshot preTurnSnapshot(String turnId, String summary) throws IOException, GitAPIException {
        return createSnapshot(SnapshotPhase.PRE_TURN, turnId, summary);
    }

    public synchronized TurnSnapshot postTurnSnapshot(String turnId, String summary) throws IOException, GitAPIException {
        return createSnapshot(SnapshotPhase.POST_TURN, turnId, summary);
    }

    public synchronized TurnSnapshot preRestoreSnapshot(String turnId, String summary) throws IOException, GitAPIException {
        return createSnapshot(SnapshotPhase.PRE_RESTORE, turnId, summary);
    }

    public synchronized TurnSnapshot createSnapshot(SnapshotPhase phase, String turnId, String summary)
            throws IOException, GitAPIException {
        if (!config.enabled()) {
            return null;
        }
        ensureSideRepoDoesNotAliasUserGit();
        try (Git git = openGit()) {
            git.add().addFilepattern(".").call();
            git.add().setUpdate(true).addFilepattern(".").call();
            removeProtectedIndexEntries(git);
            String message = phase.label() + " " + safeTurnId(turnId)
                    + (summary == null || summary.isBlank() ? "" : "\n\n" + summary.trim());
            RevCommit commit = git.commit()
                    .setAllowEmpty(true)
                    .setAuthor(SNAPSHOT_IDENT)
                    .setCommitter(SNAPSHOT_IDENT)
                    .setMessage(message)
                    .call();
            return toSnapshot(commit);
        }
    }

    public synchronized List<TurnSnapshot> listSnapshots(int limit) throws IOException, GitAPIException {
        if (!config.enabled()) {
            return List.of();
        }
        int max = limit <= 0 ? config.maxSnapshots() : limit;
        List<TurnSnapshot> snapshots = new ArrayList<>();
        try (Git git = openReadOnlyGit()) {
            if (git == null) {
                return List.of();
            }
            for (RevCommit commit : git.log().setMaxCount(max).call()) {
                snapshots.add(toSnapshot(commit));
            }
        }
        return snapshots;
    }

    public synchronized List<TurnSnapshot> listPreTurnSnapshots(int limit) throws IOException, GitAPIException {
        return listSnapshots(limit <= 0 ? config.maxSnapshots() * 4 : limit).stream()
                .filter(snapshot -> snapshot.phase() == SnapshotPhase.PRE_TURN)
                .limit(limit <= 0 ? config.maxSnapshots() : limit)
                .toList();
    }

    /**
     * 按完整提交 ID 从独立仓库只读查找快照。不会创建目录、初始化仓库或改写 exclude，
     * 也不受 maxSnapshots 列表显示上限影响。
     */
    public synchronized Optional<TurnSnapshot> findSnapshotExact(String commitId, SnapshotPhase expectedPhase,
                                                                 String expectedTurnId) throws IOException {
        if (!config.enabled() || !isFullHexCommitId(commitId) || expectedPhase == null
                || expectedTurnId == null || expectedTurnId.isBlank()
                || expectedTurnId.chars().anyMatch(Character::isWhitespace)) {
            return Optional.empty();
        }
        Repository repository;
        try {
            repository = openReadOnlyRepository();
        } catch (IOException missing) {
            return Optional.empty();
        }
        try (repository; RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = verifyExactCommit(repository, walk, commitId, expectedPhase, expectedTurnId);
            if (commit == null) {
                return Optional.empty();
            }
            return Optional.of(toSnapshot(commit, expectedPhase, expectedTurnId));
        }
    }

    /**
     * 只读读取指定快照的完整树条目（含模式和原始内容 SHA-256）。
     * 调用方负责按恢复策略过滤受保护路径。
     */
    public synchronized SnapshotTree readSnapshotTree(String commitId, SnapshotPhase expectedPhase,
                                                       String expectedTurnId) throws IOException {
        if (!isFullHexCommitId(commitId) || expectedPhase == null || expectedTurnId == null
                || expectedTurnId.isBlank() || expectedTurnId.chars().anyMatch(Character::isWhitespace)) {
            throw new IOException("快照提交 ID、阶段或轮次 ID 无效");
        }
        if (!config.enabled()) {
            throw new IOException("快照功能已关闭");
        }
        Repository repository = openReadOnlyRepository();
        try (repository; RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = verifyExactCommit(repository, walk, commitId, expectedPhase, expectedTurnId);
            if (commit == null) {
                throw new IOException("找不到精确匹配该轮次和阶段的快照提交: " + commitId);
            }
            Map<String, SnapshotEntry> entries = new LinkedHashMap<>();
            try (TreeWalk treeWalk = new TreeWalk(repository)) {
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);
                while (treeWalk.next()) {
                    String path = treeWalk.getPathString();
                    FileMode mode = treeWalk.getFileMode(0);
                    int bits = mode.getBits();
                    ObjectId objectId = treeWalk.getObjectId(0);
                    long size = -1;
                    String sha256 = "";
                    if (mode == FileMode.REGULAR_FILE || mode == FileMode.EXECUTABLE_FILE
                            || mode == FileMode.SYMLINK) {
                        ObjectLoader loader = repository.open(objectId);
                        if (loader.getType() == org.eclipse.jgit.lib.Constants.OBJ_BLOB) {
                            size = loader.getSize();
                            try (InputStream in = loader.openStream()) {
                                sha256 = sha256(in);
                            }
                        }
                    }
                    entries.put(path, new SnapshotEntry(path, bits, objectId.name(), size, sha256));
                }
            }
            TurnSnapshot snapshot = toSnapshot(commit, expectedPhase, expectedTurnId);
            return new SnapshotTree(snapshot, java.util.Collections.unmodifiableMap(entries));
        }
    }

    /** 只读读取快照中一个已列明文件的原始字节，并核对树条目与内容摘要。 */
    public synchronized byte[] readSnapshotBytes(String commitId, SnapshotPhase expectedPhase,
                                                  String expectedTurnId, SnapshotEntry expected)
            throws IOException {
        if (expected == null || expected.path() == null) {
            throw new IOException("缺少目标文件条目");
        }
        SnapshotTree tree = readSnapshotTree(commitId, expectedPhase, expectedTurnId);
        SnapshotEntry entry = tree.entry(expected.path());
        if (entry == null || !entry.objectId().equals(expected.objectId())
                || entry.mode() != expected.mode()) {
            throw new IOException("快照树条目与请求不一致: " + expected.path());
        }
        if (!entry.regularFile()) {
            throw new IOException("仅支持恢复普通文件: " + expected.path());
        }
        try (Repository repository = openReadOnlyRepository()) {
            ObjectLoader loader = repository.open(ObjectId.fromString(entry.objectId()));
            if (loader.getType() != org.eclipse.jgit.lib.Constants.OBJ_BLOB) {
                throw new IOException("快照对象不是普通文件内容: " + expected.path());
            }
            byte[] bytes = loader.getBytes();
            String digest = sha256(bytes);
            if (!digest.equalsIgnoreCase(entry.sha256())) {
                throw new IOException("快照文件内容摘要不一致: " + expected.path());
            }
            return bytes;
        }
    }

    public synchronized RestoreResult restorePreTurn(int offset) throws IOException, GitAPIException {
        if (!config.enabled()) {
            return RestoreResult.failure("快照功能已关闭");
        }
        int normalizedOffset = Math.max(1, offset);
        List<TurnSnapshot> preTurns = listPreTurnSnapshots(Math.max(normalizedOffset, config.maxSnapshots()));
        if (preTurns.size() < normalizedOffset) {
            return RestoreResult.failure("找不到最近第 " + normalizedOffset + " 个 pre-turn 快照");
        }
        TurnSnapshot target = preTurns.get(normalizedOffset - 1);
        TurnSnapshot current = preRestoreSnapshot("restore-" + Instant.now().toEpochMilli(),
                "Before restoring " + target.shortCommitId());
        try (Git git = openGit(); Repository repository = git.getRepository()) {
            Map<String, ObjectId> targetTree = treeEntries(repository, ObjectId.fromString(target.commitId()));
            Map<String, ObjectId> currentTree = current == null
                    ? Map.of()
                    : treeEntries(repository, ObjectId.fromString(current.commitId()));
            List<String> removed = deleteTrackedFilesMissingFromTarget(currentTree, targetTree);
            List<String> restored = writeTargetTree(repository, targetTree);
            return RestoreResult.success(target.commitId(), restored, removed);
        }
    }

    public synchronized String formatStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("📸 Side-Git 快照状态\n");
        sb.append("   状态: ").append(config.enabled() ? "启用" : "关闭").append('\n');
        sb.append("   项目根: ").append(projectRoot).append('\n');
        sb.append("   Side-Git: ").append(gitDir).append('\n');
        sb.append("   最大展示/保留数: ").append(config.maxSnapshots()).append('\n');
        sb.append("   排除: ").append(String.join(", ", config.excludes())).append('\n');
        try {
            List<TurnSnapshot> snapshots = listSnapshots(1);
            if (snapshots.isEmpty()) {
                sb.append("   最近快照: 暂无");
            } else {
                TurnSnapshot latest = snapshots.get(0);
                sb.append("   最近快照: ")
                        .append(latest.phase().label())
                        .append(" ")
                        .append(latest.shortCommitId())
                        .append(" ")
                        .append(latest.createdAt());
            }
        } catch (Exception e) {
            sb.append("   最近快照: 读取失败 - ").append(e.getMessage());
        }
        return sb.toString();
    }

    public synchronized String cleanSnapshots() {
        if (!Files.exists(gitDir)) {
            return "📭 暂无 Side-Git 快照目录";
        }
        try {
            deleteRecursively(gitDir.getParent());
            return "🧹 已清理当前项目的 Side-Git 快照目录: " + gitDir.getParent();
        } catch (IOException e) {
            return "❌ 清理快照失败: " + e.getMessage();
        }
    }

    public Path gitDir() {
        return gitDir;
    }

    public Path projectRoot() {
        return projectRoot;
    }

    public SnapshotConfig config() {
        return config;
    }

    private void ensureSideRepoDoesNotAliasUserGit() throws IOException {
        Path userGit = projectRoot.resolve(".git").toAbsolutePath().normalize();
        Path side = gitDir.toAbsolutePath().normalize();
        if (side.equals(userGit) || side.startsWith(userGit)) {
            throw new IOException("Side-Git 快照目录不能与用户项目 .git 重叠");
        }
    }

    private Git openGit() throws IOException, GitAPIException {
        ensureSideRepoDoesNotAliasUserGit();
        Files.createDirectories(gitDir.getParent());
        if (!Files.exists(gitDir.resolve("config"))) {
            // JGit 在“仓库目录不在工作树直接下一层”时会向工作树写 .git 指针文件。
            // 初始化时先把工作树放在独立仓库目录的父目录（不触碰用户项目），
            // 再把 core.worktree 指回真实项目根；之后打开仓库时显式 setWorkTree。
            Path sideWorkTree = gitDir.getParent();
            if (sideWorkTree == null) {
                throw new IOException("独立快照仓库路径缺少父目录");
            }
            Git init = Git.init()
                    .setGitDir(gitDir.toFile())
                    .setDirectory(sideWorkTree.toFile())
                    .call();
            try (Repository repository = init.getRepository()) {
                StoredConfig stored = repository.getConfig();
                stored.setBoolean("core", null, "autocrlf", false);
                stored.setBoolean("core", null, "safecrlf", false);
                stored.setBoolean("core", null, "bare", false);
                stored.setString("core", null, "worktree", projectRoot.toString());
                stored.save();
            } finally {
                init.close();
            }
        }
        writeExcludeFile();
        Repository repository = new FileRepositoryBuilder()
                .setGitDir(gitDir.toFile())
                .setWorkTree(projectRoot.toFile())
                .build();
        return new Git(repository);
    }

    private Git openReadOnlyGit() throws IOException {
        if (!Files.isRegularFile(gitDir.resolve("config"))
                || !Files.exists(gitDir.resolve("HEAD"))) {
            return null;
        }
        Repository repository = openReadOnlyRepository();
        return new Git(repository);
    }

    private Repository openReadOnlyRepository() throws IOException {
        if (!Files.isDirectory(gitDir) || !Files.isRegularFile(gitDir.resolve("config"))
                || !Files.exists(gitDir.resolve("HEAD"))) {
            throw new IOException("独立快照仓库尚未初始化");
        }
        return new FileRepositoryBuilder()
                .setGitDir(gitDir.toFile())
                .setWorkTree(projectRoot.toFile())
                .setMustExist(true)
                .build();
    }

    private RevCommit verifyExactCommit(Repository repository, RevWalk walk, String commitId,
                                        SnapshotPhase expectedPhase, String expectedTurnId)
            throws IOException {
        ObjectId objectId;
        try {
            objectId = ObjectId.fromString(commitId);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        if (!repository.getObjectDatabase().has(objectId)) {
            return null;
        }
        RevCommit commit;
        try {
            commit = walk.parseCommit(objectId);
        } catch (IncorrectObjectTypeException | MissingObjectException invalid) {
            return null;
        }
        if (!commit.getId().name().equals(commitId)) {
            return null;
        }
        ObjectId headId = repository.resolve("HEAD");
        if (headId == null) {
            return null;
        }
        RevCommit head;
        try {
            head = walk.parseCommit(headId);
        } catch (IncorrectObjectTypeException | MissingObjectException missingHead) {
            return null;
        }
        if (!walk.isMergedInto(commit, head)) {
            return null;
        }
        String expectedMessage = expectedPhase.label() + " " + expectedTurnId;
        String firstLine = Optional.ofNullable(commit.getShortMessage()).orElse("");
        if (!expectedMessage.equals(firstLine)) {
            return null;
        }
        return commit;
    }

    private TurnSnapshot toSnapshot(RevCommit commit) {
        String firstLine = Optional.ofNullable(commit.getShortMessage()).orElse("");
        String[] parts = firstLine.split("\\s+", 2);
        SnapshotPhase phase = parsePhase(parts.length > 0 ? parts[0] : "");
        String turnId = parts.length > 1 ? parts[1] : "";
        return new TurnSnapshot(
                commit.getId().name(),
                phase,
                turnId,
                Instant.ofEpochSecond(commit.getCommitTime()),
                firstLine
        );
    }

    private TurnSnapshot toSnapshot(RevCommit commit, SnapshotPhase phase, String turnId) {
        return new TurnSnapshot(
                commit.getId().name(),
                phase,
                turnId,
                Instant.ofEpochSecond(commit.getCommitTime()),
                Optional.ofNullable(commit.getShortMessage()).orElse("")
        );
    }

    private SnapshotPhase parsePhase(String value) {
        for (SnapshotPhase phase : SnapshotPhase.values()) {
            if (phase.label().equals(value)) {
                return phase;
            }
        }
        return SnapshotPhase.POST_TURN;
    }

    private void writeExcludeFile() throws IOException {
        Path info = gitDir.resolve("info");
        Files.createDirectories(info);
        StringBuilder sb = new StringBuilder("# Managed by SimpleCLI side-history snapshots\n");
        Set<String> patterns = new LinkedHashSet<>();
        for (String exclude : config.excludes()) {
            if (exclude != null && !exclude.isBlank()) {
                patterns.add(exclude.trim());
            }
        }
        patterns.addAll(SnapshotPathPolicy.hardExcludePatterns(projectRoot, config));
        for (String pattern : patterns) {
            sb.append(pattern).append('\n');
        }
        Files.writeString(info.resolve("exclude"), sb.toString(), StandardCharsets.UTF_8);
    }

    /**
     * 旧快照或旧 index 里可能已经含有受保护路径、符号链接或子模块；提交前只清理
     * 独立仓库的暂存区，绝不触碰用户项目的 .git。
     */
    private void removeProtectedIndexEntries(Git git) throws IOException, GitAPIException {
        Repository repository = git.getRepository();
        List<String> unsafe = new ArrayList<>();
        org.eclipse.jgit.dircache.DirCache cache = repository.readDirCache();
        for (int i = 0; i < cache.getEntryCount(); i++) {
            org.eclipse.jgit.dircache.DirCacheEntry entry = cache.getEntry(i);
            String path = entry.getPathString();
            int mode = entry.getFileMode().getBits();
            boolean regular = mode == FileMode.REGULAR_FILE.getBits()
                    || mode == FileMode.EXECUTABLE_FILE.getBits();
            if (!regular || SnapshotPathPolicy.isExcludedFromCapture(projectRoot, config, path)
                    || SnapshotPathPolicy.isSymlinkOrReparse(projectRoot.resolve(path))) {
                unsafe.add(path);
            }
        }
        for (String path : unsafe) {
            git.rm().setCached(true).addFilepattern(path).call();
        }
    }

    private Map<String, ObjectId> treeEntries(Repository repository, ObjectId commitId) throws IOException {
        Map<String, ObjectId> entries = new LinkedHashMap<>();
        try (RevWalk walk = new RevWalk(repository)) {
            RevCommit commit = walk.parseCommit(commitId);
            try (TreeWalk treeWalk = new TreeWalk(repository)) {
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);
                while (treeWalk.next()) {
                    String path = treeWalk.getPathString();
                    if (!SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)
                            && treeWalk.getFileMode(0) == FileMode.REGULAR_FILE) {
                        entries.put(path, treeWalk.getObjectId(0));
                    }
                }
            }
        }
        return entries;
    }

    private List<String> deleteTrackedFilesMissingFromTarget(Map<String, ObjectId> currentTree,
                                                             Map<String, ObjectId> targetTree) throws IOException {
        List<String> removed = new ArrayList<>();
        for (String path : currentTree.keySet()) {
            if (targetTree.containsKey(path)
                    || SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)) {
                continue;
            }
            Path file;
            try {
                file = SnapshotPathPolicy.resolveSafe(projectRoot, path);
            } catch (IOException unsafe) {
                continue;
            }
            if (!Files.exists(file) || Files.isDirectory(file)) {
                continue;
            }
            Files.deleteIfExists(file);
            removed.add(path);
            pruneEmptyParents(file.getParent());
        }
        return removed;
    }

    private List<String> writeTargetTree(Repository repository, Map<String, ObjectId> targetTree) throws IOException {
        List<String> restored = new ArrayList<>();
        for (Map.Entry<String, ObjectId> entry : targetTree.entrySet()) {
            String path = entry.getKey();
            if (SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)) {
                continue;
            }
            Path file;
            try {
                file = SnapshotPathPolicy.resolveSafe(projectRoot, path);
            } catch (IOException unsafe) {
                continue;
            }
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            ObjectLoader loader = repository.open(entry.getValue());
            Files.write(file, loader.getBytes());
            restored.add(path);
        }
        return restored;
    }

    private void pruneEmptyParents(Path dir) throws IOException {
        Path current = dir;
        while (current != null && current.startsWith(projectRoot) && !current.equals(projectRoot)) {
            try (var stream = Files.list(current)) {
                if (stream.findAny().isPresent()) {
                    return;
                }
            }
            Files.deleteIfExists(current);
            current = current.getParent();
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root)) {
            return;
        }
        // Windows 上 Git 对象可能带只读属性或短暂文件占用；使用 JGit 的递归删除，
        // 它会清理只读标记并有限重试，仍失败才报错。
        org.eclipse.jgit.util.FileUtils.delete(root.toFile(),
                org.eclipse.jgit.util.FileUtils.RECURSIVE
                        | org.eclipse.jgit.util.FileUtils.RETRY
                        | org.eclipse.jgit.util.FileUtils.SKIP_MISSING);
    }

    private static Path normalizeProjectRoot(Path path) {
        Path root = path == null ? Path.of(System.getProperty("user.dir")) : path;
        return root.toAbsolutePath().normalize();
    }

    private static String parentKey(Path path) {
        Path parent = path.getParent();
        return parent == null ? path.toString() : parent.toString();
    }

    private static String safeTurnId(String turnId) {
        return turnId == null || turnId.isBlank() ? "turn-" + Instant.now().toEpochMilli() : turnId.trim();
    }

    private static boolean isFullHexCommitId(String value) {
        return value != null && value.length() == 40 && value.matches("[0-9a-f]{40}");
    }

    private static String hash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", bytes[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256(InputStream in) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return hex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return hex(digest.digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
