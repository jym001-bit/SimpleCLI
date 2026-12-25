package com.simplecli.cli;

import com.simplecli.agent.Agent;
import com.simplecli.history.BranchSummaries;
import com.simplecli.history.BranchSummarizer;
import com.simplecli.history.SessionProjection;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.history.TreeSession;
import com.simplecli.snapshot.WorkspaceRestorePlanner;
import com.simplecli.snapshot.WorkspaceRestoreService;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * /tree 与 /switch 的解析展示层。文件恢复的预览、确认与执行委托给 WorkspaceRestoreService，
 * 本类不直接操作项目文件或快照仓库。
 */
final class TreeCommandHandler {
    private static final int MAX_TREE_LINES = 80;
    private static final int MAX_DETAIL_CHILDREN = 20;
    private static final int MAX_WARNINGS = 5;
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    record Result(String output, boolean selectionChanged) {
        static Result message(String output) {
            return new Result(output, false);
        }
    }

    @FunctionalInterface
    interface Confirmation {
        /** 展示预览并只在本地明确输入确认时返回 true。 */
        boolean confirm(String previewAndPrompt);
    }

    /**
     * 独立的三态选择回调：只在用户明确选 1 时才生成摘要；没有交互回调的旧调用默认不摘要。
     * 交互实现负责展示文案、在非法输入时重新询问，输入中断时返回 CANCELLED。
     */
    @FunctionalInterface
    interface SummaryChoice {
        BranchSummaries.Choice choose(String prompt);
    }

    private TreeCommandHandler() {
    }

    static Result handleTree(Agent agent, String payload) {
        try {
            TreeSession session = agent.getTreeSession();
            SessionTreeIndex index = session.loadIndex();
            if (!index.available()) {
                return Result.message("❌ 会话树不可用: " + index.unavailableReason() + "\n");
            }
            String selector = payload == null ? "" : payload.trim();
            if (selector.isEmpty()) {
                return Result.message(renderTree(index));
            }
            String[] tokens = selector.split("\\s+");
            if (tokens.length != 1) {
                return Result.message("❌ 用法: /tree [节点ID]\n");
            }
            if (tokens[0].startsWith("-")) {
                return Result.message("❌ 未知选项: " + tokens[0] + "\n   用法: /tree [节点ID]\n");
            }
            SessionTreeIndex.NodeRef target;
            try {
                target = index.resolve(tokens[0]);
            } catch (SessionTreeIndex.TreeResolutionException resolution) {
                return Result.message("❌ " + resolution.getMessage() + "\n");
            }
            return Result.message(renderNodeDetail(index, target));
        } catch (IOException | RuntimeException failure) {
            return Result.message("❌ 读取会话树失败: " + safeText(failure.getMessage()) + "\n");
        }
    }

    static Result handleSwitch(Agent agent, String payload, WorkspaceRestoreService restoreService,
                               Confirmation confirmation) {
        return handleSwitch(agent, payload, restoreService, confirmation, null);
    }

