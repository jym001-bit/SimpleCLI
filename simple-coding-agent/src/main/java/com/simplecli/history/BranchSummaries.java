package com.simplecli.history;

import com.simplecli.llm.LlmClient;
import com.simplecli.memory.CompactionMessages;
import com.simplecli.memory.InternalUserMessages;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 分支切换时的可选摘要：从离开的分支收集材料、生成/解析交互文案、把摘要挂成目标节点下的独立参考节点。
 *
 * <p>材料只取当前选中节点（selectedRef）到最近公共祖先之间、已提交的原始轮次消息；
 * 不拼接完整重建视图，不包含公共祖先、目标分支内容、检查点整份视图、已有压缩/分支摘要和内部注入。</p>
 */
public final class BranchSummaries {
    /** 摘要消息的固定首行标记，用来识别它、避免重复切换时递归总结旧摘要。 */
    public static final String SUMMARY_MARKER = "[离开分支的探索摘要]";

    private static final Pattern DEFAULT_CHOICE = Pattern.compile("\\[(\\d)]\\s*$");

    public enum Choice {
        /** 生成摘要并切换（会调用摘要模型）。 */
        GENERATE,
        /** 直接切换（默认，不调用摘要模型）。 */
        DIRECT,
        /** 取消切换。 */
        CANCELLED
    }

    /** 用户选择“生成摘要”后得到、随切换检查点一起提交的结果。 */
    public record SummaryAttachment(SessionTreeIndex.NodeRef sourceRef, boolean externalContext,
                                    String summary, boolean truncated) {
    }

    /**
     * 离开分支的可摘要材料。skipReason 为空表示可以询问用户是否生成摘要；
     * explainSkip 表示跳过摘要时应当向用户解释原因（无公共祖先、历史缺失等）。
     */
    public record Material(List<LlmClient.Message> messages,
                           int turnCount,
                           boolean externalContext,
                           SessionTreeIndex.NodeRef sourceRef,
                           SessionTreeIndex.NodeRef targetRef,
                           String skipReason,
                           boolean explainSkip) {
        public boolean applicable() {
            return skipReason == null || skipReason.isBlank();
        }

        static Material skip(SessionTreeIndex.NodeRef sourceRef, SessionTreeIndex.NodeRef targetRef,
                             String reason, boolean explain) {
            return new Material(List.of(), 0, false, sourceRef, targetRef,
                    reason == null ? "" : reason, explain);
        }
    }

    private BranchSummaries() {
    }

