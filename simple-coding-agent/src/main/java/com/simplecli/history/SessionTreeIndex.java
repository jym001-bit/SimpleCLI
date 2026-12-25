package com.simplecli.history;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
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
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 树形会话索引：从追加式日志建立节点、父子关系和当前选择，所有路径遍历都用迭代实现。
 *
 * <p>节点身份是（来源会话 ID + 随机节点 ID）。普通轮次只在日志里保存原始消息区间，
 * 不复制整份对话；视图由 {@link SessionProjection} 沿目标路径重建。
 */
public final class SessionTreeIndex {
    public static final int TREE_VERSION = 1;
    public static final int MAX_IMPORT_FILES = 64;
    public static final int MAX_IMPORT_DEPTH = 16;
    public static final int MAX_PATH_DEPTH = 2048;

    public record NodeRef(String sessionId, String nodeId) {
        public NodeRef {
            if (sessionId == null || sessionId.isBlank() || nodeId == null || nodeId.isBlank()) {
                throw new IllegalArgumentException("节点引用缺少会话或节点 ID");
            }
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("sessionId", sessionId);
            map.put("nodeId", nodeId);
            return map;
        }

        public static NodeRef fromMap(Object value) {
            if (!(value instanceof Map<?, ?> map)) {
                return null;
            }
            Object session = map.get("sessionId");
            Object node = map.get("nodeId");
            if (session == null || node == null) {
                return null;
            }
            String s = String.valueOf(session).trim();
            String n = String.valueOf(node).trim();
            if (s.isEmpty() || n.isEmpty()) {
                return null;
            }
            return new NodeRef(s, n);
        }

        @Override
        public String toString() {
            return sessionId + ":" + nodeId;
        }
    }

    /**
     * 绑定到某个树节点的独立 Git 快照引用。turnId 与完整提交 ID 一起核对，
     * 不从最近 N 条快照或提交时间推断。
     */
    public record SnapshotRef(String turnId, String preCommitId, String postCommitId,
                              boolean captured, String missingReason, boolean inherited) {
        public SnapshotRef {
            turnId = turnId == null ? "" : turnId.trim();
            preCommitId = preCommitId == null ? "" : preCommitId.trim();
            postCommitId = postCommitId == null ? "" : postCommitId.trim();
            missingReason = missingReason == null ? "" : missingReason.trim();
        }

        public static SnapshotRef empty(String reason) {
            return new SnapshotRef("", "", "", false, reason, false);
        }

        public boolean hasPost() {
            return !postCommitId.isEmpty();
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("turnId", turnId);
            map.put("preCommitId", preCommitId);
            map.put("postCommitId", postCommitId);
            map.put("captured", captured);
            map.put("missingReason", missingReason);
            map.put("inherited", inherited);
            return map;
        }

        public static SnapshotRef fromMap(Object value, String fallbackReason) {
            if (!(value instanceof Map<?, ?> map)) {
                return empty(fallbackReason);
            }
            return new SnapshotRef(
                    stringValue(map.get("turnId")),
                    stringValue(map.get("preCommitId")),
                    stringValue(map.get("postCommitId")),
                    booleanValue(map.get("captured"), false),
                    stringValue(map.get("missingReason")),
                    booleanValue(map.get("inherited"), false));
        }
    }

    public record Node(
            NodeRef ref,
            NodeRef parentRef,
            String kind,
            String turnId,
            long createdAtMillis,
            long startSequence,
            long commitSequence,
            Long baseCheckpointSequence,
            String title,
            SnapshotRef snapshot,
            boolean inheritedSnapshot,
            String unavailableReason,
            boolean imported,
            boolean legacyRoot
    ) {
        public boolean usable() {
            return unavailableReason == null || unavailableReason.isBlank();
        }

        public boolean compaction() {
            return "compaction".equals(kind);
        }
    }

    public record TreeState(
            NodeRef selectedRef,
            SnapshotRef baselineSnapshot,
            NodeRef baselineNodeRef,
            boolean baselineValid,
            String baselineReason,
            String selectionUnavailableReason
    ) {
    }

    private final boolean available;
    private final String unavailableReason;
    private final String primarySessionId;
    private final Path primaryFile;
    private final Path historyDir;
    private final String projectPath;
    private final Map<String, List<ConversationLedger.Entry>> entriesBySession;
    private final Map<String, String> unavailableSessions;
    private final Map<NodeRef, Node> nodes;
    private final Map<NodeRef, List<Node>> children;
    private final List<Node> roots;
    private final Set<NodeRef> cycleNodes;
    private final NodeRef selectedRef;
    private final String selectionUnavailableReason;
    private final SnapshotRef baselineSnapshot;
    private final NodeRef baselineNodeRef;
    private final boolean baselineValid;
    private final String baselineReason;
    private final boolean tailTruncated;
    private final List<String> warnings;

