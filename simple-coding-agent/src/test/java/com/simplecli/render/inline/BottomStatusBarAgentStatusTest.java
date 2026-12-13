package com.simplecli.render.inline;

import com.simplecli.agent.Agent;
import com.simplecli.llm.DeepSeekClient;
import com.simplecli.tui.BottomStatusBar;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 应用接缝测试：Agent.currentStatus 产生的 StatusInfo 经 BottomStatusBar 渲染后，
 * 状态栏显示当前供应商的产品名（DeepSeek V4.1 Flash），不显示请求 ID 或旧模型 ID。
 *
 * <p>这个用例原来在 BottomStatusBarTest 里；BottomStatusBar 拆到 simple-tui 模块时，
 * 纯格式化用例随之搬走，这个依赖 Agent 的衔接用例留在应用侧。
 */
class BottomStatusBarAgentStatusTest {

    @Test
    void deepseekStatusUsesCurrentProductNameInsteadOfRequestId() {
        var agent = new Agent(new DeepSeekClient("synthetic-key", "deepseek-flash"));
        String line = BottomStatusBar.formatStatusLines(agent.currentStatus("idle"), 180).get(1).toString();
        assertTrue(line.contains("DeepSeek V4.1 Flash"));
        assertFalse(line.contains("deepseek-v4-flash"));
    }
}