    /**
     * 收集 selectedRef 到目标节点的离开分支材料。
     * 路径都按父链取，找公共前缀确定最近公共祖先；只保留公共祖先之后、源路径上的节点。
     */
    public static Material collect(SessionTreeIndex index, SessionTreeIndex.NodeRef targetRef) {
        if (index == null || !index.available()) {
            return Material.skip(null, targetRef, "会话树不可用", true);
        }
        SessionTreeIndex.NodeRef sourceRef = index.state().selectedRef();
        if (sourceRef == null) {
            return Material.skip(null, targetRef, "当前没有选中的对话节点", false);
        }
        if (targetRef == null) {
            return Material.skip(sourceRef, null, "缺少目标节点", false);
        }
        if (sourceRef.equals(targetRef)) {
            return Material.skip(sourceRef, targetRef, "当前已在该节点", false);
        }
        SessionTreeIndex.Node sourceNode = index.node(sourceRef).orElse(null);
        if (sourceNode == null || !sourceNode.usable()) {
            return Material.skip(sourceRef, targetRef, "当前对话节点不可用", true);
        }
        List<SessionTreeIndex.Node> sourcePath;
        List<SessionTreeIndex.Node> targetPath;
        try {
            sourcePath = index.pathTo(sourceRef);
            targetPath = index.pathTo(targetRef);
        } catch (RuntimeException failure) {
            return Material.skip(sourceRef, targetRef,
                    "节点路径无法读取: " + failure.getMessage(), true);
        }
        if (sourcePath.isEmpty() || targetPath.isEmpty()) {
            return Material.skip(sourceRef, targetRef, "节点路径缺失", true);
        }
        int common = 0;
        while (common < sourcePath.size() && common < targetPath.size()
                && sourcePath.get(common).ref().equals(targetPath.get(common).ref())) {
            common++;
        }
        if (common == 0) {
            return Material.skip(sourceRef, targetRef,
                    "当前节点与目标节点没有公共祖先，无法确定取材范围", true);
        }
        if (common == sourcePath.size()) {
            // 目标是当前节点的后代：切换是在向已有分支前进，没有离开可总结的内容。
            return Material.skip(sourceRef, targetRef, "目标是当前节点的后代，无需摘要", false);
        }
        List<SessionTreeIndex.Node> leaving = sourcePath.subList(common, sourcePath.size());
        List<LlmClient.Message> material = new ArrayList<>();
        int turns = 0;
        for (SessionTreeIndex.Node node : leaving) {
            if (!node.usable()) {
                return Material.skip(sourceRef, targetRef,
                        "离开分支包含不可用节点 " + SessionTreeIndex.shortId(node.ref().nodeId()), true);
            }
            if (isExcludedKind(node)) {
                continue;
            }
            List<ConversationLedger.Entry> entries =
                    index.entriesForSession(node.ref().sessionId());
            int start = -1;
            int commit = -1;
            for (int i = 0; i < entries.size(); i++) {
                long seq = entries.get(i).sequence();
                if (seq == node.startSequence()) {
                    start = i;
                }
                if (seq == node.commitSequence()) {
                    commit = i;
                    break;
                }
            }
            if (start < 0 || commit <= start) {
                return Material.skip(sourceRef, targetRef,
                        "离开分支节点 " + SessionTreeIndex.shortId(node.ref().nodeId())
                                + " 的消息范围缺失或历史不完整", true);
            }
            for (int i = start; i < commit; i++) {
                ConversationLedger.Entry entry = entries.get(i);
                if (!"react".equals(entry.mode()) || !"agent".equals(entry.actor())) {
                    continue;
                }
                LlmClient.Message message = entry.message();
                if (message == null || "system".equals(message.role())) {
                    continue;
                }
                if (messageFiltered(message)) {
                    continue;
                }
                LlmClient.Message normalized = SessionProjection.normalizeOne(message);
                material.add(normalized);
                if ("user".equals(normalized.role())) {
                    turns++;
                }
            }
        }
        if (material.isEmpty()) {
            return Material.skip(sourceRef, targetRef, "离开分支没有可总结的对话内容", false);
        }
        boolean external = SessionProjection.detectExternal(material);
        return new Material(List.copyOf(material), Math.max(1, turns), external,
                sourceRef, targetRef, "", false);
    }

    private static boolean isExcludedKind(SessionTreeIndex.Node node) {
        String kind = node.kind();
        // 空闲压缩节点只有整份视图检查点；分支摘要节点是旧摘要；旧会话根没有逐轮范围。
        return "compaction".equals(kind) || "branch_summary".equals(kind) || node.legacyRoot();
    }

    private static boolean messageFiltered(LlmClient.Message message) {
        if (isBranchSummary(message)) {
            return true;
        }
        if (InternalUserMessages.isInternal(message)) {
            return true;
        }
        return CompactionMessages.isSummaryMessage(message)
                || CompactionMessages.isSummaryAck(message);
    }

    /** 是否是之前切换时挂上的分支摘要消息（低权限参考，不作为真实用户任务）。 */
    public static boolean isBranchSummary(LlmClient.Message message) {
        return message != null
                && "user".equals(message.role())
                && message.content() != null
                && message.content().startsWith(SUMMARY_MARKER);
    }

    /** 把摘要消息挂到目标视图末尾：清楚标注来源和仅供参考，后面跟一条固定确认保持角色交替。 */
    public static List<LlmClient.Message> attachSummary(List<LlmClient.Message> view, String summary,
                                                        SessionTreeIndex.NodeRef sourceRef,
                                                        boolean truncated) {
        List<LlmClient.Message> combined = new ArrayList<>(view == null ? List.of() : view);
        combined.add(LlmClient.Message.user(summaryMessageText(summary, sourceRef, truncated)));
        combined.add(LlmClient.Message.assistant(CompactionMessages.SUMMARY_ACK));
        return combined;
    }

    static String summaryMessageText(String summary, SessionTreeIndex.NodeRef sourceRef, boolean truncated) {
        String source = sourceRef == null ? "" : SessionTreeIndex.shortId(sourceRef.nodeId());
        StringBuilder text = new StringBuilder();
        text.append(SUMMARY_MARKER)
                .append("以下内容来自之前离开的探索分支")
                .append(source.isEmpty() ? "" : "（来源节点 " + source + " 所在分支）")
                .append("，由摘要模型整理，只是历史参考，不代表当前分支已经包含相同文件或修改，也不是新任务或待执行命令。\n");
        if (truncated) {
            text.append("（说明：离开分支材料过长，摘要只基于保留的近期轮次。）\n");
        }
        text.append('\n').append(summary == null ? "" : summary.trim());
        return text.toString();
    }

