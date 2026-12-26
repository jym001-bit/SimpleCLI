package com.simplecli.snapshot;

import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionProjection;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.snapshot.SideGitManager.SnapshotEntry;
import com.simplecli.snapshot.SideGitManager.SnapshotTree;
import org.eclipse.jgit.lib.FileMode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 只读计算工作区恢复计划：只收集目标树与最近核对基准之间、沿父子路径可解释的
 * 普通文件差异，校验连续性、工具写入来源和当前磁盘状态。这里不修改任何用户文件。
 */
public final class WorkspaceRestorePlanner {
    public enum Action {
        CREATE, MODIFY, DELETE
    }

    public record FileState(boolean exists, String sha256, int mode) {
        static final FileState ABSENT = new FileState(false, "", 0);

        public static FileState of(SnapshotEntry entry) {
            if (entry == null) {
                return ABSENT;
            }
            return new FileState(true, entry.sha256(), entry.mode());
        }

        boolean sameAs(FileState other) {
            if (other == null) {
                return false;
            }
            if (!exists || !other.exists) {
                return exists == other.exists;
            }
            return mode == other.mode && sha256.equals(other.sha256);
        }
    }

    public record PlannedChange(String path, Action action, FileState before, FileState after) {
    }

    public record Plan(String operationId,
                       SessionTreeIndex.NodeRef sourceNodeRef,
                       SessionTreeIndex.SnapshotRef sourceSnapshot,
                       SessionTreeIndex.NodeRef targetRef,
                       SessionTreeIndex.SnapshotRef targetSnapshot,
                       SessionProjection.Projection projection,
                       List<PlannedChange> changes,
                       int noOpCount,
                       List<String> conflicts,
                       List<String> exclusions,
                       List<String> notes,
                       String fingerprint,
                       String fatalError) {
        public boolean executable() {
            return (fatalError == null || fatalError.isBlank())
                    && conflicts.isEmpty() && fingerprint != null && !fingerprint.isBlank();
        }

        public String previewText() {
            StringBuilder out = new StringBuilder();
            out.append("🔄 联动恢复预览（只读计算，尚未修改任何文件）\n");
            if (targetRef != null) {
                out.append("   目标节点: ")
                        .append(targetRef.sessionId()).append(':')
                        .append(SessionTreeIndex.shortId(targetRef.nodeId())).append('\n');
            }
            if (targetSnapshot != null) {
                out.append("   目标快照: 轮次 ").append(safe(targetSnapshot.turnId()))
                        .append(" · POST ").append(shortCommit(targetSnapshot.postCommitId()))
                        .append("（完整 ").append(safe(targetSnapshot.postCommitId())).append("）\n");
            }
            if (sourceNodeRef != null) {
                out.append("   当前文件基准节点: ")
                        .append(sourceNodeRef.sessionId()).append(':')
                        .append(SessionTreeIndex.shortId(sourceNodeRef.nodeId())).append('\n');
            }
            if (sourceSnapshot != null) {
                out.append("   基准快照: 轮次 ").append(safe(sourceSnapshot.turnId()))
                        .append(" · POST ").append(shortCommit(sourceSnapshot.postCommitId())).append('\n');
            }
            if (fatalError != null && !fatalError.isBlank()) {
                out.append("   ❌ ").append(fatalError).append('\n');
            }
            List<PlannedChange> creates = changes.stream()
                    .filter(change -> change.action() == Action.CREATE).toList();
            List<PlannedChange> modifies = changes.stream()
                    .filter(change -> change.action() == Action.MODIFY).toList();
            List<PlannedChange> deletes = changes.stream()
                    .filter(change -> change.action() == Action.DELETE).toList();
            out.append("   受影响清单（新增 ").append(creates.size())
                    .append(" · 修改 ").append(modifies.size())
                    .append(" · 删除 ").append(deletes.size())
                    .append(" · 无需写入 ").append(noOpCount).append("）:\n");
            for (PlannedChange change : creates) {
                out.append("     + ").append(change.path()).append('\n');
            }
            for (PlannedChange change : modifies) {
                out.append("     ~ ").append(change.path())
                        .append("  [").append(shortSha(change.before().sha256()))
                        .append(" -> ").append(shortSha(change.after().sha256())).append("]\n");
            }
            for (PlannedChange change : deletes) {
                out.append("     - ").append(change.path())
                        .append("  [删除文件，原内容 ").append(shortSha(change.before().sha256())).append("]\n");
            }
            if (!exclusions.isEmpty()) {
                out.append("   排除/受保护（不会修改或恢复）:\n");
                for (String exclusion : exclusions) {
                    out.append("     · ").append(exclusion).append('\n');
                }
            }
            if (!conflicts.isEmpty()) {
                out.append("   冲突/拒绝原因:\n");
                for (String conflict : conflicts) {
                    out.append("     ! ").append(conflict).append('\n');
                }
            }
            if (!notes.isEmpty()) {
                out.append("   说明:\n");
                for (String note : notes) {
                    out.append("     · ").append(note).append('\n');
                }
            }
            if (fingerprint != null && !fingerprint.isBlank()) {
                out.append("   计划指纹: ").append(shortCommit(fingerprint)).append('\n');
            }
            return out.toString();
        }

        private static String shortCommit(String value) {
            if (value == null || value.isBlank()) {
                return "（无）";
            }
            return value.length() <= 10 ? value : value.substring(0, 10);
        }

        private static String shortSha(String value) {
            if (value == null || value.isBlank()) {
                return "（不存在）";
            }
            return value.length() <= 10 ? value : value.substring(0, 10);
        }

        private static String safe(String value) {
            return value == null ? "" : value;
        }
    }