    /**
     * 带可选分支摘要的 /switch 入口：summaryChoice 为 null（旧调用方）时不询问、不调用摘要模型，
     * 行为与原 /switch 完全一致。
     */
    static Result handleSwitch(Agent agent, String payload, WorkspaceRestoreService restoreService,
                               Confirmation confirmation, SummaryChoice summaryChoice) {
        SwitchArguments arguments = parseSwitchArguments(payload);
        if (arguments.error() != null) {
            return Result.message("❌ " + arguments.error() + "\n");
        }
        SessionTreeIndex index;
        try {
            index = agent.getTreeSession().loadIndex();
        } catch (IOException | RuntimeException failure) {
            return Result.message("❌ 读取会话树失败: " + safeText(failure.getMessage()) + "\n");
        }
        if (!index.available()) {
            return Result.message("❌ 会话树不可用: " + index.unavailableReason() + "\n");
        }
        SessionTreeIndex.NodeRef target;
        try {
            target = index.resolve(arguments.target());
        } catch (SessionTreeIndex.TreeResolutionException resolution) {
            return Result.message("❌ " + resolution.getMessage() + "\n");
        }
        BranchSummaries.Material material = BranchSummaries.collect(index, target);
        if (!arguments.workspace()) {
            return switchConversationOnly(agent, index, target, material, summaryChoice);
        }
        if (restoreService == null) {
            return Result.message("❌ 当前会话没有可用的联动恢复服务，未修改任何文件\n");
        }
        WorkspaceRestorePlanner.Plan plan;
        try {
            plan = restoreService.preview(index, target);
        } catch (IOException | RuntimeException failure) {
            return Result.message("❌ 无法生成文件恢复预览: " + safeText(failure.getMessage())
                    + "\n   对话与文件均未改动\n");
        }
        String preview = plan.previewText();
        if (!plan.executable()) {
            // 冲突在询问摘要之前整批拒绝，不花摘要 Token。
            return Result.message(preview + "\n❌ 联动恢复被拒绝，未修改任何文件。\n"
                    + "   可先执行 /switch " + index.shortId(target) + " 仅切换对话。\n");
        }
        if (confirmation == null) {
            return Result.message(preview
                    + "\n❌ 需要本地交互终端明确确认，当前未确认，未修改任何文件。\n");
        }
        // 先选摘要意向，再确认文件；两个选择完成后才请求摘要模型。
        boolean wantsSummary = false;
        if (material.applicable() && summaryChoice != null) {
            BranchSummaries.Choice intent = askChoice(summaryChoice,
                    BranchSummaries.switchPrompt(index, material.sourceRef(), target, material, true));
            if (intent == BranchSummaries.Choice.CANCELLED) {
                return Result.message("已取消联动恢复：对话、项目文件和当前节点指针均保持不变。\n");
            }
            wantsSummary = intent == BranchSummaries.Choice.GENERATE;
        }
        boolean confirmed;
        try {
            confirmed = confirmation.confirm(preview
                    + "\n在本地终端输入 yes 确认执行联动恢复；其他任意输入取消（默认取消，不继承自动批准）> ");
        } catch (RuntimeException failure) {
            confirmed = false;
        }
        if (!confirmed) {
            return Result.message("已取消联动恢复：对话、项目文件和当前节点指针均保持不变。\n");
        }
        BranchSummaries.SummaryAttachment attachment = null;
        if (wantsSummary) {
            SummaryGeneration generated = generateSummary(agent, material, summaryChoice);
            if (generated.cancelled()) {
                return Result.message("已取消联动恢复：" + safeText(generated.cancelReason())
                        + "\n   对话、项目文件和当前节点指针均保持不变。\n");
            }
            attachment = generated.attachment();
        }
        WorkspaceRestoreService.ApplyResult applied;
        try {
            applied = restoreService.apply(agent, plan, attachment);
        } catch (IOException | RuntimeException failure) {
            return Result.message("❌ 联动恢复失败: " + safeText(failure.getMessage())
                    + "\n   对话保持原样；请查看待恢复记录或重新预览。\n");
        }
        if (!applied.success()) {
            StringBuilder out = new StringBuilder();
            out.append("❌ 联动恢复未完成: ").append(safeText(applied.message())).append('\n');
            if (applied.uncertain()) {
                out.append("   写入或提交结果不确定，已保留待恢复记录和备份；请查看项目 .simplecli/session-tree/pending/ 并使用恢复流程处理。\n");
            } else if (applied.compensated()) {
                out.append("   本次已写入的文件已按备份补偿回原状，原对话保持不变。\n");
            } else {
                out.append("   原对话保持不变；未完成的操作已保留记录与备份，供人工处理。\n");
            }
            return Result.message(out.toString());
        }
        StringBuilder success = new StringBuilder();
        success.append("✅ 已联动恢复并切换到节点 ")
                .append(index.shortId(target)).append("（").append(titleOf(index, target)).append("）\n")
                .append("   项目文件与对话视图已核验，后续继续提问会从该节点自然分叉。\n");
        if (attachment != null) {
            success.append("   离开分支的探索摘要已挂到该节点下的独立摘要子节点，仅供参考，不代表当前分支已包含相同修改。\n");
        }
        success.append("   处理文件前仍建议读取最新内容确认。\n");
        return new Result(success.toString(), true);
    }

