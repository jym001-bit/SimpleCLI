package com.simplecli.memory;

/**
 * 一次按 token 目标切分对话历史的合法切点。
 *
 * @param firstKeptEntryIndex 保留区第一条消息在原列表中的下标；切点只可能落在 user/assistant 消息前
 * @param turnStartIndex      当前轮次（一个用户任务）起点下标；未切在轮次中间时为切点自身或 -1
 * @param splitTurn           是否切在一个轮次中间（需要额外生成“当前任务进度摘要”）
 */
public record CutPoint(int firstKeptEntryIndex, int turnStartIndex, boolean splitTurn) {
    public boolean keepsEverything(int startIndex) {
        return firstKeptEntryIndex <= startIndex;
    }
}
