package com.simplecli.hitl;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 终端 HITL 审批处理器
 *
 * 在终端展示审批请求，等待用户键盘输入后返回决策。文本交互复用
 * {@link TextApprovalPrompter}；本类负责启用开关、并发串行化和本会话授权缓存。
 *
 * 支持的交互选项：
 *   y / Enter - 批准本次操作
 *   a         - 批准本次会话所有后续同类危险操作（工具维度；MCP 支持 server 维度）
 *   n         - 拒绝本次操作
 *   s         - 跳过本步骤（SKIPPED）
 *   m         - 修改参数后执行（进入参数输入模式）
 *
 * 并发安全：
 *   requestApproval 方法整体 synchronized，确保多 Agent 并行场景下同一时刻只有一个
 *   审批提示活跃，避免 stdout 串扰与 stdin 争抢。
 */
public class TerminalHitlHandler implements HitlHandler {

    private volatile boolean enabled;

    // 本次会话中已批准"全部放行"的集合（并发安全）
    private final Set<String> approvedAllByTool = ConcurrentHashMap.newKeySet();
    private final Set<String> approvedAllByServer = ConcurrentHashMap.newKeySet();

    private final PrintStream out;
    private final TextApprovalPrompter textPrompt;

    public TerminalHitlHandler(boolean enabled) {
        this(enabled,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                System.out);
    }

    /**
     * 包可见构造器：允许测试注入自定义 stdin / stdout。
     */
    TerminalHitlHandler(boolean enabled, BufferedReader in, PrintStream out) {
        this.enabled = enabled;
        this.out = out;
        this.textPrompt = new TextApprovalPrompter(in, out);
    }

    @Override
    public void onAutoDenied(String toolName, String reason) {
        out.println("  ⊘ auto 未放行 " + toolName + "：" + reason + "（已交回模型处理）");
    }

    @Override
    public void onAutoApproved(String toolName, String reason) {
        out.println("  ✓ auto 已放行 " + toolName + "：" + reason);
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 展示审批请求并收集决策；整体 synchronized 以便并发 Agent 调用时序列化。
     *
     * <p>本会话"全部放行"缓存与启用开关由本处理器维护；文本交互（选项、范围选择、
     * 参数编辑）复用 {@link TextApprovalPrompter}，按返回结果记录授权范围。</p>
     */
    @Override
    public synchronized ApprovalResult requestApproval(ApprovalRequest request) {
        String mcpServer = ApprovalPolicy.mcpServerName(request.toolName());
        boolean sensitivePerCall = request.sensitiveNotice() != null && !request.sensitiveNotice().isBlank();
        if (!sensitivePerCall && isApprovedAllByTool(request.toolName())) {
            out.println("  [HITL] " + request.toolName() + " 已在本次会话中全部放行，自动通过");
            return ApprovalResult.approveAll();
        }
        if (!sensitivePerCall && isApprovedAllByServer(mcpServer)) {
            out.println("  [HITL] MCP server " + mcpServer + " 已在本次会话中全部放行，自动通过");
            return ApprovalResult.approveAllByServer();
        }

        ApprovalResult result = textPrompt.prompt(request);
        if (result.isApprovedAllForTool()) {
            approvedAllByTool.add(request.toolName());
        } else if (result.isApprovedAllForServer() && mcpServer != null) {
            approvedAllByServer.add(mcpServer);
        }
        return result;
    }

    /**
     * 清除本次会话中积累的"全部放行"记录
     * 在 /clear 或新会话开始时调用
     */
    @Override
    public void clearApprovedAll() {
        approvedAllByTool.clear();
        approvedAllByServer.clear();
    }

    @Override
    public void clearApprovedAllForServer(String serverName) {
        if (serverName != null) {
            approvedAllByServer.remove(serverName);
        }
    }

    @Override
    public boolean isApprovedAllByTool(String toolName) {
        return toolName != null && approvedAllByTool.contains(toolName);
    }

    @Override
    public boolean isApprovedAllByServer(String serverName) {
        return serverName != null && approvedAllByServer.contains(serverName);
    }
}