    private SessionTreeIndex(boolean available, String unavailableReason, String primarySessionId,
                             Path primaryFile, Path historyDir, String projectPath,
                             Map<String, List<ConversationLedger.Entry>> entriesBySession,
                             Map<String, String> unavailableSessions,
                             Map<NodeRef, Node> nodes,
                             Map<NodeRef, List<Node>> children, List<Node> roots,
                             Set<NodeRef> cycleNodes, NodeRef selectedRef,
                             String selectionUnavailableReason, SnapshotRef baselineSnapshot,
                             NodeRef baselineNodeRef, boolean baselineValid, String baselineReason,
                             boolean tailTruncated, List<String> warnings) {
        this.available = available;
        this.unavailableReason = unavailableReason == null ? "" : unavailableReason;
        this.primarySessionId = primarySessionId;
        this.primaryFile = primaryFile;
        this.historyDir = historyDir;
        this.projectPath = projectPath;
        this.entriesBySession = entriesBySession;
        this.unavailableSessions = unavailableSessions;
        this.nodes = nodes;
        this.children = children;
        this.roots = roots;
        this.cycleNodes = cycleNodes;
        this.selectedRef = selectedRef;
        this.selectionUnavailableReason = selectionUnavailableReason == null ? "" : selectionUnavailableReason;
        this.baselineSnapshot = baselineSnapshot;
        this.baselineNodeRef = baselineNodeRef;
        this.baselineValid = baselineValid;
        this.baselineReason = baselineReason == null ? "" : baselineReason;
        this.tailTruncated = tailTruncated;
        this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
    }

    public static SessionTreeIndex disabled(String reason) {
        return new SessionTreeIndex(false, reason, "", null, null, "", Map.of(), Map.of(),
                Map.of(), Map.of(), List.of(), Set.of(), null, reason,
                SnapshotRef.empty(reason), null, false, reason, false, List.of());
    }

    public static SessionTreeIndex load(ConversationLedger ledger) throws IOException {
        if (ledger == null || !ledger.isEnabled() || ledger.file() == null) {
            return disabled("会话记录已关闭，无法使用会话树和联动恢复");
        }
        Path file = ledger.file();
        Path rawDir = file.getParent();
        return loadFile(file, ledger.sessionId(), rawDir == null ? null : rawDir.getParent());
    }