    private final Path projectRoot;
    private final SideGitManager manager;
    private final SnapshotConfig config;
    private final Map<String, SnapshotTree> snapshotCache = new HashMap<>();
    private final Map<String, SnapshotTree> failedSnapshotCache = new HashMap<>();

    public WorkspaceRestorePlanner(Path projectRoot, SideGitManager manager) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.manager = manager;
        this.config = manager.config();
    }

    public Plan plan(SessionTreeIndex index, SessionTreeIndex.NodeRef targetRef) throws IOException {
        return plan(index, targetRef, UUID.randomUUID().toString());
    }

    public Plan plan(SessionTreeIndex index, SessionTreeIndex.NodeRef targetRef, String operationId)
            throws IOException {
        List<String> conflicts = new ArrayList<>();
        List<String> exclusions = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        List<PlannedChange> changes = new ArrayList<>();
        int noOpCount = 0;
        String fatalError = "";

        SessionTreeIndex.TreeState state = index.state();
        SessionTreeIndex.NodeRef sourceNodeRef = state.baselineNodeRef();
        SessionTreeIndex.SnapshotRef sourceSnapshot = state.baselineSnapshot();
        SessionTreeIndex.Node targetNode = targetRef == null ? null : index.node(targetRef).orElse(null);
        SessionTreeIndex.SnapshotRef targetSnapshot = targetRef == null
                ? SessionTreeIndex.SnapshotRef.empty("缺少目标节点") : index.effectiveSnapshot(targetRef);
        SessionProjection.Projection projection = targetRef == null
                ? SessionProjection.Projection.failure("缺少目标节点") : index.project(targetRef);

        if (targetRef == null || targetNode == null) {
            fatalError = "目标节点不存在或不在当前树索引中";
        } else if (!targetNode.usable()) {
            fatalError = "目标节点不可用: " + targetNode.unavailableReason();
        } else if (projection == null || !projection.ok()) {
            fatalError = "目标节点的对话视图无法还原: "
                    + (projection == null ? "缺少投影" : projection.error());
        } else if (!state.baselineValid()) {
            fatalError = "当前没有可信的文件基准"
                    + (state.baselineReason().isBlank() ? "" : "（" + state.baselineReason() + "）")
                    + "，不能自动联动恢复；可改用 /switch " + SessionTreeIndex.shortId(targetRef.nodeId());
        } else if (sourceNodeRef == null) {
            fatalError = "缺少可信的文件基准节点（无法推导文件差异），请先执行一次本地 ReAct 轮次重新建立基准";
        } else if (!sourceSnapshot.hasPost() || !sourceSnapshot.captured() || sourceSnapshot.turnId().isBlank()) {
            fatalError = "最近核对的工作区基准快照不完整，不能自动联动恢复";
        } else if (!targetSnapshot.hasPost() || !targetSnapshot.captured() || targetSnapshot.turnId().isBlank()) {
            fatalError = "目标节点没有可核验的文件快照"
                    + (targetSnapshot.missingReason().isBlank() ? "" : "（" + targetSnapshot.missingReason() + "）")
                    + "，只能仅切换对话";
        } else if (!targetSnapshot.turnId().equals(targetNode.snapshot().turnId())
                && !targetNode.inheritedSnapshot() && !targetNode.snapshot().inherited()) {
            fatalError = "目标快照轮次与目标节点记录不一致";
        }

        SessionTreeIndex.Node sourceNode = null;
        if (fatalError.isBlank()) {
            sourceNode = index.node(sourceNodeRef).orElse(null);
            if (sourceNode == null || !sourceNode.usable()) {
                fatalError = "文件基准节点不在当前树中或不可用";
            } else if (!sameSnapshot(sourceSnapshot, index.effectiveSnapshot(sourceNodeRef))) {
                fatalError = "文件基准快照与基准节点记录不一致";
            }
        }

        List<SessionTreeIndex.Node> sourceBranch = List.of();
        List<SessionTreeIndex.Node> targetBranch = List.of();
        SessionTreeIndex.Node lca = null;
        if (fatalError.isBlank()) {
            List<SessionTreeIndex.Node> sourceAncestors = ancestorChain(index, sourceNodeRef, conflicts);
            List<SessionTreeIndex.Node> targetAncestors = ancestorChain(index, targetRef, conflicts);
            if (sourceAncestors != null && targetAncestors != null) {
                Set<SessionTreeIndex.NodeRef> targetSet = new HashSet<>();
                for (SessionTreeIndex.Node node : targetAncestors) {
                    targetSet.add(node.ref());
                }
                for (SessionTreeIndex.Node node : sourceAncestors) {
                    if (targetSet.contains(node.ref())) {
                        lca = node;
                        break;
                    }
                }
                if (lca == null) {
                    conflicts.add("基准节点与目标节点没有公共祖先，无法推导可验证的文件差异");
                } else {
                    sourceBranch = branchFromLca(sourceAncestors, lca);
                    targetBranch = branchFromLca(targetAncestors, lca);
                }
            }
        }

        Map<String, Boolean> pathTrusted = new LinkedHashMap<>();
        Set<String> candidatePaths = new LinkedHashSet<>();
        Map<String, SnapshotTree> preTreeByNode = new LinkedHashMap<>();
        Map<String, SnapshotTree> postTreeByNode = new LinkedHashMap<>();
        if (fatalError.isBlank() && conflicts.isEmpty() && lca != null) {
            verifyBranch(index, lca, sourceBranch, candidatePaths, pathTrusted,
                    preTreeByNode, postTreeByNode, conflicts, exclusions);
            verifyBranch(index, lca, targetBranch, candidatePaths, pathTrusted,
                    preTreeByNode, postTreeByNode, conflicts, exclusions);
        }

        SnapshotTree sourceTree = null;
        SnapshotTree targetTree = null;
        if (fatalError.isBlank()) {
            try {
                sourceTree = readSnapshot(sourceSnapshot, SnapshotPhase.POST_TURN,
                        sourceSnapshot.postCommitId());
                targetTree = readSnapshot(targetSnapshot, SnapshotPhase.POST_TURN,
                        targetSnapshot.postCommitId());
            } catch (IOException failure) {
                conflicts.add("读取必要快照失败: " + safe(failure.getMessage()));
            }
        }

        if (fatalError.isBlank() && conflicts.isEmpty() && sourceTree != null && targetTree != null) {
            // 目标/基准树的任何差异都必须能由路径上的轮次变化解释。
            Set<String> allPaths = new LinkedHashSet<>();
            allPaths.addAll(sourceTree.entries().keySet());
            allPaths.addAll(targetTree.entries().keySet());
            for (String path : allPaths) {
                if (candidatePaths.contains(path)) {
                    continue;
                }
                SnapshotEntry sEntry = sourceTree.entry(path);
                SnapshotEntry tEntry = targetTree.entry(path);
                if (!sameEntry(sEntry, tEntry)) {
                    if (SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)) {
                        addExclusion(exclusions, path, "受保护或排除路径");
                    } else {
                        conflicts.add("基准与目标在路径上存在无法由轮次变化解释的差异: " + path);
                    }
                }
            }
        }

        if (fatalError.isBlank() && conflicts.isEmpty() && sourceTree != null && targetTree != null) {
            List<String> sortedCandidates = new ArrayList<>(candidatePaths);
            Collections.sort(sortedCandidates);
            checkCandidatePathSafety(sortedCandidates, conflicts, exclusions);
            if (conflicts.isEmpty()) {
                for (String path : sortedCandidates) {
                    if (SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)) {
                        addExclusion(exclusions, path, "受保护或排除路径");
                        continue;
                    }
                    SnapshotEntry sEntry = sourceTree.entry(path);
                    SnapshotEntry tEntry = targetTree.entry(path);
                    FileState sState = FileState.of(sEntry);
                    FileState tState = FileState.of(tEntry);
                    if (sState.sameAs(tState)) {
                        noOpCount++;
                        continue;
                    }
                    if (!Boolean.TRUE.equals(pathTrusted.get(path))) {
                        conflicts.add("路径变化无法证明来自受控写入工具，拒绝自动恢复: " + path);
                        continue;
                    }
                    if ((sEntry != null && !sEntry.regularFile())
                            || (tEntry != null && !tEntry.regularFile())) {
                        conflicts.add("路径包含不支持或非无损的文件模式（符号链接/可执行位/子模块等）: " + path);
                        continue;
                    }
                    FileState wState = readDiskState(path, conflicts);
                    if (wState == null) {
                        continue;
                    }
                    if (wState.sameAs(tState)) {
                        noOpCount++;
                        continue;
                    }
                    if (sState.sameAs(tState)) {
                        noOpCount++;
                        continue;
                    }
                    if (!sState.exists()) {
                        if (!tState.exists()) {
                            noOpCount++;
                        } else if (!wState.exists()) {
                            changes.add(new PlannedChange(path, Action.CREATE, FileState.ABSENT, tState));
                        } else {
                            conflicts.add("目标路径已被未跟踪文件占用，拒绝覆盖: " + path);
                        }
                    } else if (tState.exists()) {
                        if (!wState.exists()) {
                            conflicts.add("目标文件已被用户删除，拒绝自动重建: " + path);
                        } else if (wState.sameAs(sState)) {
                            changes.add(new PlannedChange(path, Action.MODIFY, sState, tState));
                        } else {
                            conflicts.add("工作区文件已被手动修改，与基准和目标都不一致: " + path);
                        }
                    } else {
                        if (!wState.exists()) {
                            conflicts.add("用户已删除原文件，拒绝按基准推导删除: " + path);
                        } else if (wState.sameAs(sState)) {
                            changes.add(new PlannedChange(path, Action.DELETE, sState, FileState.ABSENT));
                        } else {
                            conflicts.add("待删除文件已被手动修改，拒绝删除: " + path);
                        }
                    }
                }
            }
        }

        Collections.sort(changes, Comparator.comparing(PlannedChange::path));
        // 再次检查路径间文件/目录冲突（例如同时新增 a 和 a/b）
        checkFileDirectoryConflicts(changes, conflicts);
        if (!conflicts.isEmpty()) {
            // 发现任何冲突时整批拒绝，不保留半份可执行计划。
            changes = List.of();
        }
        String fingerprint = "";
        if (fatalError.isBlank() && conflicts.isEmpty() && sourceTree != null && targetTree != null) {
            fingerprint = fingerprint(operationId, sourceNodeRef, sourceSnapshot, targetRef,
                    targetSnapshot, changes, noOpCount, sourceTree, targetTree);
        }
        return new Plan(operationId, sourceNodeRef, sourceSnapshot, targetRef, targetSnapshot,
                projection, List.copyOf(changes), noOpCount, List.copyOf(conflicts),
                List.copyOf(new LinkedHashSet<>(exclusions)), List.copyOf(notes),
                fingerprint, fatalError == null ? "" : fatalError);
    }

    private List<SessionTreeIndex.Node> ancestorChain(SessionTreeIndex index,
                                                      SessionTreeIndex.NodeRef ref,
                                                      List<String> conflicts) {
        List<SessionTreeIndex.Node> chain = new ArrayList<>();
        Set<SessionTreeIndex.NodeRef> seen = new HashSet<>();
        SessionTreeIndex.NodeRef current = ref;
        int depth = 0;
        while (current != null) {
            if (!seen.add(current) || depth++ > SessionTreeIndex.MAX_PATH_DEPTH) {
                conflicts.add("节点祖先链存在环或层级过深: " + ref);
                return null;
            }
            SessionTreeIndex.Node node = index.node(current).orElse(null);
            if (node == null) {
                conflicts.add("节点祖先链断链，找不到父节点: " + current);
                return null;
            }
            if (!node.usable()) {
                conflicts.add("节点祖先链包含不可用节点: " + current);
                return null;
            }
            chain.add(node);
            current = node.parentRef();
        }
        return chain;
    }

    private static List<SessionTreeIndex.Node> branchFromLca(List<SessionTreeIndex.Node> ancestors,
                                                             SessionTreeIndex.Node lca) {
        List<SessionTreeIndex.Node> branch = new ArrayList<>();
        for (SessionTreeIndex.Node node : ancestors) {
            if (node.ref().equals(lca.ref())) {
                break;
            }
            branch.add(node);
        }
        Collections.reverse(branch);
        return branch;
    }

    private void verifyBranch(SessionTreeIndex index,
                              SessionTreeIndex.Node lca,
                              List<SessionTreeIndex.Node> branch,
                              Set<String> candidatePaths,
                              Map<String, Boolean> pathTrusted,
                              Map<String, SnapshotTree> preTreeByNode,
                              Map<String, SnapshotTree> postTreeByNode,
                              List<String> conflicts,
                              List<String> exclusions) {
        SessionTreeIndex.Node parent = lca;
        for (SessionTreeIndex.Node child : branch) {
            SessionTreeIndex.SnapshotRef parentSnapshot = index.effectiveSnapshot(parent.ref());
            if (!parentSnapshot.hasPost() || !parentSnapshot.captured()) {
                conflicts.add("路径上父节点缺少可核验快照，无法确认轮次间连续性: "
                        + SessionTreeIndex.shortId(parent.ref().nodeId()));
                return;
            }
            if (child.compaction() || "branch_summary".equals(child.kind())) {
                // 空闲压缩和分支摘要都不改文件；下一个节点仍以父状态为起点核对连续性。
                parent = child;
                continue;
            }
            SessionTreeIndex.SnapshotRef childSnapshot = child.snapshot();
            if (!childSnapshot.captured() || !childSnapshot.hasPost()
                    || childSnapshot.preCommitId().isBlank()
                    || !child.turnId().equals(childSnapshot.turnId())) {
                conflicts.add("路径上节点缺少完整轮前/轮后快照: "
                        + SessionTreeIndex.shortId(child.ref().nodeId()));
                return;
            }
            SnapshotTree parentPost;
            SnapshotTree childPre;
            SnapshotTree childPost;
            try {
                parentPost = readSnapshot(parentSnapshot, SnapshotPhase.POST_TURN,
                        parentSnapshot.postCommitId());
                childPre = readSnapshot(childSnapshot, SnapshotPhase.PRE_TURN,
                        childSnapshot.preCommitId());
                childPost = readSnapshot(childSnapshot, SnapshotPhase.POST_TURN,
                        childSnapshot.postCommitId());
            } catch (IOException failure) {
                conflicts.add("缺失或无法读取必要快照（节点 " + SessionTreeIndex.shortId(child.ref().nodeId())
                        + "）: " + safe(failure.getMessage()));
                return;
            }
            String continuityPath = firstTreeDifference(parentPost, childPre);
            if (continuityPath != null) {
                conflicts.add("父节点 POST 与子节点 PRE 不连续，轮次之间可能存在外部修改（"
                        + shortPath(continuityPath) + "）");
                return;
            }
            preTreeByNode.put(child.ref().toString(), childPre);
            postTreeByNode.put(child.ref().toString(), childPost);
            Map<String, String> provenance = provenanceFor(index, child);
            Set<String> changed = changedPaths(childPre, childPost);
            for (String path : changed) {
                if (SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)) {
                    addExclusion(exclusions, path, "受保护或排除路径");
                    continue;
                }
                SnapshotEntry pre = childPre.entry(path);
                SnapshotEntry post = childPost.entry(path);
                boolean trusted = isTrustedToolWrite(pre, post, provenance);
                candidatePaths.add(path);
                Boolean previous = pathTrusted.get(path);
                pathTrusted.put(path, previous == null ? trusted : previous && trusted);
            }
            parent = child;
        }
    }

    private Map<String, String> provenanceFor(SessionTreeIndex index, SessionTreeIndex.Node node) {
        Map<String, String> provenance = new LinkedHashMap<>();
        try {
            ConversationLedger.Entry view = index.entryAt(
                    node.ref().sessionId(), node.commitSequence()).orElse(null);
            if (view == null || view.metadata() == null) {
                return provenance;
            }
            Object rawWrites = view.metadata().get("toolWrites");
            if (!(rawWrites instanceof List<?> writes)) {
                return provenance;
            }
            for (Object item : writes) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                String path = stringValue(map.get("path"));
                String sha = stringValue(map.get("sha256"));
                if (!path.isBlank() && !sha.isBlank()) {
                    provenance.put(path, sha);
                }
            }
        } catch (RuntimeException ignored) {
            // 来源记录损坏或不可读时按不可信处理
        }
        return provenance;
    }

    private static boolean isTrustedToolWrite(SnapshotEntry pre, SnapshotEntry post,
                                              Map<String, String> provenance) {
        if (post == null || !post.regularFile()) {
            return false;
        }
        if (pre != null && !pre.regularFile()) {
            return false;
        }
        String declared = provenance.get(post.path());
        return declared != null && declared.equalsIgnoreCase(post.sha256());
    }

    private SnapshotTree readSnapshot(SessionTreeIndex.SnapshotRef ref, SnapshotPhase phase,
                                      String commitId) throws IOException {
        String key = phase.name() + ":" + ref.turnId() + ":" + commitId;
        SnapshotTree cached = snapshotCache.get(key);
        if (cached != null) {
            return cached;
        }
        IOException failed = failedSnapshotCache.get(key) == null ? null : new IOException("快照读取之前已失败");
        if (failed != null) {
            throw failed;
        }
        try {
            SnapshotTree tree = manager.readSnapshotTree(commitId, phase, ref.turnId());
            snapshotCache.put(key, tree);
            return tree;
        } catch (IOException failure) {
            throw failure;
        }
    }

    private String firstTreeDifference(SnapshotTree left, SnapshotTree right) {
        Set<String> paths = new LinkedHashSet<>();
        paths.addAll(left.entries().keySet());
        paths.addAll(right.entries().keySet());
        for (String path : paths) {
            if (SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)) {
                continue;
            }
            if (!sameEntry(left.entry(path), right.entry(path))) {
                return path;
            }
        }
        return null;
    }

    private static Set<String> changedPaths(SnapshotTree pre, SnapshotTree post) {
        Set<String> changed = new LinkedHashSet<>();
        Set<String> paths = new LinkedHashSet<>();
        paths.addAll(pre.entries().keySet());
        paths.addAll(post.entries().keySet());
        for (String path : paths) {
            if (!sameEntry(pre.entry(path), post.entry(path))) {
                changed.add(path);
            }
        }
        return changed;
    }

    private static boolean sameEntry(SnapshotEntry left, SnapshotEntry right) {
        if (left == null || right == null) {
            return left == right;
        }
        return left.mode() == right.mode() && left.sha256().equals(right.sha256());
    }

    private void checkCandidatePathSafety(List<String> paths, List<String> conflicts,
                                          List<String> exclusions) {
        Map<String, String> caseFold = new HashMap<>();
        for (String path : paths) {
            if (SnapshotPathPolicy.isExcludedFromRestore(projectRoot, config, path)) {
                continue;
            }
            String problem = SnapshotPathPolicy.validateRelativePath(path);
            if (!problem.isEmpty()) {
                conflicts.add("路径不安全: " + problem);
                continue;
            }
            String folded = SnapshotPathPolicy.caseFold(path);
            String previous = caseFold.putIfAbsent(folded, path);
            if (previous != null && !previous.equals(path)) {
                conflicts.add("路径存在大小写别名碰撞: " + previous + " / " + path);
            }
            String caseConflict = findCaseMismatch(path);
            if (!caseConflict.isEmpty()) {
                conflicts.add(caseConflict);
            }
        }
    }

    private String findCaseMismatch(String relative) {
        String[] segments = relative.split("/");
        Path current = projectRoot;
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                boolean exact = false;
                boolean alias = false;
                try (var stream = Files.list(current)) {
                    for (Path entry : (Iterable<Path>) stream::iterator) {
                        String name = entry.getFileName().toString();
                        if (name.equals(segment)) {
                            exact = true;
                        } else if (name.equalsIgnoreCase(segment)) {
                            alias = true;
                        }
                    }
                } catch (IOException ignored) {
                    // 读取目录失败时按后续存在性检查处理；不据此放行越界路径。
                }
                if (alias && !exact) {
                    return "磁盘目录中存在大小写不一致的别名路径: " + relative;
                }
                if (alias && exact) {
                    return "磁盘目录中存在大小写冲突的同名路径: " + relative;
                }
            }
            Path next = current.resolve(segment);
            if (!Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                // 后面的目录尚不存在，不需要继续检查。
                return "";
            }
            if (i < segments.length - 1 && !Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                return "父路径被普通文件或特殊对象占用: " + relative;
            }
            current = next;
        }
        return "";
    }

    private FileState readDiskState(String relative, List<String> conflicts) {
        Path target;
        try {
            target = SnapshotPathPolicy.resolveSafe(projectRoot, relative);
        } catch (IOException unsafe) {
            conflicts.add("路径不安全或包含符号链接/目录联接: " + safe(unsafe.getMessage()));
            return null;
        }
        boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (!exists) {
            return FileState.ABSENT;
        }
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            conflicts.add("目录与目标文件冲突，拒绝覆盖或删除: " + relative);
            return null;
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            conflicts.add("目标不是普通文件（特殊文件/链接/子模块）: " + relative);
            return null;
        }
        if (hasPosixExecuteBit(target)) {
            conflicts.add("文件带可执行位，无法无损恢复: " + relative);
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(target);
            return new FileState(true, sha256(bytes), FileMode.REGULAR_FILE.getBits());
        } catch (IOException failure) {
            conflicts.add("读取工作区文件失败: " + relative);
            return null;
        }
    }

    private static boolean hasPosixExecuteBit(Path path) {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path);
            return permissions.contains(PosixFilePermission.OWNER_EXECUTE)
                    || permissions.contains(PosixFilePermission.GROUP_EXECUTE)
                    || permissions.contains(PosixFilePermission.OTHERS_EXECUTE);
        } catch (UnsupportedOperationException | IOException ignored) {
            return false;
        }
    }

    private static void checkFileDirectoryConflicts(List<PlannedChange> changes, List<String> conflicts) {
        Map<String, String> foldedPaths = new HashMap<>();
        for (PlannedChange change : changes) {
            foldedPaths.put(change.path().toLowerCase(Locale.ROOT), change.path());
        }
        for (PlannedChange change : changes) {
            String[] segments = change.path().split("/");
            StringBuilder prefix = new StringBuilder();
            for (int i = 0; i < segments.length - 1; i++) {
                if (i > 0) {
                    prefix.append('/');
                }
                prefix.append(segments[i]);
                String parent = foldedPaths.get(prefix.toString().toLowerCase(Locale.ROOT));
                if (parent != null && !parent.equals(change.path())) {
                    conflicts.add("恢复清单中文件与目录路径冲突: " + parent + " 与 " + change.path());
                    break;
                }
            }
        }
    }

    private static String fingerprint(String operationId,
                                      SessionTreeIndex.NodeRef sourceNodeRef,
                                      SessionTreeIndex.SnapshotRef sourceSnapshot,
                                      SessionTreeIndex.NodeRef targetRef,
                                      SessionTreeIndex.SnapshotRef targetSnapshot,
                                      List<PlannedChange> changes,
                                      int noOpCount,
                                      SnapshotTree sourceTree,
                                      SnapshotTree targetTree) {
        StringBuilder canonical = new StringBuilder();
        canonical.append("workspace-restore-plan-v1\n");
        canonical.append("sourceNode=").append(sourceNodeRef).append('\n');
        canonical.append("sourcePre=").append(sourceSnapshot.preCommitId()).append('\n');
        canonical.append("sourcePost=").append(sourceSnapshot.postCommitId()).append('\n');
        canonical.append("targetNode=").append(targetRef).append('\n');
        canonical.append("targetTurn=").append(targetSnapshot.turnId()).append('\n');
        canonical.append("targetPre=").append(targetSnapshot.preCommitId()).append('\n');
        canonical.append("targetPost=").append(targetSnapshot.postCommitId()).append('\n');
        canonical.append("noOp=").append(noOpCount).append('\n');
        for (PlannedChange change : changes) {
            canonical.append("change=").append(change.action()).append('|').append(change.path())
                    .append('|').append(change.before().exists()).append('|').append(change.before().sha256())
                    .append('|').append(change.before().mode())
                    .append('|').append(change.after().exists()).append('|').append(change.after().sha256())
                    .append('|').append(change.after().mode()).append('\n');
        }
        return sha256(canonical.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void addExclusion(List<String> exclusions, String path, String reason) {
        String line = reason + ": " + path;
        if (!exclusions.contains(line)) {
            exclusions.add(line);
        }
    }

    private static boolean sameSnapshot(SessionTreeIndex.SnapshotRef left,
                                        SessionTreeIndex.SnapshotRef right) {
        if (left == null || right == null) {
            return false;
        }
        return left.turnId().equals(right.turnId())
                && left.preCommitId().equals(right.preCommitId())
                && left.postCommitId().equals(right.postCommitId())
                && left.captured() == right.captured();
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String shortPath(String path) {
        return path == null ? "" : (path.length() <= 60 ? path : path.substring(0, 60) + "…");
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ');
    }

    public static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(bytes);
            StringBuilder hex = new StringBuilder(hashed.length * 2);
            for (byte b : hashed) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