    private static Result switchConversationOnly(Agent agent, SessionTreeIndex index,
                                                 SessionTreeIndex.NodeRef target,
                                                 BranchSummaries.Material material,
                                                 SummaryChoice summaryChoice) {
        BranchSummaries.SummaryAttachment attachment = null;
        if (material.applicable() && summaryChoice != null) {
            BranchSummaries.Choice choice = askChoice(summaryChoice,
                    BranchSummaries.switchPrompt(index, material.sourceRef(), target, material, false));
            if (choice == BranchSummaries.Choice.CANCELLED) {
                return Result.message("已取消切换：当前对话节点、视图和工作区均未改动。\n");
            }
            if (choice == BranchSummaries.Choice.GENERATE) {
                SummaryGeneration generated = generateSummary(agent, material, summaryChoice);
                if (generated.cancelled()) {
                    return Result.message("已取消切换：" + safeText(generated.cancelReason()) + "\n");
                }
                attachment = generated.attachment();
            }
        }
        TreeSession.SwitchCheckpoint result = attachment == null
                ? agent.switchConversation(target)
                : agent.switchConversationWithSummary(target, attachment);
        if (!result.success() && attachment != null) {
            // 摘要已生成但提交被拒（例如目标视图加摘要超过上下文容量）：允许另选直接切换或取消，默认取消。
            BranchSummaries.Choice retry = askChoice(summaryChoice,
                    BranchSummaries.failurePrompt(result.reason()));
            if (retry == BranchSummaries.Choice.DIRECT) {
                attachment = null;
                result = agent.switchConversation(target);
            } else {
                return Result.message("已取消切换：" + safeText(result.reason()) + "\n");
            }
        }
        if (!result.success()) {
            return Result.message("❌ 切换对话失败: " + safeText(result.reason()) + "\n");
        }
        StringBuilder out = new StringBuilder();
        out.append("✅ 已切换当前对话到节点 ").append(SessionTreeIndex.shortId(target.nodeId()));
        try {
            SessionTreeIndex refreshed = agent.getTreeSession().loadIndex();
            SessionTreeIndex.Node node = refreshed.node(target).orElse(null);
            if (node != null) {
                out.append("（").append(title(node, refreshed)).append("）");
            }
            out.append('\n');
            if (attachment != null) {
                out.append("   离开分支的探索摘要已挂到该节点下的独立摘要子节点，仅供参考，不代表当前分支已包含相同修改。\n");
            } else if (!material.applicable() && material.explainSkip()
                    && material.skipReason() != null && !material.skipReason().isBlank()) {
                out.append("   未生成分支摘要：").append(safeText(material.skipReason())).append('\n');
            }
            SessionTreeIndex.TreeState state = refreshed.state();
            if (state.baselineValid() && state.baselineSnapshot().hasPost()
                    && state.baselineNodeRef() != null) {
                SessionTreeIndex.Node baselineNode = refreshed.node(state.baselineNodeRef()).orElse(null);
                out.append("   工作区未修改；最近核对的文件基准仍是节点 ")
                        .append(refShort(state.baselineNodeRef()))
                        .append(baselineNode == null ? "" : "（" + title(baselineNode, refreshed) + "）")
                        .append("，磁盘内容可能与当前节点不一致。\n");
            } else {
                out.append("   工作区未修改；当前没有有效的文件基准")
                        .append(state.baselineReason().isBlank() ? "" : "（" + safeText(state.baselineReason()) + "）")
                        .append("。\n");
            }
            out.append("   仅对话切换不会修改文件；旧工具输出不代表当前磁盘，处理文件前请重新读取。\n");
        } catch (IOException | RuntimeException ignored) {
            out.append("   仅对话切换不会修改文件；处理文件前请重新读取。\n");
        }
        return new Result(out.toString(), true);
    }

    private record SummaryGeneration(boolean cancelled, BranchSummaries.SummaryAttachment attachment,
                                     String cancelReason) {
    }

