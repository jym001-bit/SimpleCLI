package com.simplecli.history;

import com.simplecli.llm.LlmClient;
import com.simplecli.memory.ExternalContextTracker;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 按目标节点路径重建发给模型的 ReAct 对话。
 *
 * <p>规则复用 {@link SessionResume}：去掉历史图片正文，最终回答不带推理内容，
 * 中间工具调用保留推理字段；检查点替换其之前的历史，同一祖先链上的压缩摘要才会生效。
 */
public final class SessionProjection {
    private static final java.util.regex.Pattern WEB_COMMAND = java.util.regex.Pattern.compile(
            "(?i)(?:^|[;&|\\s\"])(?:curl|wget|httpie|lynx)(?:$|[\\s\"])");

    public record Projection(boolean ok, String error, List<LlmClient.Message> messages,
                             boolean externalContext, String title, boolean historyIncomplete,
                             boolean detached, List<String> warnings) {
        public static Projection failure(String error) {
            return new Projection(false, error, List.of(), false, "", false, false, List.of());
        }

        static Projection success(List<LlmClient.Message> messages, boolean externalContext,
                                  String title, boolean historyIncomplete, boolean detached,
                                  List<String> warnings) {
            return new Projection(true, "", List.copyOf(messages), externalContext, title,
                    historyIncomplete, detached, List.copyOf(warnings));
        }
    }

    private record Boundary(long sequence, List<LlmClient.Message> messages,
                            boolean externalContext) {
    }

    @FunctionalInterface
    private interface EntryReader {
        List<ConversationLedger.Entry> read();
    }

    private SessionProjection() {
    }

    static Projection project(SessionTreeIndex index, SessionTreeIndex.NodeRef target) {
        if (index == null || target == null) {
            return Projection.failure("没有指定目标节点");
        }
        SessionTreeIndex.Node node = index.nodes().get(target);
        if (node == null) {
            return projectDetachedCheckpoint(index, target);
        }
        if (!node.usable()) {
            return Projection.failure(node.unavailableReason());
        }
        if (node.legacyRoot()) {
            try {
                List<ConversationLedger.Entry> entries =
                        index.entriesForSession(node.ref().sessionId());
                SessionResume.RestoredConversation restored =
                        SessionResume.rebuild(node.ref().sessionId(), entries);
                List<LlmClient.Message> normalized = normalizeMessages(restored.messages());
                validateToolPairing(normalized);
                boolean external = detectExternal(normalized);
                return Projection.success(normalized, external, index.displayTitle(node),
                        false, false, List.of("旧会话按原 /resume 规则导入，没有逐轮文件快照"));
            } catch (RuntimeException failure) {
                return Projection.failure("旧会话视图无法还原: " + failure.getMessage());
            }
        }

        List<SessionTreeIndex.Node> localChain;
        try {
            localChain = localChain(index, target);
        } catch (RuntimeException failure) {
            return Projection.failure(failure.getMessage());
        }
        if (localChain.isEmpty()) {
            return Projection.failure("目标节点没有可投影的消息区间");
        }
        SessionTreeIndex.Node first = localChain.get(0);
        List<LlmClient.Message> view = new ArrayList<>();
        boolean external = false;
        boolean historyIncomplete = false;
        List<String> warnings = new ArrayList<>();

        if (first.parentRef() != null) {
            Boundary boundary;
            try {
                boundary = findBoundary(index, first.ref().sessionId(), first.startSequence(),
                        first.parentRef());
            } catch (RuntimeException failure) {
                return Projection.failure("跨会话检查点无法读取: " + failure.getMessage());
            }
            if (boundary == null) {
                return Projection.failure("缺少父节点 " + SessionTreeIndex.shortId(first.parentRef().nodeId())
                        + " 的跨会话基准检查点");
            }
            view.addAll(boundary.messages());
            external = boundary.externalContext() || detectExternal(view);
            if (!index.node(first.parentRef()).isPresent()) {
                historyIncomplete = true;
                warnings.add("来源会话历史不可用，当前视图来自已复制的恢复检查点");
            }
        }

        for (SessionTreeIndex.Node chainNode : localChain) {
            try {
                ApplyResult result = applyNode(index, chainNode, view, external);
                view = result.messages;
                external = result.externalContext;
            } catch (RuntimeException failure) {
                return Projection.failure(failure.getMessage());
            }
        }

        try {
            List<LlmClient.Message> normalized = normalizeMessages(view);
            validateToolPairing(normalized);
            if (normalized.isEmpty()) {
                return Projection.failure("节点恢复视图为空");
            }
            return Projection.success(normalized, external, index.displayTitle(node),
                    historyIncomplete, false, warnings);
        } catch (RuntimeException failure) {
            return Projection.failure(failure.getMessage());
        }
    }

