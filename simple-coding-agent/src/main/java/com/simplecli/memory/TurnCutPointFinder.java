package com.simplecli.memory;

import com.simplecli.llm.LlmClient;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * 轮次边界感知的切割算法：从对话末尾反向累加 token，找到保留最近 {@code keepRecentTokens}
 * 的合法切点。
 *
 * <p>为什么不能直接按“最近 N 条消息”截断：一个用户任务（轮次）通常包含多次模型调用和工具执行，
 * 中间穿插 assistant(tool_call) 与 tool(result)。如果切在 tool 消息或工具调用中间，会把成对的
 * tool_call / tool_result 拆开，供应商会直接拒绝请求，或者丢掉当前任务已经完成的工具证据。</p>
 *
 * <p>算法分三步，全部是线性扫描，每条消息的 token 只估算一次：</p>
 * <ol>
 *   <li>反向累加尾部消息 token，找到刚好达到 keepRecentTokens 的下标 breakIndex；</li>
 *   <li>在 [startIndex, size) 内收集所有合法切点（真实 user 消息、摘要消息、assistant 消息之前），
 *       取第一个下标 >= breakIndex 的切点；如果后面没有切点（例如末尾是一大段工具结果），
 *       退回最后一个合法切点，宁可多保留一些也不破坏协议；</li>
 *   <li>如果切点不是轮次起点（落在 assistant 消息前），向前找到本轮的用户消息作为 turnStartIndex，
 *       标记 splitTurn=true，供上层生成“当前任务进度摘要”。</li>
 * </ol>
 *
 * <p>显式降级：如果整段历史不超过保留预算，或者范围内没有任何合法切点（例如只有一条超长用户消息），
 * 返回 {@code firstKeptEntryIndex = startIndex, splitTurn = false}，表示“保留全部、本次不压缩”，
 * 由调用方保持原历史不变，绝不强行切出协议不完整的上下文。</p>
 */
public final class TurnCutPointFinder {
    private TurnCutPointFinder() {
    }

    /** 使用默认消息 token 估算器，自动跳过开头的 system 消息。 */
    public static CutPoint findCutPoint(List<LlmClient.Message> history, int keepRecentTokens) {
        int start = CompactionMessages.systemEnd(history);
        return findCutPoint(history, start, keepRecentTokens, TokenBudget::estimateMessageTokens);
    }

    /**
     * @param history          完整消息列表（可包含 system）
     * @param startIndex       可被摘要/切割的起始下标（通常是 system 之后，或已有摘要之后）
     * @param keepRecentTokens 希望保留的最近上下文 token 目标
     * @param estimator        单条消息 token 估算器；测试可注入确定性实现
     */
    public static CutPoint findCutPoint(List<LlmClient.Message> history, int startIndex,
                                        int keepRecentTokens, ToIntFunction<LlmClient.Message> estimator) {
        if (history == null || history.isEmpty()) {
            return new CutPoint(Math.max(0, startIndex), -1, false);
        }
        int size = history.size();
        int start = Math.max(0, Math.min(startIndex, size));
        if (start >= size) {
            return new CutPoint(start, -1, false);
        }
        int keep = Math.max(1, keepRecentTokens);
        ToIntFunction<LlmClient.Message> estimate = estimator == null
                ? TokenBudget::estimateMessageTokens
                : estimator;

        // 第一步：每条消息只估算一次，同时得到区间总 token。
        int[] tokens = new int[size - start];
        int total = 0;
        for (int index = start; index < size; index++) {
            int value = Math.max(0, estimate.applyAsInt(history.get(index)));
            tokens[index - start] = value;
            total = saturatingAdd(total, value);
        }
        if (total <= keep) {
            // 整段历史都在保留预算内：全部保留，不做切割。
            return new CutPoint(start, -1, false);
        }

        int accumulated = 0;
        int breakIndex = start;
        for (int index = size - 1; index >= start; index--) {
            accumulated = saturatingAdd(accumulated, tokens[index - start]);
            if (accumulated >= keep) {
                breakIndex = index;
                break;
            }
        }

        // 第二步：收集合法切点。tool 消息和注入消息永远不在候选里。
        List<Integer> cutPoints = new ArrayList<>();
        for (int index = start; index < size; index++) {
            if (CompactionMessages.isCutPointMessage(history.get(index))) {
                cutPoints.add(index);
            }
        }
        if (cutPoints.isEmpty()) {
            // 没有合法切点：显式降级为“不切割”，由上层决定是否报错或放弃压缩。
            return new CutPoint(start, -1, false);
        }

        int cutIndex = -1;
        for (int candidate : cutPoints) {
            if (candidate >= breakIndex) {
                cutIndex = candidate;
                break;
            }
        }
        if (cutIndex < 0) {
            // 目标位置之后没有合法切点（典型情况：末尾是超大工具结果），退到最后一个合法切点。
            cutIndex = cutPoints.get(cutPoints.size() - 1);
        }
        if (cutIndex <= start) {
            return new CutPoint(start, -1, false);
        }

        // 第三步：判断是否切在一个轮次中间。
        LlmClient.Message cutMessage = history.get(cutIndex);
        if (CompactionMessages.isTurnStartMessage(cutMessage)) {
            return new CutPoint(cutIndex, cutIndex, false);
        }
        int turnStart = -1;
        for (int index = cutIndex - 1; index >= start; index--) {
            if (CompactionMessages.isTurnStartMessage(history.get(index))) {
                turnStart = index;
                break;
            }
        }
        if (turnStart >= 0) {
            return new CutPoint(cutIndex, turnStart, true);
        }
        // 切点前找不到轮次起点（例如可压缩区间第一条就是 assistant）：按非切分轮次处理，
        // 前面的内容全部进入历史摘要，保留区从这条 assistant 开始。
        return new CutPoint(cutIndex, -1, false);
    }

    private static int saturatingAdd(int current, int incoming) {
        long sum = (long) current + Math.max(0, incoming);
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }
}