    /**
     * 只读加载一个日志文件以及它通过 resume 记录引用、且在固定序号上界内的来源会话。
     */
    public static SessionTreeIndex loadFile(Path sessionFile, String sessionId, Path historyDir)
            throws IOException {
        if (sessionFile == null || sessionId == null || !Files.isRegularFile(sessionFile)) {
            return disabled("会话记录文件不存在");
        }
        Path rawDir = sessionFile.toAbsolutePath().normalize().getParent();
        Path controlledHistory = historyDir == null ? rawDir : historyDir.toAbsolutePath().normalize();
        List<String> warnings = new ArrayList<>();
        Map<String, String> unavailableSessions = new LinkedHashMap<>();
        Map<String, List<ConversationLedger.Entry>> entriesBySession = new LinkedHashMap<>();
        Map<String, Long> bounds = new LinkedHashMap<>();
        Map<String, Integer> depths = new LinkedHashMap<>();

        ConversationLedger.TreeRead primaryRead = ConversationLedger.readEntriesForTree(sessionFile);
        List<ConversationLedger.Entry> primaryEntries = validateSessionEntries(sessionId,
                primaryRead.entries(), true);
        entriesBySession.put(sessionId, primaryEntries);
        bounds.put(sessionId, Long.MAX_VALUE);
        depths.put(sessionId, 0);
        String projectPath = projectPathFrom(primaryEntries);
        if (projectPath.isEmpty()) {
            warnings.add("日志缺少 CLI 会话起始记录，跨项目导入会被拒绝");
        }

        // 广度优先发现来源会话，每个来源只按记录的上界读取一次，防止无限递归/环。
        Deque<String> pending = new ArrayDeque<>();
        pending.add(sessionId);
        Set<String> processed = new HashSet<>();
        while (!pending.isEmpty()) {
            String current = pending.removeFirst();
            if (!processed.add(current)) {
                continue;
            }
            List<ConversationLedger.Entry> currentEntries = entriesBySession.get(current);
            if (currentEntries == null) {
                continue;
            }
            for (ConversationLedger.Entry entry : currentEntries) {
                if (!ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                        || !"resume".equals(entry.source()) || entry.metadata() == null) {
                    continue;
                }
                String sourceSession = stringValue(entry.metadata().get("sourceSessionId"));
                if (sourceSession.isEmpty()) {
                    sourceSession = stringValue(entry.metadata().get("resumedFrom"));
                }
                Long bound = longObject(entry.metadata().get("sourceLastSequence"));
                if (sourceSession.isEmpty() || bound == null || bound < 0) {
                    continue; // 旧版 resume 检查点没有树来源上界，不新建不可信导入
                }
                if (sourceSession.equals(sessionId) || sourceSession.equals(current)) {
                    warnings.add("忽略指向自身会话的 resume 来源: " + sourceSession);
                    continue;
                }
                if (entriesBySession.containsKey(sourceSession)) {
                    continue;
                }
                if (processed.contains(sourceSession)) {
                    continue;
                }
                int depth = depths.getOrDefault(current, 0) + 1;
                if (depth > MAX_IMPORT_DEPTH) {
                    unavailableSessions.putIfAbsent(sourceSession, "来源会话导入层级过深");
                    continue;
                }
                if (entriesBySession.size() >= MAX_IMPORT_FILES) {
                    unavailableSessions.putIfAbsent(sourceSession, "来源会话文件数量超过上限");
                    continue;
                }
                String loadError = null;
                Path sourceFile = resolveControlledSessionFile(rawDir, controlledHistory, sourceSession);
                List<ConversationLedger.Entry> loaded = null;
                if (sourceFile == null) {
                    loadError = "来源会话 ID 不合法或越出历史目录";
                } else if (!Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(sourceFile)) {
                    loadError = "来源会话文件不存在或不是普通文件";
                } else {
                    try {
                        ConversationLedger.TreeRead sourceRead =
                                ConversationLedger.readEntriesForTree(sourceFile);
                        if (sourceRead.tailTruncated()) {
                            warnings.add("来源会话 " + sourceSession + " 尾部不完整，已读到最后一个完整记录");
                        }
                        List<ConversationLedger.Entry> bounded = new ArrayList<>();
                        for (ConversationLedger.Entry e : sourceRead.entries()) {
                            if (e.sequence() <= bound) {
                                bounded.add(e);
                            }
                        }
                        if (!isCliProjectSession(bounded, projectPath)) {
                            loadError = "来源会话不属于当前项目的 CLI 渠道";
                        } else {
                            loaded = validateSessionEntries(sourceSession, bounded, false);
                        }
                    } catch (IOException | RuntimeException failure) {
                        loadError = "来源会话不可读: " + failure.getMessage();
                    }
                }
                if (loaded == null) {
                    unavailableSessions.put(sourceSession, loadError == null ? "来源会话不可用" : loadError);
                    warnings.add("来源会话 " + sourceSession + " 不可用: " + loadError);
                    continue;
                }
                entriesBySession.put(sourceSession, loaded);
                bounds.put(sourceSession, bound);
                depths.put(sourceSession, depth);
                pending.add(sourceSession);
            }
        }

        Map<NodeRef, Node> nodes = new LinkedHashMap<>();
        Map<NodeRef, List<ConversationLedger.Entry>> ranges = new LinkedHashMap<>();
        Set<NodeRef> duplicateRefs = new HashSet<>();
        Map<NodeRef, String> buildErrors = new HashMap<>();
        for (Map.Entry<String, List<ConversationLedger.Entry>> session : entriesBySession.entrySet()) {
            String sid = session.getKey();
            List<ConversationLedger.Entry> entries = session.getValue();
            buildNodes(sid, sessionId, entries, nodes, duplicateRefs, buildErrors, warnings);
        }
        // 成功的 tree_switch 检查点可能同时表达一个以原目标为父的摘要子节点：
        // 摘要消息和选择写在同一条严格追加记录里，检查点没写成功就不会有孤立摘要节点。
        for (Map.Entry<String, List<ConversationLedger.Entry>> session : entriesBySession.entrySet()) {
            buildBranchSummaryNodes(session.getKey(), sessionId, session.getValue(), nodes, warnings);
        }

        // 旧日志（没有任何树提交事件）导入成一个只读的旧会话根节点，不伪造 Git 关联。
        for (Map.Entry<String, List<ConversationLedger.Entry>> session : entriesBySession.entrySet()) {
            String sid = session.getKey();
            List<ConversationLedger.Entry> entries = session.getValue();
            boolean hasTreeEvent = entries.stream().anyMatch(SessionTreeIndex::isTreeEvent);
            if (hasTreeEvent) {
                continue;
            }
            try {
                SessionResume.RestoredConversation restored = SessionResume.rebuild(sid, entries);
                if (restored.messages().isEmpty()) {
                    continue;
                }
                String nodeId = UUID.nameUUIDFromBytes(
                        ("simplecli-legacy:" + sid).getBytes(StandardCharsets.UTF_8)).toString();
                NodeRef ref = new NodeRef(sid, nodeId);
                Node legacy = new Node(ref, null, "legacy", "", lastTimestamp(entries),
                        0L, lastSequence(entries) + 1L, null,
                        sanitizeTitle(restored.lastQuestion()),
                        SnapshotRef.empty("旧会话没有树形快照绑定"), false, null,
                        !sid.equals(sessionId), true);
                nodes.putIfAbsent(ref, legacy);
            } catch (RuntimeException failure) {
                warnings.add("旧会话 " + sid + " 无法建立只读根节点: " + failure.getMessage());
            }
        }

        // 重复节点 ID 全部拒绝，不用后写覆盖先写。
        for (NodeRef duplicate : duplicateRefs) {
            Node original = nodes.get(duplicate);
            if (original != null) {
                nodes.put(duplicate, withUnavailable(original, "节点 ID 在日志中重复"));
            }
        }
        for (Map.Entry<NodeRef, String> error : buildErrors.entrySet()) {
            Node original = nodes.get(error.getKey());
            if (original != null) {
                nodes.put(error.getKey(), withUnavailable(original, error.getValue()));
            }
        }

        for (Node node : new ArrayList<>(nodes.values())) {
            if (node.parentRef() != null && !nodes.containsKey(node.parentRef())) {
                if (node.parentRef().sessionId().equals(node.ref().sessionId())) {
                    nodes.put(node.ref(), withUnavailable(node, "父节点缺失或已失效"));
                } else if (!hasBoundaryCheckpoint(entriesBySession.get(node.ref().sessionId()),
                        node.startSequence(), node.parentRef())) {
                    nodes.put(node.ref(), withUnavailable(node, "父节点缺失且缺少跨会话基准检查点"));
                } else {
                    warnings.add("节点 " + shortId(node.ref().nodeId())
                            + " 的来源历史不可用，仅保留已复制的恢复检查点");
                }
            }
        }

        Set<NodeRef> cycleNodes = detectCycles(nodes);
        for (NodeRef cycle : cycleNodes) {
            Node original = nodes.get(cycle);
            if (original != null && original.usable()) {
                nodes.put(cycle, withUnavailable(original, "父子引用成环"));
            }
        }
        // 同一会话内父节点失效会阻断后代；跨会话边界若有检查点则仍可用已复制视图。
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Node node : new ArrayList<>(nodes.values())) {
                if (!node.usable() || node.parentRef() == null) {
                    continue;
                }
                if (node.parentRef().sessionId().equals(node.ref().sessionId())) {
                    Node parent = nodes.get(node.parentRef());
                    if (parent != null && !parent.usable()) {
                        nodes.put(node.ref(), withUnavailable(node, "祖先节点不可用"));
                        changed = true;
                    }
                }
            }
        }

        if (cycleNodes.isEmpty() && nodes.size() > 0) {
            // detectCycles 也返回所有位于环上的节点。
        }

        // 按父引用建子索引；父不在已加载集合里时作为独立树根显示，方便定位缺失来源。
        Map<NodeRef, List<Node>> children = new LinkedHashMap<>();
        List<Node> roots = new ArrayList<>();
        for (Node node : nodes.values()) {
            if (node.parentRef() != null && nodes.containsKey(node.parentRef())
                    && !cycleNodes.contains(node.ref()) && !cycleNodes.contains(node.parentRef())) {
                children.computeIfAbsent(node.parentRef(), key -> new ArrayList<>()).add(node);
            } else {
                roots.add(node);
            }
        }
        Comparator<Node> order = Comparator.comparingLong(Node::createdAtMillis)
                .thenComparing(node -> node.ref().nodeId());
        roots.sort(order);
        for (List<Node> list : children.values()) {
            list.sort(order);
        }

        // 只从当前会话日志重放当前选择和最近核对过的工作区基准。
        StateReplay replay = replayState(primaryEntries, nodes);
        String selectionReason = "";
        if (replay.selectedRef != null) {
            Node selected = nodes.get(replay.selectedRef);
            if (selected == null) {
                // 缺失来源时允许保留复制检查点里的选择，但标明不可导航。
                if (!hasSelectionCheckpoint(primaryEntries, replay.selectedRef)) {
                    selectionReason = "当前选择的节点在可用历史中不存在";
                }
            } else if (!selected.usable()) {
                selectionReason = selected.unavailableReason();
            }
        }

        return new SessionTreeIndex(true, "", sessionId, sessionFile, controlledHistory,
                projectPath, entriesBySession, unavailableSessions, nodes, children, roots,
                cycleNodes, replay.selectedRef, selectionReason, replay.baselineSnapshot,
                replay.baselineNodeRef, replay.baselineValid, replay.baselineReason,
                primaryRead.tailTruncated(), warnings);
    }

    private static List<ConversationLedger.Entry> validateSessionEntries(
            String sessionId, List<ConversationLedger.Entry> entries, boolean primary) throws IOException {
        List<ConversationLedger.Entry> valid = new ArrayList<>(entries.size());
        long previous = Long.MIN_VALUE;
        for (ConversationLedger.Entry entry : entries) {
            if (entry == null) {
                if (primary) throw new IOException("会话记录包含空记录: " + sessionId);
                throw new IOException("来源会话包含空记录");
            }
            if (entry.sessionId() != null && !entry.sessionId().isBlank()
                    && !sessionId.equals(entry.sessionId())) {
                if (primary) {
                    throw new IOException("会话记录里的 sessionId 与日志文件不一致: " + entry.sessionId());
                }
                throw new IOException("来源会话记录的 sessionId 不一致");
            }
            if (entry.sequence() <= previous) {
                if (primary) {
                    throw new IOException("会话记录序号重复或倒序: sequence=" + entry.sequence());
                }
                throw new IOException("来源会话序号重复或倒序");
            }
            previous = entry.sequence();
            valid.add(entry);
        }
        return List.copyOf(valid);
    }

    private static void buildNodes(String sessionId, String primarySessionId, List<ConversationLedger.Entry> entries,
                                   Map<NodeRef, Node> nodes, Set<NodeRef> duplicateRefs,
                                   Map<NodeRef, String> buildErrors, List<String> warnings) {
        Map<Long, ConversationLedger.Entry> bySequence = new HashMap<>();
        for (ConversationLedger.Entry entry : entries) {
            bySequence.put(entry.sequence(), entry);
        }
        for (ConversationLedger.Entry entry : entries) {
            if (!ConversationLedger.TURN_COMMITTED_EVENT.equals(entry.event())) {
                continue;
            }
            Map<String, Object> meta = entry.metadata() == null ? Map.of() : entry.metadata();
            String nodeId = stringValue(meta.get("nodeId"));
            if (nodeId.isEmpty()) {
                warnings.add("忽略缺少 nodeId 的 turn_committed 记录: session=" + sessionId
                        + ", sequence=" + entry.sequence());
                continue;
            }
            NodeRef ref = new NodeRef(sessionId, nodeId);
            if (nodes.containsKey(ref)) {
                duplicateRefs.add(ref);
                continue;
            }
            NodeRef parentRef = NodeRef.fromMap(meta.get("parentRef"));
            if (meta.get("parentRef") != null && parentRef == null) {
                buildErrors.put(ref, "父节点引用格式无效");
            }
            Long startBoxed = longObject(meta.get("startSequence"));
            long startSequence = startBoxed == null ? -1L : startBoxed;
            long commitSequence = entry.sequence();
            String rangeError = null;
            if (startSequence < 0 || startSequence >= commitSequence) {
                rangeError = "消息区间越界";
            } else if (!bySequence.containsKey(startSequence)) {
                rangeError = "消息区间起点缺失";
            }
            String kind = stringValue(meta.get("kind"));
            if (kind.isEmpty()) {
                kind = "turn";
            }
            Long baseCheckpointSequence = longObject(meta.get("baseCheckpointSequence"));
            SnapshotRef snapshot = SnapshotRef.fromMap(meta.get("snapshot"), "缺少快照绑定信息");
            boolean inherited = booleanValue(meta.get("inheritedSnapshot"), snapshot.inherited());
            if (inherited && snapshot.missingReason().isEmpty()) {
                snapshot = new SnapshotRef(snapshot.turnId(), snapshot.preCommitId(),
                        snapshot.postCommitId(), snapshot.captured(), "继承父节点快照（未重新捕获）", true);
            }
            String title = findUserTitle(bySequence, entries, startSequence, commitSequence);
            Node node = new Node(ref, parentRef, kind, stringValue(meta.get("turnId")),
                    entry.timestamp(), startSequence, commitSequence, baseCheckpointSequence,
                    title, snapshot, inherited, rangeError, !sessionId.equals(primarySessionId),
                    false);
            nodes.put(ref, node);
        }
    }

    private static void buildBranchSummaryNodes(String sessionId, String primarySessionId,
                                                List<ConversationLedger.Entry> entries,
                                                Map<NodeRef, Node> nodes, List<String> warnings) {
        for (ConversationLedger.Entry entry : entries) {
            if (!ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                    || !"tree_switch".equals(entry.source()) || entry.metadata() == null) {
                continue;
            }
            Object raw = entry.metadata().get("branchSummary");
            if (!(raw instanceof Map<?, ?> summaryMeta)) {
                continue;
            }
            String nodeId = stringValue(summaryMeta.get("nodeId"));
            NodeRef targetRef = NodeRef.fromMap(summaryMeta.get("targetRef"));
            if (nodeId.isEmpty() || targetRef == null) {
                warnings.add("忽略缺少摘要节点或原目标引用的 tree_switch 记录: session=" + sessionId
                        + ", sequence=" + entry.sequence());
                continue;
            }
            NodeRef ref = new NodeRef(sessionId, nodeId);
            if (nodes.containsKey(ref)) {
                warnings.add("忽略重复的分支摘要节点: " + shortId(nodeId));
                continue;
            }
            NodeRef sourceRef = NodeRef.fromMap(summaryMeta.get("sourceRef"));
            String title = sourceRef == null ? "离开分支摘要"
                    : "离开分支摘要（来自 " + shortId(sourceRef.nodeId()) + "）";
            Node node = new Node(ref, targetRef, "branch_summary",
                    "summary-" + nodeId, entry.timestamp(),
                    entry.sequence(), entry.sequence(), null,
                    sanitizeTitle(title),
                    SnapshotRef.empty("摘要节点不改文件，继承原目标节点快照"), true, null,
                    !sessionId.equals(primarySessionId), false);
            nodes.put(ref, node);
        }
    }

    private static String findUserTitle(Map<Long, ConversationLedger.Entry> bySequence,
                                        List<ConversationLedger.Entry> entries,
                                        long startSequence, long commitSequence) {
        String title = "";
        for (ConversationLedger.Entry entry : entries) {
            if (entry.sequence() < startSequence || entry.sequence() >= commitSequence) {
                continue;
            }
            if ("user_input".equals(entry.source()) && entry.message() != null
                    && "user".equals(entry.message().role())) {
                String content = entry.message().content();
                if (content != null && !content.isBlank()) {
                    title = content;
                }
            }
        }
        return sanitizeTitle(title);
    }

    private static StateReplay replayState(List<ConversationLedger.Entry> entries,
                                           Map<NodeRef, Node> nodes) {
        NodeRef selected = null;
        SnapshotRef baseline = SnapshotRef.empty("还没有核对过工作区快照");
        NodeRef baselineNode = null;
        boolean baselineValid = false;
        String baselineReason = "还没有核对过工作区快照";
        for (ConversationLedger.Entry entry : entries) {
            Map<String, Object> meta = entry.metadata() == null ? Map.of() : entry.metadata();
            if (ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())) {
                if ("tree_switch".equals(entry.source())) {
                    NodeRef target = NodeRef.fromMap(meta.get("selectedRef"));
                    if (target != null) {
                        selected = target;
                    }
                    String mode = stringValue(meta.get("mode"));
                    if ("workspace".equals(mode)) {
                        Object baselineValue = meta.get("workspaceBaseline");
                        if (baselineValue instanceof Map<?, ?> baselineMap) {
                            SnapshotRef snap = SnapshotRef.fromMap(baselineMap.get("snapshot"),
                                    "联动切换缺少工作区快照");
                            NodeRef baseNode = NodeRef.fromMap(baselineMap.get("nodeRef"));
                            baseline = snap;
                            baselineNode = baseNode;
                            baselineValid = snap.hasPost();
                            baselineReason = baselineValid ? "" : "联动切换缺少可核验快照";
                        } else {
                            baselineValid = false;
                            baselineReason = "联动切换缺少工作区基准记录";
                        }
                    }
                } else if ("resume".equals(entry.source())) {
                    NodeRef target = NodeRef.fromMap(meta.get("selectedRef"));
                    if (target != null) {
                        selected = target;
                    }
                }
            } else if (ConversationLedger.HISTORY_CLEAR_EVENT.equals(entry.event())) {
                selected = null;
            } else if (ConversationLedger.TURN_COMMITTED_EVENT.equals(entry.event())) {
                String nodeId = stringValue(meta.get("nodeId"));
                NodeRef ref = nodeId.isEmpty() ? null : new NodeRef(entry.sessionId(), nodeId);
                if (ref == null) {
                    continue;
                }
                Node node = nodes.get(ref);
                if (node == null) {
                    continue;
                }
                selected = ref;
                if ("compaction".equals(node.kind())) {
                    continue; // 空闲压缩不改工作区，保留原先的核对基准
                }
                SnapshotRef snap = node.snapshot();
                if (Boolean.TRUE.equals(meta.get("legacyRestore"))) {
                    baselineValid = false;
                    baselineReason = "旧快照恢复入口使原工作区基准失效，下一次联动恢复需重新核验";
                    continue;
                }
                if (snap.hasPost() && snap.captured()) {
                    baseline = snap;
                    baselineNode = ref;
                    baselineValid = true;
                    baselineReason = "";
                } else {
                    baseline = snap;
                    baselineNode = ref;
                    baselineValid = false;
                    baselineReason = snap.missingReason().isBlank()
                            ? "本轮没有可核验的轮后快照" : snap.missingReason();
                }
            } else if (ConversationLedger.WORKSPACE_BASELINE_INVALIDATED_EVENT.equals(entry.event())) {
                baselineValid = false;
                baselineReason = stringValue(meta.get("reason"));
                if (baselineReason.isEmpty()) {
                    baselineReason = "原工作区基准已失效，需要下一轮重新核验";
                }
            }
        }
        return new StateReplay(selected, baseline, baselineNode, baselineValid, baselineReason);
    }

    private record StateReplay(NodeRef selectedRef, SnapshotRef baselineSnapshot,
                               NodeRef baselineNodeRef, boolean baselineValid,
                               String baselineReason) {
    }

    private static boolean hasBoundaryCheckpoint(List<ConversationLedger.Entry> entries,
                                                 long beforeSequence, NodeRef parentRef) {
        if (entries == null || parentRef == null) {
            return false;
        }
        for (int i = entries.size() - 1; i >= 0; i--) {
            ConversationLedger.Entry entry = entries.get(i);
            if (entry.sequence() >= beforeSequence) {
                continue;
            }
            if (!ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                    || entry.metadata() == null) {
                continue;
            }
            String source = entry.source();
            if (!"resume".equals(source) && !"tree_switch".equals(source)) {
                continue;
            }
            NodeRef selected = NodeRef.fromMap(entry.metadata().get("selectedRef"));
            if (parentRef.equals(selected)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSelectionCheckpoint(List<ConversationLedger.Entry> entries,
                                                  NodeRef ref) {
        for (ConversationLedger.Entry entry : entries) {
            if (!ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                    || entry.metadata() == null) {
                continue;
            }
            if ("resume".equals(entry.source()) || "tree_switch".equals(entry.source())) {
                if (ref.equals(NodeRef.fromMap(entry.metadata().get("selectedRef")))) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean isTreeSession(List<ConversationLedger.Entry> entries) {
        for (ConversationLedger.Entry entry : entries) {
            if (isTreeEvent(entry)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTreeEvent(ConversationLedger.Entry entry) {
        if (ConversationLedger.TURN_COMMITTED_EVENT.equals(entry.event())
                || ConversationLedger.TURN_STARTED_EVENT.equals(entry.event())) {
            return true;
        }
        if (ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                && entry.metadata() != null) {
            return entry.metadata().containsKey("treeVersion")
                    || entry.metadata().containsKey("selectedRef")
                    || entry.metadata().containsKey("operationId");
        }
        return false;
    }

    private static boolean isCliProjectSession(List<ConversationLedger.Entry> entries,
                                               String expectedProject) {
        String normalizedExpected = normalizePath(expectedProject);
        int inspected = 0;
        for (ConversationLedger.Entry entry : entries) {
            if (inspected++ >= 5) {
                break;
            }
            if (ConversationLedger.SESSION_START_EVENT.equals(entry.event())
                    && entry.metadata() != null) {
                String channel = stringValue(entry.metadata().get("channel"));
                String project = normalizePath(stringValue(entry.metadata().get("projectPath")));
                return "cli".equals(channel) && !normalizedExpected.isEmpty()
                        && normalizedExpected.equals(project);
            }
        }
        return false;
    }

    private static Path resolveControlledSessionFile(Path rawDir, Path historyDir, String sessionId) {
        if (rawDir == null || sessionId == null || !sessionId.matches("[A-Za-z0-9._-]+")
                || sessionId.equals(".") || sessionId.equals("..")) {
            return null;
        }
        Path rawAbsolute = rawDir.toAbsolutePath().normalize();
        Path candidate = rawAbsolute.resolve(sessionId + ".jsonl").normalize();
        if (!candidate.getParent().equals(rawAbsolute)) {
            return null;
        }
        try {
            Path controlledReal = Files.exists(historyDir)
                    ? historyDir.toRealPath() : historyDir.toAbsolutePath().normalize();
            Path rawReal = Files.exists(rawAbsolute) ? rawAbsolute.toRealPath() : rawAbsolute;
            if (!rawReal.startsWith(controlledReal)) {
                return null;
            }
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                Path real = candidate.toRealPath();
                if (!real.getParent().equals(rawReal) || Files.isSymbolicLink(candidate)) {
                    return null;
                }
            } else if (Files.isSymbolicLink(candidate)) {
                return null;
            }
        } catch (IOException e) {
            return null;
        }
        return candidate;
    }

    private static Set<NodeRef> detectCycles(Map<NodeRef, Node> nodes) {
        Set<NodeRef> cycle = new LinkedHashSet<>();
        Map<NodeRef, Integer> state = new HashMap<>(); // 0 unvisited, 1 visiting, 2 done
        for (NodeRef start : nodes.keySet()) {
            if (state.getOrDefault(start, 0) != 0) {
                continue;
            }
            List<NodeRef> path = new ArrayList<>();
            Map<NodeRef, Integer> indexInPath = new HashMap<>();
            NodeRef current = start;
            while (current != null && nodes.containsKey(current)) {
                int st = state.getOrDefault(current, 0);
                if (st == 2) {
                    break;
                }
                if (st == 1 || indexInPath.containsKey(current)) {
                    int begin = indexInPath.getOrDefault(current, 0);
                    for (int i = begin; i < path.size(); i++) {
                        cycle.add(path.get(i));
                    }
                    break;
                }
                state.put(current, 1);
                indexInPath.put(current, path.size());
                path.add(current);
                Node node = nodes.get(current);
                current = node == null ? null : node.parentRef();
            }
            for (NodeRef ref : path) {
                state.put(ref, 2);
            }
        }
        return cycle;
    }

    private static Node withUnavailable(Node node, String reason) {
        return new Node(node.ref(), node.parentRef(), node.kind(), node.turnId(),
                node.createdAtMillis(), node.startSequence(), node.commitSequence(),
                node.baseCheckpointSequence(), node.title(), node.snapshot(),
                node.inheritedSnapshot(), reason, node.imported(), node.legacyRoot());
    }

    public boolean available() {
        return available;
    }

    public String unavailableReason() {
        return unavailableReason;
    }

    public String primarySessionId() {
        return primarySessionId;
    }

    public Path primaryFile() {
        return primaryFile;
    }

    public Path historyDir() {
        return historyDir;
    }

    public String projectPath() {
        return projectPath;
    }

    public boolean tailTruncated() {
        return tailTruncated;
    }

    public List<String> warnings() {
        return warnings;
    }

    public Map<String, String> unavailableSessions() {
        return Collections.unmodifiableMap(unavailableSessions);
    }

    public Map<NodeRef, Node> nodes() {
        return Collections.unmodifiableMap(nodes);
    }

    public List<Node> children(NodeRef parentRef) {
        return List.copyOf(children.getOrDefault(parentRef, List.of()));
    }

    public List<Node> roots() {
        return List.copyOf(roots);
    }

    public Optional<Node> node(NodeRef ref) {
        return Optional.ofNullable(nodes.get(ref));
    }

    public Optional<ConversationLedger.Entry> entryAt(String sessionId, long sequence) {
        List<ConversationLedger.Entry> entries = entriesBySession.get(sessionId);
        if (entries == null) {
            return Optional.empty();
        }
        for (ConversationLedger.Entry entry : entries) {
            if (entry.sequence() == sequence) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    public List<ConversationLedger.Entry> entriesForSession(String sessionId) {
        return List.copyOf(entriesBySession.getOrDefault(sessionId, List.of()));
    }

    public Map<String, List<ConversationLedger.Entry>> entriesBySession() {
        return Collections.unmodifiableMap(entriesBySession);
    }

    public TreeState state() {
        return new TreeState(selectedRef, baselineSnapshot, baselineNodeRef,
                baselineValid, baselineReason, selectionUnavailableReason);
    }

    public NodeRef selectedRef() {
        return selectedRef;
    }

    /** 找到节点实际可用的快照；空闲压缩节点继承父节点快照但不冒充重新捕获。 */
    public SnapshotRef effectiveSnapshot(NodeRef ref) {
        Node current = ref == null ? null : nodes.get(ref);
        Set<NodeRef> seen = new HashSet<>();
        while (current != null && seen.add(current.ref())) {
            SnapshotRef snap = current.snapshot();
            if (snap.hasPost()) {
                return snap;
            }
            if (!current.inheritedSnapshot()) {
                return snap;
            }
            current = current.parentRef() == null ? null : nodes.get(current.parentRef());
        }
        return SnapshotRef.empty("找不到可用的节点快照");
    }

    /** 严格按完整或唯一前缀解析节点 ID。 */
    public NodeRef resolve(String selector) {
        if (selector == null || selector.isBlank()) {
            throw new TreeResolutionException("请提供节点 ID");
        }
        String value = selector.trim().toLowerCase(java.util.Locale.ROOT);
        List<NodeRef> matches = new ArrayList<>();
        for (NodeRef ref : nodes.keySet()) {
            if (matchesSelector(ref, value)) {
                matches.add(ref);
            }
        }
        if (matches.isEmpty()) {
            throw new TreeResolutionException(selector.trim().length() < 4
                    ? "节点 ID 前缀至少需要 4 位或输入完整 ID: " + selector
                    : "找不到节点: " + selector);
        }
        if (matches.size() > 1) {
            throw new TreeResolutionException("节点短 ID 有歧义: " + selector
                    + "（匹配 " + matches.size() + " 个节点，请输入更长的前缀或完整 ID）");
        }
        NodeRef matched = matches.get(0);
        Node node = nodes.get(matched);
        if (node != null && !node.usable()) {
            throw new TreeResolutionException("节点 " + selector + " 不可用: "
                    + node.unavailableReason());
        }
        return matched;
    }

    private static boolean matchesSelector(NodeRef ref, String selector) {
        String nodeId = ref.nodeId().toLowerCase(java.util.Locale.ROOT);
        String compact = nodeId.replace("-", "");
        String compactSelector = selector.replace("-", "");
        if (nodeId.equals(selector) || compact.equals(compactSelector)) {
            return true;
        }
        if (selector.length() < 4) {
            return false;
        }
        return nodeId.startsWith(selector) || compact.startsWith(compactSelector);
    }

    public String shortId(NodeRef ref) {
        String compact = ref.nodeId().replace("-", "").toLowerCase(java.util.Locale.ROOT);
        int length = Math.min(8, compact.length());
        while (length < compact.length()) {
            boolean collision = false;
            String prefix = compact.substring(0, length);
            for (NodeRef other : nodes.keySet()) {
                if (other.equals(ref)) continue;
                if (other.nodeId().replace("-", "").toLowerCase(java.util.Locale.ROOT).startsWith(prefix)) {
                    collision = true;
                    break;
                }
            }
            if (!collision) {
                break;
            }
            length++;
        }
        return compact.substring(0, Math.max(4, Math.min(length, compact.length())));
    }

    public static String shortId(String nodeId) {
        String compact = nodeId.replace("-", "").toLowerCase(java.util.Locale.ROOT);
        return compact.substring(0, Math.min(8, compact.length()));
    }

    public SessionProjection.Projection project(NodeRef ref) {
        return SessionProjection.project(this, ref);
    }

    public List<Node> pathTo(NodeRef target) {
        if (target == null) {
            return List.of();
        }
        List<Node> path = new ArrayList<>();
        Set<NodeRef> seen = new HashSet<>();
        NodeRef current = target;
        int depth = 0;
        while (current != null && depth++ < MAX_PATH_DEPTH) {
            Node node = nodes.get(current);
            if (node == null) {
                break;
            }
            if (!seen.add(current)) {
                throw new TreeResolutionException("节点路径存在环: " + target);
            }
            path.add(node);
            current = node.parentRef();
        }
        Collections.reverse(path);
        return path;
    }

    public String displayTitle(Node node) {
        if (node == null) {
            return "（无标题）";
        }
        Set<NodeRef> seen = new HashSet<>();
        Node current = node;
        int depth = 0;
        while (current != null && depth++ < MAX_PATH_DEPTH && seen.add(current.ref())) {
            if (current.title() != null && !current.title().isBlank()) {
                return current.title();
            }
            current = current.parentRef() == null ? null : nodes.get(current.parentRef());
        }
        return node.legacyRoot() ? "（旧会话）" : "（未命名）";
    }

    public static String sanitizeTitle(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ")
                .replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
                .replaceAll("\\s+", " ").trim();
        // 避免把输入里偶然粘贴的常见密钥/长 token 原样显示在树里。
        cleaned = cleaned.replaceAll("(?i)((?:api[_-]?key|token|secret|password)\\s*[=:]\\s*)\\S+", "$1***");
        cleaned = cleaned.replaceAll("\\b(?:sk|ghp|gho|glpat)-[A-Za-z0-9_-]{8,}\\b", "***");
        int max = 80;
        if (cleaned.codePointCount(0, cleaned.length()) > max) {
            int end = cleaned.offsetByCodePoints(0, max);
            cleaned = cleaned.substring(0, end) + "…";
        }
        return cleaned;
    }

    private static String projectPathFrom(List<ConversationLedger.Entry> entries) {
        for (int i = 0; i < Math.min(entries.size(), 5); i++) {
            ConversationLedger.Entry entry = entries.get(i);
            if (ConversationLedger.SESSION_START_EVENT.equals(entry.event())
                    && entry.metadata() != null) {
                String channel = stringValue(entry.metadata().get("channel"));
                String project = stringValue(entry.metadata().get("projectPath"));
                if ("cli".equals(channel) && !project.isBlank()) {
                    return normalizePath(project);
                }
            }
        }
        return "";
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        try {
            return Path.of(path).toAbsolutePath().normalize().toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static long lastTimestamp(List<ConversationLedger.Entry> entries) {
        long value = 0L;
        for (ConversationLedger.Entry entry : entries) {
            value = Math.max(value, entry.timestamp());
        }
        return value;
    }

    private static long lastSequence(List<ConversationLedger.Entry> entries) {
        long value = 0L;
        for (ConversationLedger.Entry entry : entries) {
            value = Math.max(value, entry.sequence());
        }
        return value;
    }

    static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    static boolean booleanValue(Object value, boolean fallback) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value).trim().toLowerCase(java.util.Locale.ROOT);
        if ("true".equals(text) || "1".equals(text) || "yes".equals(text)) {
            return true;
        }
        if ("false".equals(text) || "0".equals(text) || "no".equals(text)) {
            return false;
        }
        return fallback;
    }

    static Long longObject(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public static final class TreeResolutionException extends RuntimeException {
        public TreeResolutionException(String message) {
            super(message);
        }
    }
}