    private static BranchSummaries.Choice askChoice(SummaryChoice summaryChoice, String prompt) {
        try {
            BranchSummaries.Choice choice = summaryChoice.choose(prompt);
            return choice == null ? BranchSummaries.Choice.CANCELLED : choice;
        } catch (RuntimeException interrupted) {
            return BranchSummaries.Choice.CANCELLED;
        }
    }

    /**
     * 只有用户明确选择“生成摘要”才会走到这里。独立只读请求，不持工作区锁；
     * 失败/超时/空结果/预算不足时说明原因并允许另选直接切换或取消（默认取消）。
     */
    private static SummaryGeneration generateSummary(Agent agent, BranchSummaries.Material material,
                                                     SummaryChoice summaryChoice) {
        BranchSummarizer summarizer = new BranchSummarizer(agent.getLlmClient());
        int attempts = 0;
        while (true) {
            attempts++;
            BranchSummarizer.Result result = summarizer.generate(material, agent::recordAuxModelUsage);
            if (result.ok()) {
                return new SummaryGeneration(false, new BranchSummaries.SummaryAttachment(
                        material.sourceRef(), material.externalContext(),
                        result.summary(), result.truncated()), "");
            }
            if (result.cancelled()) {
                return new SummaryGeneration(true, null, "摘要生成被中断，已取消。");
            }
            String failure = safeText(result.error());
            if (attempts >= 2) {
                return new SummaryGeneration(true, null,
                        "摘要生成失败: " + failure + "；已取消。");
            }
            BranchSummaries.Choice retry = askChoice(summaryChoice,
                    BranchSummaries.failurePrompt(result.error()));
            if (retry == BranchSummaries.Choice.DIRECT) {
                return new SummaryGeneration(false, null, "");
            }
            if (retry == BranchSummaries.Choice.CANCELLED) {
                return new SummaryGeneration(true, null,
                        "摘要生成失败: " + failure + "；已取消。");
            }
        }
    }

    private record SwitchArguments(String target, boolean workspace, String error) {
    }

    private static SwitchArguments parseSwitchArguments(String payload) {
        if (payload == null || payload.isBlank()) {
            return new SwitchArguments(null, false, "用法: /switch <节点ID> [--workspace]");
        }
        String[] tokens = payload.trim().split("\\s+");
        if (tokens.length > 2) {
            return new SwitchArguments(null, false, "参数过多，用法: /switch <节点ID> [--workspace]");
        }
        String target = null;
        boolean workspace = false;
        for (String token : tokens) {
            if ("--workspace".equals(token)) {
                if (workspace) {
                    return new SwitchArguments(null, false, "重复选项 --workspace");
                }
                workspace = true;
            } else if (token.startsWith("-")) {
                return new SwitchArguments(null, false, "未知选项: " + token
                        + "；用法: /switch <节点ID> [--workspace]");
            } else {
                if (target != null) {
                    return new SwitchArguments(null, false,
                            "只能指定一个目标节点；用法: /switch <节点ID> [--workspace]");
                }
                target = token;
            }
        }
        if (target == null) {
            return new SwitchArguments(null, false, "缺少目标节点；用法: /switch <节点ID> [--workspace]");
        }
        return new SwitchArguments(target, workspace, null);
    }

