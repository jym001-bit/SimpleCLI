package com.simplecli.history;

import com.simplecli.llm.LlmClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 树形会话的提交入口：所有树事件都通过严格追加写入，失败时不会假装成功。
 * 当前内存会话只维护一份 conversationHistory，本类不保留第二份长期消息副本。
 */
public final class TreeSession {
    private final ConversationLedger ledger;
    private final Path projectRoot;
    private volatile boolean dirty;
    private volatile long handledFailures;
    private volatile String blockedReason = "";
    private final java.util.Set<String> uncertainOperations = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public TreeSession(ConversationLedger ledger, Path projectRoot) {
        this.ledger = ledger == null ? ConversationLedger.disabled() : ledger;
        this.projectRoot = projectRoot;
    }

    public record TurnStart(boolean started, String reason, String turnId, String nodeId,
                            SessionTreeIndex.NodeRef parentRef, long startSequence,
                            Long baseCheckpointSequence, long failuresAtStart) {
        static TurnStart rejected(String reason) {
            return new TurnStart(false, reason, "", "", null, -1L, null, 0L);
        }
    }

    public record CompleteResult(boolean committed, String reason,
                                 SessionTreeIndex.NodeRef node,
                                 SessionTreeIndex.SnapshotRef snapshot) {
        public boolean snapshotMissing() {
            return snapshot == null || !snapshot.hasPost();
        }
    }

    public record SwitchCheckpoint(boolean success, String reason, String operationId,
                                   SessionTreeIndex.NodeRef targetRef,
                                   SessionProjection.Projection projection) {
    }

    public enum OperationLookup {
        FOUND, NOT_FOUND, UNREADABLE
    }

