package com.simplecli.render;

import com.simplecli.hitl.ApprovalRequest;
import com.simplecli.hitl.ApprovalResult;
import com.simplecli.hitl.TextApprovalPrompter;
import com.simplecli.llm.LlmClient;
import com.simplecli.tui.StatusInfo;
import com.simplecli.tui.AnsiStyle;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Plain 渲染器：纯 println 模式，等价 phase-15 行为，无折叠、无状态栏。
 *
 * <p>同时充当 inline / lanterna 两套实现的回退基线——任何高级特性都退化成普通文本。
 */
public final class PlainRenderer implements Renderer {

    private final PrintStream out;
    private final BufferedReader in;
    private final TextApprovalPrompter textPrompt;

    public PlainRenderer() {
        this(System.out, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
    }

    PlainRenderer(PrintStream out, BufferedReader in) {
        this.out = out;
        this.in = in;
        this.textPrompt = new TextApprovalPrompter(in, out);
    }

    @Override
    public void start() {
        // no-op
    }

    @Override
    public void close() {
        // no-op：不接管 System.out / System.in，启动者自己管生命周期
    }

    @Override
    public PrintStream stream() {
        return out;
    }

    @Override
    public void appendToolCalls(List<LlmClient.ToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return;
        }
        for (String line : ToolCallLabels.groupedDetailLines(ToolCallLabels.groupByName(toolCalls))) {
            out.println(line);
        }
    }

    @Override
    public void appendDiff(String filePath, String before, String after) {
        out.println();
        out.println(AnsiStyle.heading("📝 " + (filePath == null ? "(unnamed)" : filePath)));
        if (before == null && after != null) {
            out.println(AnsiStyle.subtle("  (新建文件，" + after.length() + " 字符)"));
            return;
        }
        if (before != null && after == null) {
            out.println(AnsiStyle.subtle("  (删除文件)"));
            return;
        }
        // Day 4 才做行内 diff；plain 模式只打印长度变化提示。
        int beforeLen = before == null ? 0 : before.length();
        int afterLen = after == null ? 0 : after.length();
        out.println(AnsiStyle.subtle("  " + beforeLen + " → " + afterLen + " 字符"));
    }

    @Override
    public void updateStatus(StatusInfo status) {
        // plain 模式没有状态栏
    }

    @Override
    public ApprovalResult promptApproval(ApprovalRequest request) {
        // 文本审批交互与 TerminalHitlHandler 共用同一份（授权缓存由
        // RendererHitlHandler 按返回结果记录），这里只负责本渲染器的输入输出。
        return textPrompt.prompt(request);
    }

    @Override
    public int openPalette(String title, List<String> items) {
        if (items == null || items.isEmpty()) {
            return -1;
        }
        out.println();
        out.println(AnsiStyle.heading("📋 " + (title == null ? "请选择" : title)));
        for (int i = 0; i < items.size(); i++) {
            out.printf("  [%d] %s%n", i + 1, items.get(i));
        }
        out.print("> ");
        out.flush();
        try {
            String line = in.readLine();
            if (line == null || line.isBlank()) {
                return -1;
            }
            int idx = Integer.parseInt(line.trim()) - 1;
            return (idx >= 0 && idx < items.size()) ? idx : -1;
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }
}