    static String renderTree(SessionTreeIndex index) {
        StringBuilder out = new StringBuilder();
        out.append("🌲 会话树（当前项目）\n");
        out.append("   当前会话: ").append(safeText(index.primarySessionId())).append('\n');
        SessionTreeIndex.TreeState state = index.state();
        SessionTreeIndex.NodeRef selected = state.selectedRef();
        if (selected == null) {
            out.append("   当前对话节点: （无，/clear 后尚未开始新节点）\n");
        } else {
            SessionTreeIndex.Node selectedNode = index.node(selected).orElse(null);
            out.append("   当前对话节点: ").append(SessionTreeIndex.shortId(selected.nodeId()));
            if (selectedNode != null) {
                out.append("（").append(title(selectedNode, index)).append("）");
            } else {
                out.append("（节点不在当前索引中，可能来自缺失的历史来源）");
            }
            out.append('\n');
        }
        if (state.baselineValid() && state.baselineSnapshot().hasPost()
                && state.baselineNodeRef() != null) {
            out.append("   最近核对的文件基准: 节点 ")
                    .append(refShort(state.baselineNodeRef()));
            SessionTreeIndex.Node base = index.node(state.baselineNodeRef()).orElse(null);
            if (base != null) {
                out.append("（").append(title(base, index)).append("）");
            }
            out.append(" · 快照 ").append(shortCommit(state.baselineSnapshot().postCommitId())).append('\n');
        } else {
            out.append("   最近核对的文件基准: 无")
                    .append(state.baselineReason().isBlank() ? "" : "（" + safeText(state.baselineReason()) + "）")
                    .append('\n');
        }
        if (!state.selectionUnavailableReason().isBlank()) {
            out.append("   ⚠ 当前选择不可用: ").append(safeText(state.selectionUnavailableReason())).append('\n');
        }
        if (index.tailTruncated()) {
            out.append("   ⚠ 日志尾部有不完整记录，已恢复到最后一个可验证的提交或切换\n");
        }
        if (!index.unavailableSessions().isEmpty()) {
            int shown = 0;
            for (Map.Entry<String, String> entry : index.unavailableSessions().entrySet()) {
                if (shown++ >= MAX_WARNINGS) {
                    break;
                }
                out.append("   ⚠ 来源会话 ").append(safeText(entry.getKey()))
                        .append(" 不可访问: ").append(safeText(entry.getValue())).append('\n');
            }
        }
        int warningCount = 0;
        for (String warning : index.warnings()) {
            if (warningCount++ >= MAX_WARNINGS) {
                out.append("   ⚠ 另有更多警告未显示\n");
                break;
            }
            out.append("   ⚠ ").append(safeText(warning)).append('\n');
        }
        List<SessionTreeIndex.Node> roots = index.roots();
        if (roots.isEmpty()) {
            out.append("\n（暂无对话节点；完成一轮本地 ReAct 任务后会创建一个节点）\n");
            return out.toString();
        }
        out.append('\n');
        int rendered = 0;
        Set<SessionTreeIndex.NodeRef> renderedRefs = new HashSet<>();
        Deque<RenderFrame> stack = new ArrayDeque<>();
        for (int i = roots.size() - 1; i >= 0; i--) {
            boolean last = i == roots.size() - 1;
            stack.push(new RenderFrame(roots.get(i), "", last, 0));
        }
        int maxDepth = 128;
        while (!stack.isEmpty()) {
            RenderFrame frame = stack.pop();
            if (rendered >= MAX_TREE_LINES) {
                continue;
            }
            SessionTreeIndex.Node node = frame.node();
            out.append(frame.prefix())
                    .append(frame.last() ? "└─ " : "├─ ")
                    .append(SessionTreeIndex.shortId(node.ref().nodeId()))
                    .append("  ")
                    .append(title(node, index))
                    .append("   ").append(nodeTags(index, state, node))
                    .append('\n');
            rendered++;
            renderedRefs.add(node.ref());
            if (frame.depth() >= maxDepth) {
                out.append(frame.prefix()).append(frame.last() ? "   " : "│  ")
                        .append("└─ … 层级过深，已截断显示（可用 /tree <节点ID> 查看）\n");
                continue;
            }
            List<SessionTreeIndex.Node> children = index.children(node.ref());
            if (children.isEmpty()) {
                continue;
            }
            String childPrefix = frame.prefix() + (frame.last() ? "   " : "│  ");
            for (int i = children.size() - 1; i >= 0; i--) {
                // 让最后一个子节点使用 └─，其余使用 ├─
                stack.push(new RenderFrame(children.get(i), childPrefix,
                        i == children.size() - 1, frame.depth() + 1));
            }
        }
        int total = index.nodes().size();
        if (rendered < total) {
            out.append("… 还有 ").append(total - rendered)
                    .append(" 个节点未显示（显示有上限，可用 /tree <节点ID> 定位）\n");
        }
        if (selected != null && !renderedRefs.contains(selected)) {
            List<SessionTreeIndex.Node> path;
            try {
                path = index.pathTo(selected);
            } catch (SessionTreeIndex.TreeResolutionException cycle) {
                path = List.of();
            }
            if (!path.isEmpty()) {
                out.append("   当前节点路径（截取末尾部分）:\n");
                int start = Math.max(0, path.size() - 12);
                if (start > 0) {
                    out.append("     … 上方 ").append(start).append(" 层未显示\n");
                }
                for (SessionTreeIndex.Node pathNode : path.subList(start, path.size())) {
                    out.append("     ").append(SessionTreeIndex.shortId(pathNode.ref().nodeId()))
                            .append("  ").append(title(pathNode, index))
                            .append("   ").append(nodeTags(index, state, pathNode)).append('\n');
                }
            }
        }
        return out.toString();
    }