    public record ToolWrite(String path, String sha256, long size) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("path", path);
            map.put("sha256", sha256);
            map.put("size", size);
            return map;
        }
    }

    /**
     * 分支切换时可选生成的摘要。nodeId 是挂在原目标节点下的独立摘要子节点 ID，
     * 摘要文本随同一条 tree_switch 检查点一起持久化，检查点失败时不会留下孤立摘要。
     */
    public record BranchSummary(String nodeId, SessionTreeIndex.NodeRef sourceRef,
                                String summary, boolean truncated) {
    }

    public record ResumePlan(String sourceSessionId, long sourceLastSequence,
                             SessionTreeIndex.NodeRef targetRef,
                             SessionProjection.Projection projection, String message) {
    }

    public boolean available() {
        return ledger != null && ledger.isEnabled() && ledger.file() != null
                && blockedReason.isEmpty();
    }

    public String unavailableReason() {
        if (blockedReason != null && !blockedReason.isBlank()) {
            return blockedReason;
        }
        if (ledger == null || !ledger.isEnabled() || ledger.file() == null) {
            return "会话记录已关闭，无法使用会话树";
        }
        return "";
    }

    public ConversationLedger ledger() {
        return ledger;
    }

    public Path historyDirectory() {
        return ledger.file() == null ? null : ledger.file().getParent();
    }

    public void markDirty(String reason) {
        dirty = true;
    }

    public boolean dirty() {
        return dirty;
    }

    public void markClean() {
        dirty = false;
        handledFailures = ledger == null ? 0L : ledger.writeFailures();
    }

    public void block(String reason) {
        blockedReason = reason == null || reason.isBlank() ? "会话树暂不可用" : reason;
    }

    public SessionTreeIndex loadIndex() throws IOException {
        if (ledger == null || !ledger.isEnabled() || ledger.file() == null) {
            return SessionTreeIndex.disabled(unavailableReason());
        }
        return SessionTreeIndex.load(ledger);
    }

    /** 把当前实际对话（不含 system）规范化为检查点里保存的消息。 */
    public static List<LlmClient.Message> viewForCheckpoint(List<LlmClient.Message> history) {
        if (history == null) {
            return List.of();
        }
        List<LlmClient.Message> normalized = new ArrayList<>();
        for (LlmClient.Message message : history) {
            if (message == null || "system".equals(message.role())) {
                continue;
            }
            normalized.add(message.withoutImageContent());
        }
        return normalized;
    }

    /**
     * 开始一轮树形任务：可选写严格基准检查点，再严格追加 turn_started。
     * 基准检查点只在本轮失败残留、日志写失败或状态不一致时写入，正常轮次不复制整份历史。
     */
    public TurnStart beginTurn(String turnId, String nodeId, List<LlmClient.Message> currentView,
                               boolean externalContext) {
        if (!available()) {
            return TurnStart.rejected(unavailableReason());
        }
        if (turnId == null || turnId.isBlank() || nodeId == null || nodeId.isBlank()) {
            return TurnStart.rejected("缺少轮次或节点 ID");
        }
        try {
            SessionTreeIndex index = loadIndex();
            if (!index.available()) {
                return TurnStart.rejected(index.unavailableReason());
            }
            SessionTreeIndex.NodeRef selected = index.selectedRef();
            List<LlmClient.Message> view = currentView == null ? List.of() : currentView;
            boolean needsRebase = dirty || ledger.writeFailures() > handledFailures;
            if (selected == null && !view.isEmpty()) {
                needsRebase = true;
            }
            if (selected != null) {
                SessionTreeIndex.Node selectedNode = index.nodes().get(selected);
                if (selectedNode != null && !selectedNode.usable()) {
                    return TurnStart.rejected("当前选中的节点不可用: "
                            + selectedNode.unavailableReason());
                }
                if (selectedNode == null) {
                    SessionProjection.Projection currentProjection = index.project(selected);
                    if (!currentProjection.ok()) {
                        return TurnStart.rejected("当前选中的节点不可用: " + currentProjection.error());
                    }
                }
            }
            if (hasUncommittedTurnStarted(index)) {
                needsRebase = true;
            }
            if (!dirty && ledger.writeFailures() == 0) {
                // 正常路径不做昂贵的整段对比，日志追加失败会通过 writeFailures 计数触发补齐。
            }
            Long baseSequence = null;
            long startSequence;
            if (needsRebase) {
                Map<String, Object> baseMeta = new LinkedHashMap<>();
                baseMeta.put("treeVersion", SessionTreeIndex.TREE_VERSION);
                baseMeta.put("turnId", turnId);
                baseMeta.put("nodeId", nodeId);
                baseMeta.put("reason", "rebase_before_turn");
                baseMeta.put("externalContext", externalContext);
                baseMeta.put("messages", viewForCheckpointFromView(view));
                baseSequence = ledger.appendEventStrictReturningSequence(
                        ConversationLedger.VIEW_CHECKPOINT_EVENT, "react", "agent",
                        "turn_checkpoint", baseMeta);
            }
            Map<String, Object> started = new LinkedHashMap<>();
            started.put("treeVersion", SessionTreeIndex.TREE_VERSION);
            started.put("turnId", turnId);
            started.put("nodeId", nodeId);
            if (selected != null) {
                started.put("parentRef", selected.toMap());
            }
            if (baseSequence != null) {
                started.put("baseCheckpointSequence", baseSequence);
            }
            long turnStartedSequence = ledger.appendEventStrictReturningSequence(
                    ConversationLedger.TURN_STARTED_EVENT, "react", "agent", "tree", started);
            startSequence = baseSequence != null ? baseSequence : turnStartedSequence;
            return new TurnStart(true, "", turnId, nodeId, selected, startSequence,
                    baseSequence, ledger.writeFailures());
        } catch (IOException | RuntimeException failure) {
            return TurnStart.rejected("无法写入树形轮次开始记录: " + failure.getMessage());
        }
    }

    private boolean failuresSinceStart(SessionTreeIndex index) {
        // 任何追加失败都可能让内存与日志分歧；writeFailures 自进程启动累计，
        // 只要大于 0 就按需要补基准检查点处理（成本只发生异常之后）。
        return ledger.writeFailures() > 0;
    }

    private boolean hasUncommittedTurnStarted(SessionTreeIndex index) {
        for (ConversationLedger.Entry entry : index.entriesForSession(ledger.sessionId())) {
            if (ConversationLedger.TURN_STARTED_EVENT.equals(entry.event())
                    && entry.metadata() != null) {
                String nodeId = String.valueOf(entry.metadata().get("nodeId"));
                if (!index.nodes().containsKey(
                        new SessionTreeIndex.NodeRef(ledger.sessionId(), nodeId))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 完成一轮：只有完成结果且工具消息配对完整时才发布节点并选中。
     * 原始追加写失败时，先补一条严格检查点，再提交节点；提交追加结果不明时按 nodeId 重新读取判定。
     */
    public CompleteResult completeTurn(TurnStart start, List<LlmClient.Message> currentView,
                                       boolean completed, boolean externalContext,
                                       SessionTreeIndex.SnapshotRef snapshot,
                                       boolean legacyRestoreDuringTurn) {
        return completeTurn(start, currentView, completed, externalContext, snapshot,
                legacyRestoreDuringTurn, List.of());
    }

    public CompleteResult completeTurn(TurnStart start, List<LlmClient.Message> currentView,
                                       boolean completed, boolean externalContext,
                                       SessionTreeIndex.SnapshotRef snapshot,
                                       boolean legacyRestoreDuringTurn,
                                       List<ToolWrite> toolWrites) {
        if (start == null || !start.started()) {
            return new CompleteResult(false, start == null ? "轮次未开始" : start.reason(),
                    null, snapshot);
        }
        if (!completed) {
            dirty = true;
            return new CompleteResult(false, "轮次未完成，不发布可切换节点", null, snapshot);
        }
        try {
            List<LlmClient.Message> normalized = SessionProjection.normalizeMessages(
                    currentView == null ? List.of() : currentView);
            SessionProjection.validateToolPairing(normalized);
            if (normalized.isEmpty()) {
                dirty = true;
                return new CompleteResult(false, "本轮没有可恢复的对话消息", null, snapshot);
            }
            SessionTreeIndex.SnapshotRef safeSnapshot = normalizeSnapshot(start.turnId(), snapshot);
            if (ledger.writeFailures() > start.failuresAtStart()) {
                Map<String, Object> fallback = new LinkedHashMap<>();
                fallback.put("treeVersion", SessionTreeIndex.TREE_VERSION);
                fallback.put("turnId", start.turnId());
                fallback.put("nodeId", start.nodeId());
                fallback.put("reason", "write_failure_recovery");
                fallback.put("externalContext", externalContext);
                fallback.put("messages", viewForCheckpointFromView(normalized));
                ledger.appendEventStrictReturningSequence(
                        ConversationLedger.VIEW_CHECKPOINT_EVENT, "react", "agent",
                        "turn_checkpoint", fallback);
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("treeVersion", SessionTreeIndex.TREE_VERSION);
            metadata.put("nodeId", start.nodeId());
            metadata.put("turnId", start.turnId());
            metadata.put("kind", "turn");
            metadata.put("startSequence", start.startSequence());
            if (start.parentRef() != null) {
                metadata.put("parentRef", start.parentRef().toMap());
            }
            if (start.baseCheckpointSequence() != null) {
                metadata.put("baseCheckpointSequence", start.baseCheckpointSequence());
            }
            metadata.put("snapshot", safeSnapshot.toMap());
            metadata.put("inheritedSnapshot", safeSnapshot.inherited());
            metadata.put("externalContext", externalContext);
            metadata.put("legacyRestore", legacyRestoreDuringTurn);
            if (toolWrites != null && !toolWrites.isEmpty()) {
                List<Map<String, Object>> writes = new ArrayList<>();
                for (ToolWrite write : toolWrites) {
                    if (write != null && write.path() != null && !write.path().isBlank()) {
                        writes.add(write.toMap());
                    }
                }
                if (!writes.isEmpty()) {
                    metadata.put("toolWrites", writes);
                }
            }
            try {
                ledger.appendEventStrict(ConversationLedger.TURN_COMMITTED_EVENT,
                        "react", "agent", "tree", metadata);
            } catch (IOException ambiguous) {
                if (!committedNodeExists(start.nodeId())) {
                    dirty = true;
                    return new CompleteResult(false,
                            "无法写入轮次提交记录: " + ambiguous.getMessage(),
                            null, safeSnapshot);
                }
                // 记录可能已经落盘：重新读取确认后按成功处理，不能盲目重试或补偿。
            }
            dirty = false;
            handledFailures = ledger.writeFailures();
            return new CompleteResult(true, "", new SessionTreeIndex.NodeRef(ledger.sessionId(),
                    start.nodeId()), safeSnapshot);
        } catch (IOException | RuntimeException failure) {
            dirty = true;
            return new CompleteResult(false, "提交轮次失败: " + failure.getMessage(), null, snapshot);
        }
    }

    private static SessionTreeIndex.SnapshotRef normalizeSnapshot(
            String turnId, SessionTreeIndex.SnapshotRef snapshot) {
        if (snapshot == null) {
            return new SessionTreeIndex.SnapshotRef(turnId, "", "", false,
                    "本轮未捕获快照", false);
        }
        if (!snapshot.captured() || !snapshot.hasPost()) {
            String reason = snapshot.missingReason().isBlank() ? "本轮快照不可用" : snapshot.missingReason();
            return new SessionTreeIndex.SnapshotRef(turnId, snapshot.preCommitId(),
                    snapshot.postCommitId(), false, reason, snapshot.inherited());
        }
        if (!turnId.equals(snapshot.turnId())) {
            return new SessionTreeIndex.SnapshotRef(turnId, "", "", false,
                    "快照轮次与本轮不一致，已拒绝绑定", false);
        }
        return snapshot;
    }

    private boolean committedNodeExists(String nodeId) {
        try {
            ConversationLedger.TreeRead read =
                    ConversationLedger.readEntriesForTree(ledger.file());
            for (ConversationLedger.Entry entry : read.entries()) {
                if (ConversationLedger.TURN_COMMITTED_EVENT.equals(entry.event())
                        && entry.metadata() != null
                        && nodeId.equals(String.valueOf(entry.metadata().get("nodeId")))
                        && ledger.sessionId().equals(entry.sessionId())) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    public OperationLookup findOperation(String operationId, String event, String source) {
        if (operationId == null || operationId.isBlank() || ledger == null
                || ledger.file() == null) {
            return OperationLookup.NOT_FOUND;
        }
        try {
            ConversationLedger.TreeRead read =
                    ConversationLedger.readEntriesForTree(ledger.file());
            for (ConversationLedger.Entry entry : read.entries()) {
                if (!event.equals(entry.event()) || entry.metadata() == null) {
                    continue;
                }
                if (source != null && !source.equals(entry.source())) {
                    continue;
                }
                if (operationId.equals(String.valueOf(entry.metadata().get("operationId")))) {
                    return OperationLookup.FOUND;
                }
            }
            return OperationLookup.NOT_FOUND;
        } catch (IOException e) {
            return OperationLookup.UNREADABLE;
        }
    }

    public boolean operationUncertain(String operationId) {
        return operationId != null && uncertainOperations.contains(operationId);
    }

    /**
     * 严格登记恢复开始事件；追加报错时按 operationId 重新读取区分已落盘、未落盘和不可判断。
     */
    public OperationLookup appendWorkspaceRestoreStarted(String operationId,
                                                         SessionTreeIndex.NodeRef targetRef,
                                                         SessionTreeIndex.NodeRef sourceRef,
                                                         SessionTreeIndex.SnapshotRef targetSnapshot,
                                                         String backupCommitId,
                                                         List<String> paths) {
        if (!available()) {
            return OperationLookup.UNREADABLE;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("treeVersion", SessionTreeIndex.TREE_VERSION);
        metadata.put("operationId", operationId);
        if (targetRef != null) {
            metadata.put("targetRef", targetRef.toMap());
        }
        if (sourceRef != null) {
            metadata.put("sourceRef", sourceRef.toMap());
        }
        if (targetSnapshot != null) {
            metadata.put("targetSnapshot", targetSnapshot.toMap());
        }
        metadata.put("backupCommitId", backupCommitId == null ? "" : backupCommitId);
        metadata.put("paths", paths == null ? List.of() : List.copyOf(paths));
        try {
            ledger.appendEventStrict(ConversationLedger.WORKSPACE_RESTORE_STARTED_EVENT,
                    "react", "agent", "workspace_restore", metadata);
            return OperationLookup.FOUND;
        } catch (IOException ambiguous) {
            OperationLookup lookup = findOperation(operationId,
                    ConversationLedger.WORKSPACE_RESTORE_STARTED_EVENT, "workspace_restore");
            if (lookup == OperationLookup.UNREADABLE) {
                uncertainOperations.add(operationId);
                block("恢复开始记录写入结果不确定，已暂停树形操作: " + ambiguous.getMessage());
            }
            return lookup;
        } catch (RuntimeException failure) {
            uncertainOperations.add(operationId);
            block("恢复开始记录写入异常，已暂停树形操作: " + failure.getMessage());
            return OperationLookup.UNREADABLE;
        }
    }

    public OperationLookup appendWorkspaceRestoreAborted(String operationId, String reason) {
        if (!available()) {
            return OperationLookup.UNREADABLE;
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("treeVersion", SessionTreeIndex.TREE_VERSION);
        metadata.put("operationId", operationId);
        metadata.put("reason", reason == null || reason.isBlank() ? "恢复未完成并已补偿" : reason);
        try {
            ledger.appendEventStrict(ConversationLedger.WORKSPACE_RESTORE_ABORTED_EVENT,
                    "react", "agent", "workspace_restore", metadata);
            return OperationLookup.FOUND;
        } catch (IOException ambiguous) {
            OperationLookup lookup = findOperation(operationId,
                    ConversationLedger.WORKSPACE_RESTORE_ABORTED_EVENT, "workspace_restore");
            if (lookup == OperationLookup.UNREADABLE) {
                uncertainOperations.add(operationId);
                block("恢复中止记录写入结果不确定，已暂停树形操作: " + ambiguous.getMessage());
            }
            return lookup;
        } catch (RuntimeException failure) {
            uncertainOperations.add(operationId);
            block("恢复中止记录写入异常，已暂停树形操作: " + failure.getMessage());
            return OperationLookup.UNREADABLE;
        }
    }

    /**
     * 空闲手动压缩成功后附加一个继承父节点快照的节点，标明未重新捕获。
     * 父节点和压缩前状态仍然保留，兄弟分支不受影响。
     */
    public CompleteResult commitIdleCompaction(long checkpointSequence,
                                               List<LlmClient.Message> currentView,
                                               boolean externalContext) {
        if (!available()) {
            return new CompleteResult(false, unavailableReason(), null, null);
        }
        try {
            SessionTreeIndex index = loadIndex();
            SessionTreeIndex.NodeRef parent = index.selectedRef();
            if (parent == null || !index.node(parent).map(SessionTreeIndex.Node::usable).orElse(false)) {
                return new CompleteResult(false, "当前没有可附加压缩节点的会话选择", null, null);
            }
            SessionTreeIndex.SnapshotRef inherited =
                    index.effectiveSnapshot(parent);
            SessionTreeIndex.SnapshotRef compactionSnapshot = new SessionTreeIndex.SnapshotRef(
                    inherited.turnId(), inherited.preCommitId(), inherited.postCommitId(),
                    false, "继承父节点快照（未重新捕获）", true);
            if (!inherited.hasPost()) {
                compactionSnapshot = new SessionTreeIndex.SnapshotRef("", "", "", false,
                        "父节点没有可用快照，压缩节点仅能恢复对话", true);
            }
            String nodeId = UUID.randomUUID().toString();
            String turnId = "compaction-" + UUID.randomUUID();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("treeVersion", SessionTreeIndex.TREE_VERSION);
            metadata.put("nodeId", nodeId);
            metadata.put("turnId", turnId);
            metadata.put("kind", "compaction");
            metadata.put("startSequence", checkpointSequence);
            metadata.put("parentRef", parent.toMap());
            metadata.put("snapshot", compactionSnapshot.toMap());
            metadata.put("inheritedSnapshot", true);
            metadata.put("externalContext", externalContext);
            metadata.put("legacyRestore", false);
            try {
                ledger.appendEventStrict(ConversationLedger.TURN_COMMITTED_EVENT,
                        "react", "agent", "tree", metadata);
            } catch (IOException ambiguous) {
                if (!committedNodeExists(nodeId)) {
                    dirty = true;
                    return new CompleteResult(false,
                            "无法写入压缩节点: " + ambiguous.getMessage(), null, compactionSnapshot);
                }
            }
            dirty = false;
            return new CompleteResult(true, "", new SessionTreeIndex.NodeRef(ledger.sessionId(), nodeId),
                    compactionSnapshot);
        } catch (IOException | RuntimeException failure) {
            dirty = true;
            return new CompleteResult(false, "提交压缩节点失败: " + failure.getMessage(), null, null);
        }
    }

    public void invalidateBaseline(String reason) {
        if (ledger == null || !ledger.isEnabled() || ledger.file() == null) {
            return;
        }
        try {
            SessionTreeIndex index = loadIndex();
            if (!index.available()) {
                return;
            }
            if (index.selectedRef() == null && !index.state().baselineValid()
                    && index.nodes().isEmpty()) {
                return;
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("treeVersion", SessionTreeIndex.TREE_VERSION);
            metadata.put("reason", reason == null || reason.isBlank() ? "工作区基准失效" : reason);
            ledger.appendEventStrict(ConversationLedger.WORKSPACE_BASELINE_INVALIDATED_EVENT,
                    "react", "agent", "tree", metadata);
        } catch (IOException | RuntimeException e) {
            markDirty("无法记录工作区基准失效: " + e.getMessage());
        }
    }

    /**
     * 严格追加切换检查点（仅对话或联动）。所选节点、视图和模式写在同一行里。
     */
    public SwitchCheckpoint appendSwitchCheckpoint(SessionTreeIndex.NodeRef targetRef,
                                                  SessionProjection.Projection projection,
                                                  boolean workspaceMode, String operationId) {
        return appendSwitchCheckpoint(targetRef, projection, workspaceMode, operationId, null);
    }

    /**
     * 带可选分支摘要的切换检查点：摘要节点以原目标为父，原目标不变；
     * 检查点同时记录最终视图（目标视图 + 摘要消息）和选中摘要节点。
     */
    public SwitchCheckpoint appendSwitchCheckpoint(SessionTreeIndex.NodeRef targetRef,
                                                  SessionProjection.Projection projection,
                                                  boolean workspaceMode, String operationId,
                                                  BranchSummary branchSummary) {
        if (!available()) {
            return new SwitchCheckpoint(false, unavailableReason(), operationId, targetRef, projection);
        }
        if (targetRef == null || projection == null || !projection.ok()) {
            return new SwitchCheckpoint(false, projection == null || projection.error().isBlank()
                    ? "目标节点不可用" : projection.error(), operationId, targetRef, projection);
        }
        if (operationId == null || operationId.isBlank()) {
            operationId = UUID.randomUUID().toString();
        }
        if (branchSummary != null && (branchSummary.nodeId() == null
                || branchSummary.nodeId().isBlank()
                || branchSummary.summary() == null || branchSummary.summary().isBlank()
                || branchSummary.sourceRef() == null)) {
            return new SwitchCheckpoint(false, "分支摘要内容或来源无效", operationId, targetRef, projection);
        }
        try {
            SessionTreeIndex index = loadIndex();
            if (!index.available()) {
                return new SwitchCheckpoint(false, index.unavailableReason(), operationId,
                        targetRef, projection);
            }
            SessionTreeIndex.NodeRef selectedRef = branchSummary == null
                    ? targetRef
                    : new SessionTreeIndex.NodeRef(ledger.sessionId(), branchSummary.nodeId());
            if (branchSummary != null && index.nodes().containsKey(selectedRef)) {
                return new SwitchCheckpoint(false, "摘要节点 ID 已存在，不能覆盖已有节点", operationId,
                        targetRef, projection);
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("treeVersion", SessionTreeIndex.TREE_VERSION);
            metadata.put("selectedRef", selectedRef.toMap());
            SessionTreeIndex.NodeRef previous = index.selectedRef();
            if (previous != null) {
                metadata.put("previousRef", previous.toMap());
            }
            metadata.put("operationId", operationId);
            metadata.put("mode", workspaceMode ? "workspace" : "conversation");
            metadata.put("externalContext", projection.externalContext());
            metadata.put("messages", viewForCheckpointFromView(projection.messages()));
            if (branchSummary != null) {
                Map<String, Object> summaryMeta = new LinkedHashMap<>();
                summaryMeta.put("nodeId", branchSummary.nodeId());
                summaryMeta.put("kind", "branch_summary");
                summaryMeta.put("targetRef", targetRef.toMap());
                summaryMeta.put("sourceRef", branchSummary.sourceRef().toMap());
                summaryMeta.put("summary", branchSummary.summary());
                summaryMeta.put("truncated", branchSummary.truncated());
                metadata.put("branchSummary", summaryMeta);
            }
            if (workspaceMode) {
                SessionTreeIndex.SnapshotRef snapshot = index.effectiveSnapshot(targetRef);
                if (!snapshot.hasPost() || !snapshot.captured()) {
                    return new SwitchCheckpoint(false, "目标节点没有可核验的文件快照", operationId,
                            targetRef, projection);
                }
                Map<String, Object> baseline = new LinkedHashMap<>();
                baseline.put("nodeRef", targetRef.toMap());
                baseline.put("snapshot", snapshot.toMap());
                metadata.put("workspaceBaseline", baseline);
            }
            try {
                ledger.appendEventStrict(ConversationLedger.VIEW_CHECKPOINT_EVENT,
                        "react", "agent", "tree_switch", metadata);
                uncertainOperations.remove(operationId);
            } catch (IOException ambiguous) {
                OperationLookup lookup = findOperation(operationId,
                        ConversationLedger.VIEW_CHECKPOINT_EVENT, "tree_switch");
                if (lookup == OperationLookup.NOT_FOUND) {
                    return new SwitchCheckpoint(false,
                            "无法写入切换检查点: " + ambiguous.getMessage(),
                            operationId, targetRef, projection);
                }
                if (lookup == OperationLookup.UNREADABLE) {
                    uncertainOperations.add(operationId);
                    block("切换检查点写入结果不确定，已暂停树形操作: " + ambiguous.getMessage());
                    return new SwitchCheckpoint(false,
                            "无法确认切换检查点是否已写入: " + ambiguous.getMessage(),
                            operationId, targetRef, projection);
                }
            }
            return new SwitchCheckpoint(true, "", operationId, targetRef, projection);
        } catch (IOException | RuntimeException failure) {
            return new SwitchCheckpoint(false, "切换失败: " + failure.getMessage(),
                    operationId, targetRef, projection);
        }
    }

    /**
     * 严格追加 resume 检查点。固定来源会话的有效序号上界，后续来源追加不会影响本次导入。
     */
    public SwitchCheckpoint appendResumeCheckpoint(ResumePlan plan, String operationId) {
        if (!available()) {
            return new SwitchCheckpoint(false, unavailableReason(), operationId,
                    plan == null ? null : plan.targetRef(), plan == null ? null : plan.projection());
        }
        if (plan == null || plan.targetRef() == null || plan.projection() == null
                || !plan.projection().ok()) {
            return new SwitchCheckpoint(false, "来源会话没有可恢复的对话节点", operationId,
                    plan == null ? null : plan.targetRef(), plan == null ? null : plan.projection());
        }
        if (operationId == null || operationId.isBlank()) {
            operationId = UUID.randomUUID().toString();
        }
        try {
            SessionTreeIndex index = loadIndex();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("treeVersion", SessionTreeIndex.TREE_VERSION);
            metadata.put("selectedRef", plan.targetRef().toMap());
            metadata.put("resumedFrom", plan.sourceSessionId());
            metadata.put("sourceSessionId", plan.sourceSessionId());
            metadata.put("sourceLastSequence", plan.sourceLastSequence());
            metadata.put("operationId", operationId);
            metadata.put("mode", "resume");
            metadata.put("externalContext", plan.projection().externalContext());
            metadata.put("messages", viewForCheckpointFromView(plan.projection().messages()));
            SessionTreeIndex.NodeRef previous = index.available() ? index.selectedRef() : null;
            if (previous != null) {
                metadata.put("previousRef", previous.toMap());
            }
            try {
                ledger.appendEventStrict(ConversationLedger.VIEW_CHECKPOINT_EVENT,
                        "react", "agent", "resume", metadata);
                uncertainOperations.remove(operationId);
            } catch (IOException ambiguous) {
                OperationLookup lookup = findOperation(operationId,
                        ConversationLedger.VIEW_CHECKPOINT_EVENT, "resume");
                if (lookup == OperationLookup.NOT_FOUND) {
                    return new SwitchCheckpoint(false,
                            "无法写入恢复检查点: " + ambiguous.getMessage(),
                            operationId, plan.targetRef(), plan.projection());
                }
                if (lookup == OperationLookup.UNREADABLE) {
                    uncertainOperations.add(operationId);
                    block("恢复检查点写入结果不确定，已暂停树形操作: " + ambiguous.getMessage());
                    return new SwitchCheckpoint(false,
                            "无法确认恢复检查点是否已写入: " + ambiguous.getMessage(),
                            operationId, plan.targetRef(), plan.projection());
                }
            }
            return new SwitchCheckpoint(true, "", operationId, plan.targetRef(), plan.projection());
        } catch (IOException | RuntimeException failure) {
            return new SwitchCheckpoint(false, "恢复会话失败: " + failure.getMessage(),
                    operationId, plan.targetRef(), plan.projection());
        }
    }

    /**
     * 为 /resume 准备来源会话的恢复计划。只读，不修改当前会话内存或日志。
     */
    public ResumePlan prepareResume(Path sessionDirectory, String selector) {
        if (!available()) {
            return new ResumePlan("", 0L, null, SessionProjection.Projection.failure(unavailableReason()),
                    unavailableReason());
        }
        try {
            String projectPath = projectRoot == null ? ""
                    : projectRoot.toAbsolutePath().normalize().toString();
            Optional<SessionResume.RestoredConversation> legacy =
                    SessionResume.load(sessionDirectory, projectPath, ledger.sessionId(), selector);
            if (legacy.isEmpty()) {
                return new ResumePlan("", 0L, null,
                        SessionProjection.Projection.failure("找不到指定的历史会话"), "找不到指定的历史会话");
            }
            String sourceSessionId = legacy.get().sessionId();
            Path sourceFile = sessionDirectory.resolve(sourceSessionId + ".jsonl");
            if (!Files.isRegularFile(sourceFile)) {
                return new ResumePlan(sourceSessionId, 0L, null,
                        SessionProjection.Projection.failure("来源会话文件不存在"),
                        "来源会话文件不存在");
            }
            SessionTreeIndex sourceIndex = SessionTreeIndex.loadFile(sourceFile, sourceSessionId,
                    sessionDirectory);
            if (!sourceIndex.available()) {
                return new ResumePlan(sourceSessionId, 0L, null,
                        SessionProjection.Projection.failure(sourceIndex.unavailableReason()),
                        sourceIndex.unavailableReason());
            }
            SessionTreeIndex.NodeRef target = sourceIndex.selectedRef();
            if (target == null) {
                target = sourceIndex.nodes().values().stream()
                        .filter(SessionTreeIndex.Node::legacyRoot)
                        .map(SessionTreeIndex.Node::ref)
                        .findFirst()
                        .orElse(null);
            }
            if (target == null) {
                return new ResumePlan(sourceSessionId, 0L, null,
                        SessionProjection.Projection.failure("来源会话当前没有选中的对话节点"),
                        "来源会话当前没有选中的对话节点");
            }
            SessionProjection.Projection projection = sourceIndex.project(target);
            if (!projection.ok()) {
                return new ResumePlan(sourceSessionId, 0L, target, projection,
                        "来源会话的当前节点无法还原: " + projection.error());
            }
            long bound = 0L;
            for (ConversationLedger.Entry entry : sourceIndex.entriesForSession(sourceSessionId)) {
                bound = Math.max(bound, entry.sequence());
            }
            return new ResumePlan(sourceSessionId, bound, target, projection, "");
        } catch (IOException | RuntimeException failure) {
            return new ResumePlan("", 0L, null,
                    SessionProjection.Projection.failure("读取来源会话失败: " + failure.getMessage()),
                    "读取来源会话失败: " + failure.getMessage());
        }
    }

    private static List<LlmClient.Message> viewForCheckpointFromView(
            List<LlmClient.Message> view) {
        List<LlmClient.Message> stored = new ArrayList<>();
        if (view != null) {
            for (LlmClient.Message message : view) {
                if (message == null || "system".equals(message.role())) {
                    continue;
                }
                stored.add(message.withoutImageContent());
            }
        }
        return stored;
    }
}