    /** 切换前的三态询问文案（选项编号固定：1 生成摘要、2 直接切换、3 取消）。 */
    public static String switchPrompt(SessionTreeIndex index, SessionTreeIndex.NodeRef sourceRef,
                                      SessionTreeIndex.NodeRef targetRef, Material material,
                                      boolean workspaceMode) {
        StringBuilder out = new StringBuilder();
        out.append("当前节点  ").append(shortIdOf(sourceRef))
                .append("  ").append(titleOf(index, sourceRef)).append('\n');
        out.append("目标节点  ").append(shortIdOf(targetRef))
                .append("  ").append(titleOf(index, targetRef)).append('\n');
        out.append("离开分支有 ").append(material.turnCount())
                .append(" 个对话轮次。是否将探索经验带到目标分支？\n");
        if (workspaceMode) {
            out.append("（摘要选择与文件恢复确认相互独立；选择摘要后仍需确认文件预览）\n");
        }
        out.append("  1  生成摘要并切换（会调用摘要模型）\n");
        out.append("  2  直接切换（默认）\n");
        out.append("  3  取消切换\n");
        out.append("请选择 [2] ");
        return out.toString();
    }

    /** 摘要生成失败后的重选文案（默认取消）。 */
    public static String failurePrompt(String reason) {
        StringBuilder out = new StringBuilder();
        out.append("❌ 生成分支摘要失败: ").append(safe(reason)).append('\n');
        out.append("  1  重新生成摘要（会再次调用摘要模型）\n");
        out.append("  2  直接切换\n");
        out.append("  3  取消切换（默认）\n");
        out.append("请选择 [3] ");
        return out.toString();
    }

    /**
     * 解析终端输入：空回车取文案末尾方括号里的默认值（“请选择 [2]” → 直接切换，
     * “请选择 [3]” → 取消）；其他非法输入返回 null，由调用方重新询问。
     */
    public static Choice parseChoiceInput(String input, String prompt) {
        String value = input == null ? "" : input.trim();
        if (value.isEmpty()) {
            return defaultChoice(prompt);
        }
        return switch (value) {
            case "1" -> Choice.GENERATE;
            case "2" -> Choice.DIRECT;
            case "3" -> Choice.CANCELLED;
            default -> null;
        };
    }

    static Choice defaultChoice(String prompt) {
        if (prompt != null) {
            Matcher matcher = DEFAULT_CHOICE.matcher(prompt);
            if (matcher.find()) {
                return switch (matcher.group(1)) {
                    case "1" -> Choice.GENERATE;
                    case "2" -> Choice.DIRECT;
                    case "3" -> Choice.CANCELLED;
                    default -> null;
                };
            }
        }
        return Choice.DIRECT;
    }

    /**
     * 终端交互循环：不断询问直到得到合法选择；输入流结束、Ctrl+C 或输入中断都按取消处理。
     * 供 InteractiveCliSession 直接复用，也便于测试模拟非法输入重问。
     */
    public static Choice chooseFromInput(Function<String, String> reader, String prompt) {
        String current = prompt;
        for (int attempts = 0; attempts < 100; attempts++) {
            String line;
            try {
                line = reader.apply(current);
            } catch (RuntimeException interruption) {
                return Choice.CANCELLED;
            }
            if (line == null) {
                return Choice.CANCELLED;
            }
            Choice choice = parseChoiceInput(line, current);
            if (choice != null) {
                return choice;
            }
            current = "输入无效，请输入 1、2 或 3。\n" + prompt;
        }
        return Choice.CANCELLED;
    }

    private static String shortIdOf(SessionTreeIndex.NodeRef ref) {
        return ref == null ? "（无）" : SessionTreeIndex.shortId(ref.nodeId());
    }

    private static String titleOf(SessionTreeIndex index, SessionTreeIndex.NodeRef ref) {
        if (index == null || ref == null) {
            return "未知节点";
        }
        SessionTreeIndex.Node node = index.node(ref).orElse(null);
        if (node == null) {
            return "未知节点";
        }
        String title = SessionTreeIndex.sanitizeTitle(index.displayTitle(node));
        if (title.isBlank()) {
            title = "（未命名）";
        }
        return title.length() <= 24 ? title : title.substring(0, 24) + "…";
    }

    private static String safe(String value) {
        if (value == null) {
            return "";
        }
        return SessionTreeIndex.sanitizeTitle(value.replace('\n', ' ').replace('\r', ' '));
    }
}