    private record RenderFrame(SessionTreeIndex.Node node, String prefix, boolean last, int depth) {
    }

    private static String renderNodeDetail(SessionTreeIndex index, SessionTreeIndex.NodeRef ref) {
        SessionTreeIndex.Node node = index.node(ref).orElse(null);
        StringBuilder out = new StringBuilder();
        out.append("🌲 节点 ").append(index.shortId(ref)).append('\n');
        out.append("   完整节点 ID: ").append(safeText(ref.nodeId())).append('\n');
        out.append("   来源会话: ").append(safeText(ref.sessionId()));
        if (ref.sessionId().equals(index.primarySessionId())) {
            out.append("（当前会话）");
        } else {
            out.append("（导入的历史会话）");
        }
        out.append('\n');
        if (node == null) {
            out.append("   状态: 节点详情不在索引中（仅保留恢复视图）\n");
            return out.toString();
        }
        SessionTreeIndex.NodeRef parent = node.parentRef();
        out.append("   父节点: ").append(parent == null ? "（无，根节点）"
                : SessionTreeIndex.shortId(parent.nodeId()) + "（会话 " + safeText(parent.sessionId()) + "）").append('\n');
        out.append("   时间: ").append(formatTime(node.createdAtMillis())).append('\n');
        out.append("   简短问题/标题: ").append(title(node, index)).append('\n');
        out.append("   类型: ").append(node.legacyRoot() ? "旧会话根节点"
                : node.compaction() ? "空闲压缩节点"
                : "branch_summary".equals(node.kind()) ? "分支摘要节点（离开分支的探索摘要，不改文件）"
                : "完整 ReAct 任务节点").append('\n');
        out.append("   快照: ").append(snapshotDetail(node)).append('\n');
        out.append("   状态: ").append(node.usable() ? "可用" : "不可用 - " + safeText(node.unavailableReason())).append('\n');
        if (node.compaction()) {
            out.append("   说明: 压缩节点继承父节点快照，未重新捕获文件变更\n");
        }
        if ("branch_summary".equals(node.kind())) {
            out.append("   说明: 切换时生成的离开分支摘要子节点，继承原目标节点快照；只作为参考上下文，不代表当前分支已有相同修改\n");
        }
        List<SessionTreeIndex.Node> children = index.children(ref);
        out.append("   子节点: ").append(children.size()).append(" 个\n");
        for (int i = 0; i < Math.min(children.size(), MAX_DETAIL_CHILDREN); i++) {
            SessionTreeIndex.Node child = children.get(i);
            out.append("     - ").append(SessionTreeIndex.shortId(child.ref().nodeId()))
                    .append("  ").append(title(child, index))
                    .append(child.usable() ? "" : " · 不可用").append('\n');
        }
        if (children.size() > MAX_DETAIL_CHILDREN) {
            out.append("     … 还有 ").append(children.size() - MAX_DETAIL_CHILDREN).append(" 个子节点未显示\n");
        }
        return out.toString();
    }