    private static Projection projectDetachedCheckpoint(SessionTreeIndex index,
                                                        SessionTreeIndex.NodeRef target) {
        ConversationLedger.Entry checkpoint = null;
        for (ConversationLedger.Entry entry : index.entriesForSession(index.primarySessionId())) {
            if (!ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                    || entry.metadata() == null) {
                continue;
            }
            if (!"resume".equals(entry.source()) && !"tree_switch".equals(entry.source())) {
                continue;
            }
            if (target.equals(SessionTreeIndex.NodeRef.fromMap(
                    entry.metadata().get("selectedRef")))) {
                checkpoint = entry;
            }
        }
        if (checkpoint == null) {
            return Projection.failure("找不到节点 " + SessionTreeIndex.shortId(target.nodeId()));
        }
        try {
            Object messagesValue = checkpoint.metadata().get("messages");
            List<LlmClient.Message> raw = ConversationLedger.messagesFromMetadata(messagesValue)
                    .stream().filter(message -> message != null
                            && !"system".equals(message.role())).toList();
            List<LlmClient.Message> normalized = normalizeMessages(raw);
            validateToolPairing(normalized);
            if (normalized.isEmpty()) {
                return Projection.failure("已复制检查点的视图为空");
            }
            boolean external = SessionTreeIndex.booleanValue(
                    checkpoint.metadata().get("externalContext"), false) || detectExternal(normalized);
            String title = SessionTreeIndex.sanitizeTitle(titleFromMessages(normalized));
            return Projection.success(normalized, external, title.isEmpty() ? "（已恢复对话）" : title,
                    true, true, List.of("来源会话历史文件不可用，只显示已复制的恢复检查点"));
        } catch (RuntimeException failure) {
            return Projection.failure("已复制检查点的视图无法还原: " + failure.getMessage());
        }
    }

    /**
     * 取目标所在会话内的父子链（从最早的本地节点到目标）。跨会话的父引用由边界检查点锚定，
     * 不递归展开来源日志，避免来源缺失或环导致失败。
     */
    private static List<SessionTreeIndex.Node> localChain(SessionTreeIndex index,
                                                          SessionTreeIndex.NodeRef target) {
        List<SessionTreeIndex.Node> reversed = new ArrayList<>();
        Set<SessionTreeIndex.NodeRef> seen = new HashSet<>();
        SessionTreeIndex.Node current = index.nodes().get(target);
        String sessionId = target.sessionId();
        while (current != null && current.ref().sessionId().equals(sessionId)) {
            if (!seen.add(current.ref())) {
                throw new IllegalStateException("节点路径存在环: "
                        + SessionTreeIndex.shortId(target.nodeId()));
            }
            if (!current.usable()) {
                throw new IllegalStateException(current.unavailableReason());
            }
            if (reversed.size() >= SessionTreeIndex.MAX_PATH_DEPTH) {
                throw new IllegalStateException("节点路径过深");
            }
            reversed.add(current);
            SessionTreeIndex.NodeRef parentRef = current.parentRef();
            if (parentRef == null) {
                current = null;
                continue;
            }
            SessionTreeIndex.Node parent = index.nodes().get(parentRef);
            if (parent != null && parent.ref().sessionId().equals(sessionId)) {
                if (!parent.usable()) {
                    throw new IllegalStateException(parent.unavailableReason());
                }
                current = parent;
            } else {
                current = null;
            }
        }
        Collections.reverse(reversed);
        return reversed;
    }

    private static Boundary findBoundary(SessionTreeIndex index, String sessionId,
                                         long beforeSequence, SessionTreeIndex.NodeRef parentRef) {
        List<ConversationLedger.Entry> entries = index.entriesForSession(sessionId);
        Boundary latest = null;
        for (ConversationLedger.Entry entry : entries) {
            if (entry.sequence() >= beforeSequence) {
                break;
            }
            if (!ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())
                    || entry.metadata() == null) {
                continue;
            }
            if (!"resume".equals(entry.source()) && !"tree_switch".equals(entry.source())) {
                continue;
            }
            if (!parentRef.equals(SessionTreeIndex.NodeRef.fromMap(
                    entry.metadata().get("selectedRef")))) {
                continue;
            }
            List<LlmClient.Message> messages = ConversationLedger.messagesFromMetadata(
                            entry.metadata().get("messages")).stream()
                    .filter(message -> message != null && !"system".equals(message.role()))
                    .map(SessionProjection::normalizeOne)
                    .toList();
            boolean external = SessionTreeIndex.booleanValue(
                    entry.metadata().get("externalContext"), false)
                    || detectExternal(messages);
            latest = new Boundary(entry.sequence(), messages, external);
        }
        return latest;
    }

    private record ApplyResult(List<LlmClient.Message> messages, boolean externalContext) {
    }

    private static ApplyResult applyNode(SessionTreeIndex index, SessionTreeIndex.Node node,
                                         List<LlmClient.Message> base, boolean external) {
        if ("branch_summary".equals(node.kind())) {
            return applyBranchSummaryNode(index, node, base, external);
        }
        List<ConversationLedger.Entry> entries = index.entriesForSession(node.ref().sessionId());
        int startIndex = -1;
        int commitIndex = -1;
        for (int i = 0; i < entries.size(); i++) {
            long seq = entries.get(i).sequence();
            if (seq == node.startSequence()) {
                startIndex = i;
            }
            if (seq == node.commitSequence()) {
                commitIndex = i;
                break;
            }
        }
        if (startIndex < 0) {
            throw new IllegalStateException("节点 " + SessionTreeIndex.shortId(node.ref().nodeId())
                    + " 的消息区间起点缺失");
        }
        if (commitIndex < 0 || commitIndex <= startIndex) {
            throw new IllegalStateException("节点 " + SessionTreeIndex.shortId(node.ref().nodeId())
                    + " 的消息区间终点缺失或越界");
        }
        long expectedSequence = entries.get(startIndex).sequence();
        for (int i = startIndex; i < commitIndex; i++) {
            ConversationLedger.Entry entry = entries.get(i);
            if (entry.sequence() != expectedSequence) {
                throw new IllegalStateException("节点消息区间不连续");
            }
            expectedSequence++;
        }
        if (entries.get(commitIndex).sequence() != expectedSequence) {
            throw new IllegalStateException("节点消息区间末尾存在缺口");
        }

        List<LlmClient.Message> view = new ArrayList<>(base);
        boolean hasExternal = external;
        for (int i = startIndex; i < commitIndex; i++) {
            ConversationLedger.Entry entry = entries.get(i);
            if (!"react".equals(entry.mode())) {
                continue;
            }
            if (ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())) {
                Map<String, Object> meta = entry.metadata() == null ? Map.of() : entry.metadata();
                List<LlmClient.Message> replacement = ConversationLedger
                        .messagesFromMetadata(meta.get("messages")).stream()
                        .filter(message -> message != null && !"system".equals(message.role()))
                        .map(SessionProjection::normalizeOne)
                        .toList();
                view = new ArrayList<>(replacement);
                // 压缩可能会删掉原先携带外部内容的工具消息，因此外部来源标记只能沿路径累加，
                // 直到 history_clear 才重置。
                hasExternal = hasExternal
                        || SessionTreeIndex.booleanValue(meta.get("externalContext"), false)
                        || detectExternal(replacement);
                continue;
            }
            if (ConversationLedger.HISTORY_CLEAR_EVENT.equals(entry.event())) {
                view.clear();
                hasExternal = false;
                continue;
            }
            LlmClient.Message message = entry.message();
            if (message == null || !"agent".equals(entry.actor())
                    || "system".equals(message.role())) {
                continue;
            }
            view.add(message);
            hasExternal = hasExternal || detectExternal(List.of(message));
        }
        return new ApplyResult(view, hasExternal);
    }

    /**
     * 分支摘要节点没有自己的消息区间，摘要文本保存在它对应的 tree_switch 检查点里。
     * 投影时在父节点视图末尾追加一条清楚标注来源、只作参考的摘要消息。
     */
    private static ApplyResult applyBranchSummaryNode(SessionTreeIndex index,
                                                      SessionTreeIndex.Node node,
                                                      List<LlmClient.Message> base,
                                                      boolean external) {
        ConversationLedger.Entry checkpoint = index.entryAt(
                node.ref().sessionId(), node.commitSequence()).orElse(null);
        Object raw = checkpoint == null || checkpoint.metadata() == null
                ? null : checkpoint.metadata().get("branchSummary");
        if (!(raw instanceof Map<?, ?> summaryMeta)) {
            throw new IllegalStateException("分支摘要节点 " + SessionTreeIndex.shortId(node.ref().nodeId())
                    + " 缺少摘要内容");
        }
        Object summaryValue = summaryMeta.get("summary");
        String summary = summaryValue == null ? "" : String.valueOf(summaryValue).trim();
        if (summary.isEmpty()) {
            throw new IllegalStateException("分支摘要节点 " + SessionTreeIndex.shortId(node.ref().nodeId())
                    + " 的摘要内容为空");
        }
        SessionTreeIndex.NodeRef sourceRef = SessionTreeIndex.NodeRef.fromMap(summaryMeta.get("sourceRef"));
        boolean truncated = SessionTreeIndex.booleanValue(summaryMeta.get("truncated"), false);
        List<LlmClient.Message> view = new ArrayList<>(base);
        view.addAll(BranchSummaries.attachSummary(List.of(), summary, sourceRef, truncated));
        boolean checkpointExternal = checkpoint.metadata() != null
                && SessionTreeIndex.booleanValue(checkpoint.metadata().get("externalContext"), false);
        return new ApplyResult(view, external || checkpointExternal);
    }

    static List<LlmClient.Message> normalizeMessages(List<LlmClient.Message> messages) {
        List<LlmClient.Message> normalized = new ArrayList<>();
        for (LlmClient.Message message : messages) {
            if (message == null || "system".equals(message.role())) {
                continue;
            }
            normalized.add(normalizeOne(message));
        }
        return normalized;
    }

    static LlmClient.Message normalizeOne(LlmClient.Message message) {
        LlmClient.Message withoutImages = message.withoutImageContent();
        if ("assistant".equals(withoutImages.role())
                && (withoutImages.toolCalls() == null || withoutImages.toolCalls().isEmpty())) {
            return withoutImages.withoutReasoningContent();
        }
        return withoutImages;
    }

    static void validateToolPairing(List<LlmClient.Message> messages) {
        Set<String> pending = new LinkedHashSet<>();
        Set<String> usedCallIds = new HashSet<>();
        for (LlmClient.Message message : messages) {
            if ("assistant".equals(message.role())) {
                List<LlmClient.ToolCall> calls = message.toolCalls();
                if (calls != null && !calls.isEmpty()) {
                    if (!pending.isEmpty()) {
                        throw new IllegalStateException("工具调用尚未返回结果就开始了下一组调用");
                    }
                    for (LlmClient.ToolCall call : calls) {
                        if (call == null || call.id() == null || call.id().isBlank()) {
                            throw new IllegalStateException("工具调用缺少调用 ID");
                        }
                        if (!usedCallIds.add(call.id())) {
                            throw new IllegalStateException("工具调用 ID 重复: " + call.id());
                        }
                        pending.add(call.id());
                    }
                } else if (!pending.isEmpty()) {
                    throw new IllegalStateException("存在未配对结果的悬空工具调用");
                }
            } else if ("tool".equals(message.role())) {
                String id = message.toolCallId();
                if (id == null || id.isBlank() || !pending.remove(id)) {
                    throw new IllegalStateException("工具结果缺少对应请求、重复或顺序错误");
                }
            } else if ("user".equals(message.role()) && !pending.isEmpty()) {
                throw new IllegalStateException("工具调用尚未返回结果就出现了新的用户消息");
            }
        }
        if (!pending.isEmpty()) {
            throw new IllegalStateException("末尾存在未配对结果的悬空工具调用");
        }
    }

    public static boolean detectExternal(List<LlmClient.Message> messages) {
        for (LlmClient.Message message : messages) {
            if (message == null) {
                continue;
            }
            if ("user".equals(message.role()) && message.content() != null
                    && message.content().contains("<resource server=\"")) {
                return true;
            }
            if (message.toolCalls() == null) {
                continue;
            }
            for (LlmClient.ToolCall call : message.toolCalls()) {
                if (call == null || call.function() == null) {
                    continue;
                }
                String name = call.function().name();
                if (ExternalContextTracker.isExternalContentTool(name)) {
                    return true;
                }
                if ("execute_command".equals(name)
                        && call.function().arguments() != null
                        && WEB_COMMAND.matcher(call.function().arguments()).find()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String titleFromMessages(List<LlmClient.Message> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            LlmClient.Message message = messages.get(i);
            if ("user".equals(message.role()) && message.content() != null
                    && !message.content().isBlank()) {
                return message.content();
            }
        }
        return "";
    }
}