    private static String nodeTags(SessionTreeIndex index, SessionTreeIndex.TreeState state,
                                   SessionTreeIndex.Node node) {
        List<String> tags = new ArrayList<>();
        if (node.ref().equals(state.selectedRef())) {
            tags.add("当前对话");
        }
        if (state.baselineValid() && node.ref().equals(state.baselineNodeRef())) {
            tags.add("最近核对的文件基准");
        }
        tags.add(snapshotShort(node));
        if (!node.ref().sessionId().equals(index.primarySessionId())) {
            tags.add("来源 " + shortSession(node.ref().sessionId()));
        }
        if (node.legacyRoot()) {
            tags.add("旧会话根");
        }
        if (node.compaction()) {
            tags.add("空闲压缩");
        }
        if ("branch_summary".equals(node.kind())) {
            tags.add("分支摘要");
        }
        if (!node.usable()) {
            tags.add("不可用: " + safeText(node.unavailableReason()));
        }
        return String.join(" · ", tags);
    }

    private static String snapshotShort(SessionTreeIndex.Node node) {
        if ("branch_summary".equals(node.kind())) {
            return "不改文件（继承目标节点快照）";
        }
        if (!node.usable()) {
            return "仅对话";
        }
        SessionTreeIndex.SnapshotRef snap = node.snapshot();
        if (snap.inherited() || node.inheritedSnapshot()) {
            return snap.hasPost() ? "继承父节点快照" : "仅对话";
        }
        if (snap.hasPost() && snap.captured()) {
            return "可恢复文件";
        }
        return "仅对话";
    }

    private static String snapshotDetail(SessionTreeIndex.Node node) {
        SessionTreeIndex.SnapshotRef snap = node.snapshot();
        StringBuilder detail = new StringBuilder();
        if (snap.inherited() || node.inheritedSnapshot()) {
            if (snap.hasPost()) {
                detail.append("继承父节点快照（未重新捕获）");
                detail.append(" · 指向 ").append(shortCommit(snap.postCommitId()));
            } else {
                detail.append("无可用快照（").append(safeText(reason(snap))).append("）");
            }
            return detail.toString();
        }
        if (snap.hasPost() && snap.captured()) {
            detail.append("可恢复文件 · 轮次 ").append(safeText(snap.turnId()))
                    .append(" · pre ").append(shortCommit(snap.preCommitId()))
                    .append(" / post ").append(shortCommit(snap.postCommitId()));
            return detail.toString();
        }
        if (snap.hasPost() && !snap.captured()) {
            detail.append("仅对话 · ").append(safeText(reason(snap)));
            return detail.toString();
        }
        detail.append("仅对话 · ").append(safeText(reason(snap)));
        return detail.toString();
    }

    private static String reason(SessionTreeIndex.SnapshotRef snap) {
        if (snap.missingReason() != null && !snap.missingReason().isBlank()) {
            return snap.missingReason();
        }
        return "未捕获快照";
    }

    private static String title(SessionTreeIndex.Node node, SessionTreeIndex index) {
        String title = SessionTreeIndex.sanitizeTitle(index.displayTitle(node));
        if (title.isBlank()) {
            title = "（未命名）";
        }
        return truncate(title, 48);
    }

    private static String titleOf(SessionTreeIndex index, SessionTreeIndex.NodeRef ref) {
        SessionTreeIndex.Node node = index.node(ref).orElse(null);
        return node == null ? "未知节点" : title(node, index);
    }

    private static String refShort(SessionTreeIndex.NodeRef ref) {
        return SessionTreeIndex.shortId(ref.nodeId());
    }

    private static String shortSession(String sessionId) {
        String safe = safeText(sessionId);
        return safe.length() <= 8 ? safe : safe.substring(0, 8);
    }

    private static String shortCommit(String commitId) {
        if (commitId == null || commitId.isBlank()) {
            return "（无）";
        }
        return commitId.length() <= 10 ? commitId : commitId.substring(0, 10);
    }

    private static String formatTime(long millis) {
        if (millis <= 0) {
            return "（未知）";
        }
        return TIME.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }

    static String truncate(String text, int maxCodePoints) {
        if (text == null) {
            return "";
        }
        if (text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints)) + "…";
    }

    private static String safeText(String value) {
        if (value == null) {
            return "";
        }
        return SessionTreeIndex.sanitizeTitle(value.replace('\n', ' ').replace('\r', ' '));
    }
}
