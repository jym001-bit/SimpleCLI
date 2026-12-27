package com.simplecli.cli;

import com.simplecli.agent.Agent;
import com.simplecli.browser.BrowserAuditMetadata;
import com.simplecli.hitl.SwitchableHitlHandler;
import com.simplecli.harness.BetterHarnessRunner;
import com.simplecli.llm.LlmClient;
import com.simplecli.config.ModelCatalog;
import com.simplecli.memory.LongTermMemory;
import com.simplecli.memory.MemoryEntry;
import com.simplecli.memory.ExternalContextTracker;
import com.simplecli.memory.MemoryManager;
import com.simplecli.render.Renderer;
import com.simplecli.tui.StatusInfo;
import com.simplecli.render.inline.InlineRenderer;
import com.simplecli.mcp.McpServerManager;
import com.simplecli.mcp.McpServerStatus;
import com.simplecli.hitl.ApprovalPolicy;
import com.simplecli.policy.AuditLog;
import com.simplecli.snapshot.RestoreResult;
import com.simplecli.snapshot.SnapshotService;
import com.simplecli.snapshot.TurnSnapshot;
import com.simplecli.skill.SkillRegistry;
import com.simplecli.tui.AnsiStyle;
import com.simplecli.tui.TerminalTable;
import com.simplecli.tui.TerminalMarkdownRenderer;
import org.jline.utils.AttributedString;
import org.jline.console.CmdDesc;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;


/**
 * 结果展示层：状态栏信息、启动画面、命令提示、导出渲染与各类命令输出的格式化。
 * 阶段 5 步骤 3 从 Main 原样搬出，行为保持一致。
 */
final class CliStatusDisplay {

    private static final String VERSION = "16.2.0-rc.1";

    private static final Pattern SENSITIVE_FLAG_VALUE = Pattern.compile(
            "(?i)(--?(?:api[_-]?key|authorization|password|passwd|secret|token)\\s+)(\\S+)");
    private static final Pattern SENSITIVE_ASSIGNMENT = Pattern.compile(
            "(?i)((?:api[_-]?key|authorization|password|passwd|secret|token)\\s*[=:]\\s*)(\\S+)");

    private static final String DEFAULT_CHROME_DEVTOOLS_MCP_JSON = """
            {
              "mcpServers": {
                "chrome-devtools": {
                  "command": "npx",
                  "args": ["-y", "chrome-devtools-mcp@latest", "--isolated=true"]
                }
              }
            }
            """;


    record StartupScreenInfo(
            String model,
            String provider,
            long mcpReady,
            int mcpTotal,
            int mcpTools,
            int skillsEnabled,
            int skillsTotal,
            String note
    ) {
    }


    static String formatBetterHarnessProgress(BetterHarnessRunner.ProgressEvent event) {
        if (event == null) {
            return "0/0 · 等待进度";
        }
        return event.completed() + "/" + event.total() + " · " + event.message();
    }


    static String renderBetterHarnessMarkdown(String markdown, int terminalColumns) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        return TerminalMarkdownRenderer.render(markdown, terminalColumns);
    }


    static boolean defaultSpaciousPrompt(boolean statusBarAvailable) {
        return false;
    }


    static void printSubmittedPrompt(PrintStream out, String input) {
        String visible = input == null ? "" : input.strip();
        if (visible.isEmpty()) {
            return;
        }
        out.println(AnsiStyle.userMessageBlock(visible, terminalColumns()));
    }


    static void printSubmittedInput(Renderer renderer, PrintStream out, String input) {
        String visible = redactSensitiveInput(input);
        if (renderer instanceof InlineRenderer inline) {
            inline.printSubmittedPrompt(visible);
        } else {
            printSubmittedPrompt(out, visible);
        }
    }


    static String redactSensitiveInput(String input) {
        if (input == null || input.isBlank()) {
            return input;
        }
        String redacted = SENSITIVE_FLAG_VALUE.matcher(input).replaceAll("$1***");
        return SENSITIVE_ASSIGNMENT.matcher(redacted).replaceAll("$1***");
    }


    private static int terminalColumns() {
        String configured = System.getProperty("simplecli.render.columns");
        if (configured != null && !configured.isBlank()) {
            try {
                return Math.max(20, Integer.parseInt(configured.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        String columns = System.getenv("COLUMNS");
        if (columns != null && !columns.isBlank()) {
            try {
                return Math.max(20, Integer.parseInt(columns.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return 120;
    }


    record SlashCommandHint(String insertText, String display, String description) {
    }


    static List<SlashCommandHint> slashCommandHints() {
        return List.of(
                new SlashCommandHint("/model", "/model", "弹出面板：先选供应商，再选模型"),
                new SlashCommandHint("/model list", "/model list", "查看模型列表与能力"),
                new SlashCommandHint("/model info ", "/model info [模型ID]", "查看模型详细配置"),
                new SlashCommandHint("/model refresh ", "/model refresh <provider>", "手动刷新模型列表"),
                new SlashCommandHint("/model add ", "/model add <provider> <模型ID>", "添加或更新模型能力"),
                new SlashCommandHint("/model deepseek", "/model deepseek", "查看 DeepSeek 的模型列表"),
                new SlashCommandHint("/model glm", "/model glm", "查看 GLM 的模型列表"),
                new SlashCommandHint("/model hunyuan", "/model hunyuan", "查看混元的模型列表"),
                new SlashCommandHint("/model step", "/model step", "查看 StepFun 的模型列表"),
                new SlashCommandHint("/model kimi", "/model kimi", "查看 Kimi 的模型列表"),
                new SlashCommandHint("/model opencode-go", "/model opencode-go", "查看 OpenCode Go 的模型列表"),
                new SlashCommandHint("/model freellmapi", "/model freellmapi", "查看本地 FreeLLMAPI 的模型列表"),
                new SlashCommandHint("/model xfyun", "/model xfyun", "查看讯飞星辰 MaaS 的模型列表"),
                new SlashCommandHint("/model agnes", "/model agnes", "查看 Agnes 的模型列表"),
                new SlashCommandHint("/model deepseek/deepseek-flash", "/model deepseek/deepseek-flash", "切换到 DeepSeek V4.1 Flash（默认，支持图片）"),
                new SlashCommandHint("/model glm/glm-5.3-flash", "/model glm/glm-5.3-flash", "切换到 GLM-5.3-Flash"),
                new SlashCommandHint("/config provider freellmapi ", "/config provider freellmapi <选项>", "配置本地 FreeLLMAPI provider"),
                new SlashCommandHint("/config provider hunyuan ", "/config provider hunyuan <选项>", "配置混元 provider"),
                new SlashCommandHint("/config provider xfyun ", "/config provider xfyun <选项>", "配置讯飞星辰 MaaS provider"),
                new SlashCommandHint("/config provider agnes ", "/config provider agnes <选项>", "配置 Agnes provider"),
                new SlashCommandHint("/plan", "/plan", "下一条任务使用 Plan-and-Execute 模式"),
                new SlashCommandHint("/plan ", "/plan <任务内容>", "直接用计划模式执行这条任务"),
                new SlashCommandHint("/team", "/team", "下一条任务使用 Multi-Agent 协作模式"),
                new SlashCommandHint("/team ", "/team <任务内容>", "直接用多 Agent 协作执行这条任务"),
                new SlashCommandHint("/mode", "/mode", "查看模式（Shift+Tab 循环切换）"),
                new SlashCommandHint("/mode auto", "/mode auto", "自动审查，低风险命令直接执行（默认）"),
                new SlashCommandHint("/mode plan", "/mode plan", "每条输入先规划，审阅后执行"),
                new SlashCommandHint("/mode ask", "/mode ask", "审批：全部危险操作都确认"),
                new SlashCommandHint("/hitl", "/hitl", "查看 HITL 状态"),
                new SlashCommandHint("/hitl on", "/hitl on", "全部危险操作都确认"),
                new SlashCommandHint("/hitl default", "/hitl default", "切回 auto（默认）"),
                new SlashCommandHint("/browser", "/browser", "查看浏览器会话状态"),
                new SlashCommandHint("/browser connect", "/browser connect", "复用已允许远程调试的登录态 Chrome"),
                new SlashCommandHint("/browser connect ", "/browser connect <port>", "旧式 CDP 端口连接"),
                new SlashCommandHint("/browser status", "/browser status", "查看浏览器会话状态"),
                new SlashCommandHint("/browser tabs", "/browser tabs", "查看 shared 模式真实 Chrome tab"),
                new SlashCommandHint("/browser disconnect", "/browser disconnect", "切回 isolated 浏览器模式"),
                new SlashCommandHint("/wechat", "/wechat", "扫码绑定并启动微信 iLink 通道"),
                new SlashCommandHint("/wechat setup", "/wechat setup", "重新扫码绑定并启动微信通道"),
                new SlashCommandHint("/wechat status", "/wechat status", "查看微信通道状态"),
                new SlashCommandHint("/wechat stop", "/wechat stop", "停止当前进程内微信通道"),
                new SlashCommandHint("/task", "/task", "查看后台任务列表"),
                new SlashCommandHint("/task add ", "/task add <任务内容>", "提交后台任务"),
                new SlashCommandHint("/task cancel ", "/task cancel <task_id>", "取消后台任务"),
                new SlashCommandHint("/task log ", "/task log <task_id>", "查看后台任务结果"),
                new SlashCommandHint("/mcp", "/mcp", "查看 MCP server 状态"),
                new SlashCommandHint("/mcp restart ", "/mcp restart <name>", "重启 MCP server"),
                new SlashCommandHint("/mcp logs ", "/mcp logs <name>", "查看 MCP server 日志"),
                new SlashCommandHint("/mcp disable ", "/mcp disable <name>", "禁用 MCP server"),
                new SlashCommandHint("/mcp enable ", "/mcp enable <name>", "启用 MCP server"),
                new SlashCommandHint("/mcp trust ", "/mcp trust <name>", "确认并启动项目级 MCP server"),
                new SlashCommandHint("/mcp resources ", "/mcp resources <name>", "查看 MCP resources"),
                new SlashCommandHint("/mcp prompts ", "/mcp prompts <name>", "查看 MCP prompts"),
                new SlashCommandHint("/policy", "/policy", "查看安全策略状态"),
                new SlashCommandHint("/config", "/config", "打开配置 palette（只读视图 + 切换提示）"),
                new SlashCommandHint("/audit", "/audit", "查看今日最近 10 条危险工具审计"),
                new SlashCommandHint("/audit ", "/audit [N]", "查看今日最近 N 条危险工具审计"),
                new SlashCommandHint("/snapshot", "/snapshot", "查看最近 Side-Git 快照"),
                new SlashCommandHint("/snapshot status", "/snapshot status", "查看 Side-Git 快照状态"),
                new SlashCommandHint("/snapshot clean", "/snapshot clean", "清理当前项目 Side-Git 快照"),
                new SlashCommandHint("/restore ", "/restore <N>", "恢复到最近第 N 个 pre-turn 快照"),
                new SlashCommandHint("/index", "/index", "索引当前代码库"),
                new SlashCommandHint("/index ", "/index [路径]", "索引指定路径代码库"),
                new SlashCommandHint("/search ", "/search <查询>", "语义检索代码（RAG 辅助）"),
                new SlashCommandHint("/graph ", "/graph <类名>", "查看代码关系图谱"),
                new SlashCommandHint("/clear", "/clear", "清空当前对话历史"),
                new SlashCommandHint("/compact", "/compact", "手动压缩当前对话历史"),
                new SlashCommandHint("/init", "/init", "生成项目级记忆 SIMPLECLI.md"),
                new SlashCommandHint("/init --force", "/init --force", "重写项目级记忆 SIMPLECLI.md"),
                new SlashCommandHint("/history clear", "/history clear", "清空本机输入历史"),
                new SlashCommandHint("/context", "/context", "查看上下文和记忆状态"),
                new SlashCommandHint("/memory", "/memory", "查看记忆状态"),
                new SlashCommandHint("/memory list", "/memory list", "查看长期记忆列表"),
                new SlashCommandHint("/memory search ", "/memory search <关键词>", "搜索当前项目可见长期记忆"),
                new SlashCommandHint("/memory delete ", "/memory delete <id>", "删除单条长期记忆"),
                new SlashCommandHint("/memory verify ", "/memory verify <id>", "确认记忆仍然成立，刷新核实时间"),
                new SlashCommandHint("/memory replace ", "/memory replace <id> <新事实>", "用新内容替换冲突或过时的记忆"),
                new SlashCommandHint("/memory clear", "/memory clear", "清空长期记忆"),
                new SlashCommandHint("/save ", "/save [--global] [--force] <事实内容>", "手动保存项目级或全局长期记忆"),
                new SlashCommandHint("/skill", "/skill", "查看 skill 列表"),
                new SlashCommandHint("/skill list", "/skill list", "查看 skill 列表"),
                new SlashCommandHint("/skill show ", "/skill show <name>", "查看 SKILL.md 全文"),
                new SlashCommandHint("/skill on ", "/skill on <name>", "启用 skill"),
                new SlashCommandHint("/skill off ", "/skill off <name>", "禁用 skill"),
                new SlashCommandHint("/skill trust ", "/skill trust <name>", "信任当前项目的项目级 skill"),
                new SlashCommandHint("/skill reload", "/skill reload", "重新扫描 skill 目录"),
                new SlashCommandHint("/better-harness", "/better-harness", "审查当前项目的 AI 编码工作流"),
                new SlashCommandHint("/better-harness quick", "/better-harness quick", "快速生成 Better Harness 报告"),
                new SlashCommandHint("/better-harness normal", "/better-harness normal", "完整生成 Better Harness 报告"),
                new SlashCommandHint("/better-harness --inline", "/better-harness --inline", "只在终端输出，不写报告文件"),
                new SlashCommandHint("/export", "/export", "导出当前会话对话记录为 Markdown"),
                new SlashCommandHint("/resume", "/resume", "列出当前项目可以恢复的历史会话"),
                new SlashCommandHint("/resume ", "/resume <序号>", "恢复一次历史会话，接着之前的对话继续"),
                new SlashCommandHint("/tree", "/tree", "显示当前会话树、当前节点和快照可用性"),
                new SlashCommandHint("/tree ", "/tree <节点ID>", "按完整或唯一短 ID 查看节点详情"),
                new SlashCommandHint("/switch ", "/switch <节点ID>", "只切换对话，不修改项目文件（跨分支可选附带摘要）"),
                new SlashCommandHint("/switch ", "/switch <节点ID> --workspace", "预览并确认后切换对话和文件（可选附带摘要）"),
                new SlashCommandHint("/recovery", "/recovery", "查看当前项目未完成的文件恢复记录"),
                new SlashCommandHint("/recovery inspect ", "/recovery inspect <operationId>", "只读查看单条待恢复记录详情"),
                new SlashCommandHint("/recovery undo ", "/recovery undo <operationId>", "预览并本地输入 yes 后受限撤销"),
                new SlashCommandHint("/recovery rescan", "/recovery rescan", "修复目录权限或人工处理后重新检查"),
                new SlashCommandHint("/exit", "/exit", "退出 SimpleCLI"),
                new SlashCommandHint("/quit", "/quit", "退出 SimpleCLI")
        );
    }


    private static void printSlashCommandHelp() {
        printSlashCommandHelp(System.out);
    }


    static void printSlashCommandHelp(PrintStream out) {
        out.println("可用命令：");
        for (SlashCommandHint hint : slashCommandHints()) {
            out.println("   " + hint.display() + " - " + hint.description());
        }
        out.println();
    }


    static LinkedHashMap<String, CmdDesc> slashCommandTailTips() {
        LinkedHashMap<String, CmdDesc> tips = new LinkedHashMap<>();
        for (SlashCommandHint hint : slashCommandHints()) {
            tips.computeIfAbsent(hint.insertText(), key ->
                    new CmdDesc().mainDesc(List.of(new AttributedString(hint.description()))));
            tips.computeIfAbsent(hint.display(), key ->
                    new CmdDesc().mainDesc(List.of(new AttributedString(hint.description()))));
        }
        return tips;
    }


    static String formatSlashCommandChoices(int terminalWidth) {
        List<String> commands = slashCommandHints().stream()
                .map(SlashCommandHint::display)
                .distinct()
                .toList();
        int maxLen = commands.stream().mapToInt(String::length).max().orElse(12);
        int colWidth = Math.min(Math.max(maxLen + 4, 18), Math.max(18, terminalWidth));
        int columns = Math.max(1, Math.min(4, terminalWidth / colWidth));
        int rows = (int) Math.ceil(commands.size() / (double) columns);

        StringBuilder sb = new StringBuilder();
        sb.append("可用命令（Tab 补全，Enter 执行）：\n");
        for (int row = 0; row < rows; row++) {
            for (int col = 0; col < columns; col++) {
                int index = col * rows + row;
                if (index >= commands.size()) {
                    continue;
                }
                String command = commands.get(index);
                sb.append(command);
                if (col < columns - 1) {
                    sb.append(" ".repeat(Math.max(2, colWidth - command.length())));
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }


    static void handleExportCommand(PrintStream out, Agent reactAgent) {
        List<LlmClient.Message> history = reactAgent.getConversationHistory();
        if (!hasExportableMessages(history)) {
            out.println("📭 当前没有对话记录可导出\n");
            return;
        }

        Path exportsDir = Path.of(System.getProperty("user.home"), ".simplecli", "exports");
        try {
            Files.createDirectories(exportsDir);
        } catch (IOException e) {
            out.println("❌ 创建导出目录失败: " + e.getMessage() + "\n");
            return;
        }

        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
        Path exportFile = exportsDir.resolve("session-" + timestamp + ".md");

        String markdown = renderConversationExport(history, LocalDateTime.now());

        try {
            Files.writeString(exportFile, markdown);
            out.println("✅ 对话记录已导出: " + exportFile.toAbsolutePath());
            out.println("   共 " + countExportedMessages(history) + " 条消息\n");
        } catch (IOException e) {
            out.println("❌ 写入导出文件失败: " + e.getMessage() + "\n");
        }
    }


    static boolean hasExportableMessages(List<LlmClient.Message> history) {
        return history != null && history.stream()
                .anyMatch(msg -> msg != null);
    }


    static long countExportedMessages(List<LlmClient.Message> history) {
        if (history == null) {
            return 0;
        }
        return history.stream()
                .filter(msg -> msg != null)
                .count();
    }


    static String renderConversationExport(List<LlmClient.Message> history, LocalDateTime exportedAt) {
        StringBuilder md = new StringBuilder();
        md.append("# SimpleCLI 会话导出\n\n");
        md.append("**导出时间**: ").append(exportedAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n\n");
        md.append("---\n\n");

        for (int i = 0; i < history.size(); i++) {
            LlmClient.Message msg = history.get(i);
            if (msg == null) {
                continue;
            }
            String role = msg.role();

            md.append("## ").append(capitalizeRole(role)).append("\n\n");

            // reasoning content
            if (msg.reasoningContent() != null && !msg.reasoningContent().isBlank()) {
                md.append("> **思考过程**:\n> \n");
                for (String line : msg.reasoningContent().replace("\r\n", "\n").split("\n")) {
                    md.append("> ").append(line).append("\n");
                }
                md.append("\n");
            }

            // tool calls
            if (msg.toolCalls() != null && !msg.toolCalls().isEmpty()) {
                md.append("**工具调用**:\n\n");
                for (LlmClient.ToolCall tc : msg.toolCalls()) {
                    String toolName = tc.function() != null ? tc.function().name() : "unknown";
                    String toolArgs = tc.function() != null ? tc.function().arguments() : "{}";
                    md.append("- **").append(toolName).append("**:\n");
                    appendFencedBlock(md, formatJsonArg(toolArgs), "json", "  ");
                    md.append("\n");
                }
            }

            // content
            if (msg.content() != null && !msg.content().isBlank()) {
                if ("tool".equals(role)) {
                    String content = msg.content();
                    if (content.length() > 8000) {
                        content = content.substring(0, 8000) + "\n... (已截断，原始长度 " + msg.content().length() + " 字符)";
                    }
                    appendFencedBlock(md, content, "", "");
                    md.append("\n");
                } else {
                    md.append(msg.content()).append("\n\n");
                }
            }
        }
        return md.toString();
    }


    private static void appendFencedBlock(StringBuilder md, String content, String info, String indent) {
        String fence = markdownFenceFor(content);
        md.append(indent).append(fence);
        if (info != null && !info.isBlank()) {
            md.append(info);
        }
        md.append('\n');
        String normalized = content == null ? "" : content.replace("\r\n", "\n").replace('\r', '\n');
        for (String line : normalized.split("\n", -1)) {
            md.append(indent).append(line).append('\n');
        }
        md.append(indent).append(fence).append("\n");
    }


    static String markdownFenceFor(String content) {
        int longest = 0;
        int current = 0;
        String text = content == null ? "" : content;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '`') {
                current++;
                longest = Math.max(longest, current);
            } else {
                current = 0;
            }
        }
        return "`".repeat(Math.max(3, longest + 1));
    }


    private static String capitalizeRole(String role) {
        return switch (role) {
            case "user" -> "User";
            case "assistant" -> "Assistant";
            case "tool" -> "Tool Result";
            case "system" -> "System";
            default -> role.substring(0, 1).toUpperCase() + role.substring(1);
        };
    }


    private static String formatJsonArg(String json) {
        if (json == null || json.isBlank()) {
            return "{}";
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writerWithDefaultPrettyPrinter()
                    .writeValueAsString(
                            new com.fasterxml.jackson.databind.ObjectMapper().readTree(json));
        } catch (Exception e) {
            return json;
        }
    }


    static void printPolicyStatus(PrintStream out, Agent reactAgent) {
        out.println("🛡️ 安全策略状态：");
        out.println("   项目根: " + reactAgent.getToolRegistry().getProjectPath());
        out.println("   危险工具: " + String.join(", ", ApprovalPolicy.getDangerousTools()) + "，以及所有 mcp__ 前缀工具");
        out.println("   路径围栏: 强制限定在项目根之内（read_file / write_file / edit_file / list_dir / create_project）");
        out.println("   命令黑名单: sudo / rm -rf 全盘 / mkfs / dd of=/dev / fork bomb / curl|sh / find / / chmod 777 / / shutdown");
        out.println("   写入文件上限: 5MB");
        out.println("   命令执行上限: 60 秒，输出 8KB（截断）");
        out.println("   审计目录: " + reactAgent.getToolRegistry().getAuditLog().getAuditDir());
        out.println();
    }


    static void printMcpCommandResult(PrintStream out, String result) {
        out.println(result);
        out.println();
    }


    static void printAuditTail(PrintStream out, Agent reactAgent, String payload) {
        int requested = parseAuditCount(payload, 10);
        List<AuditLog.AuditEntry> entries = reactAgent.getToolRegistry().getAuditLog().readRecent(requested);
        if (entries.isEmpty()) {
            out.println("📭 今日尚无审计记录\n");
            return;
        }
        out.println("📋 最近 " + entries.size() + " 条危险工具审计：");
        for (AuditLog.AuditEntry entry : entries) {
            out.printf("   [%s] %s %s (%dms, approver=%s)%n",
                    entry.outcome().toUpperCase(),
                    entry.timestamp(),
                    entry.tool(),
                    entry.durationMs(),
                    entry.approver());
            if (entry.reason() != null && !entry.reason().isBlank()) {
                out.println("        原因: " + entry.reason());
            }
            BrowserAuditMetadata metadata = entry.metadata();
            if (metadata != null) {
                out.println("        浏览器: mode=" + metadata.browserMode()
                        + ", sensitive=" + metadata.sensitive()
                        + (metadata.targetUrl() == null ? "" : ", url=" + metadata.targetUrl()));
            }
        }
        out.println();
    }


    static void printSnapshotCommand(PrintStream out, SnapshotService snapshotService, String payload) {
        String normalized = payload == null || payload.isBlank() ? "list" : payload.trim().toLowerCase();
        if ("status".equals(normalized)) {
            out.println(snapshotService.status());
            out.println();
            return;
        }
        if ("clean".equals(normalized)) {
            out.println(snapshotService.clean());
            out.println();
            return;
        }
        if (!"list".equals(normalized)) {
            out.println("""
                    ❌ 未知 /snapshot 子命令: %s
                    可用命令：
                      /snapshot
                      /snapshot status
                      /snapshot clean
                      /restore <N>
                    """.formatted(payload).trim());
            out.println();
            return;
        }
        try {
            List<TurnSnapshot> snapshots = snapshotService.listSnapshots(20);
            if (snapshots.isEmpty()) {
                out.println("📭 暂无 Side-Git 快照\n");
                return;
            }
            out.println("📸 最近 " + snapshots.size() + " 条 Side-Git 快照：");
            int preTurnIndex = 0;
            for (TurnSnapshot snapshot : snapshots) {
                String restoreHint = "";
                if ("pre-turn".equals(snapshot.phase().label())) {
                    preTurnIndex++;
                    restoreHint = "  /restore " + preTurnIndex;
                }
                out.printf("   %s %-11s %-18s %s%s%n",
                        snapshot.shortCommitId(),
                        snapshot.phase().label(),
                        snapshot.turnId(),
                        snapshot.createdAt(),
                        restoreHint);
            }
            out.println();
        } catch (Exception e) {
            out.println("❌ 读取快照失败: " + e.getMessage() + "\n");
        }
    }


    static void printRestoreCommand(PrintStream out, SnapshotService snapshotService, String payload) {
        int offset = parseAuditCount(payload, 1);
        try {
            RestoreResult result = snapshotService.restorePreTurn(offset);
            out.println(result.formatForCli());
            if (result.success()) {
                out.println("⚠️ 这是旧快照恢复入口：不自动重写聊天记录；会话树原文件基准已失效，如需联动请重新建立基准。");
            }
            out.println();
        } catch (Exception e) {
            out.println("❌ 恢复快照失败: " + e.getMessage() + "\n");
        }
    }


    private static int parseAuditCount(String payload, int defaultN) {
        if (payload == null || payload.isBlank()) return defaultN;
        try {
            int n = Integer.parseInt(payload.trim());
            return Math.max(1, Math.min(n, 100));
        } catch (NumberFormatException e) {
            return defaultN;
        }
    }


    static StartupScreenInfo startupScreenInfo(LlmClient llmClient,
                                                       McpServerManager mcpServerManager,
                                                       SkillRegistry skillRegistry,
                                                       String note) {
        long ready = mcpServerManager.servers().stream()
                .filter(server -> server.status() == McpServerStatus.READY)
                .count();
        int total = mcpServerManager.servers().size();
        int tools = mcpServerManager.servers().stream()
                .mapToInt(server -> server.tools().size())
                .sum();
        int skillTotal = skillRegistry.allSkills().size();
        int skillEnabled = skillRegistry.enabledSkills().size();
        return new StartupScreenInfo(
                ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName()),
                llmClient.getProviderName(),
                ready,
                total,
                tools,
                skillEnabled,
                skillTotal,
                (note == null ? "" : note.trim())
                        + ModelCommands.aliasHint(llmClient.getProviderName(), llmClient.getModelName())
        );
    }


    static StatusInfo statusInfo(LlmClient llmClient,
                                         SwitchableHitlHandler hitlHandler,
                                         String phase,
                                         McpServerManager mcpServerManager,
                                         SkillRegistry skillRegistry) {
        String normalizedPhase = phase == null || phase.isBlank() ? "idle" : phase;
        StatusInfo base = "idle".equals(normalizedPhase)
                ? StatusInfo.idle(ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName()), llmClient.maxContextWindow(), hitlHandler.isConfirmationActive())
                : StatusInfo.active(ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName()), llmClient.maxContextWindow(),
                hitlHandler.isConfirmationActive(), normalizedPhase);
        return base.withEnvironment(mcpStatusSummary(mcpServerManager), skillStatusSummary(skillRegistry));
    }


    static StatusInfo statusInfo(Agent reactAgent,
                                         McpServerManager mcpServerManager,
                                         SkillRegistry skillRegistry,
                                         String phase) {
        StatusInfo base = reactAgent.currentStatus(phase);
        return base.withEnvironment(mcpStatusSummary(mcpServerManager), skillStatusSummary(skillRegistry));
    }


    private static String mcpStatusSummary(McpServerManager mcpServerManager) {
        if (mcpServerManager == null || mcpServerManager.servers().isEmpty()) {
            return "MCP 0";
        }
        long ready = mcpServerManager.servers().stream()
                .filter(server -> server.status() == McpServerStatus.READY)
                .count();
        return "MCP " + ready + "/" + mcpServerManager.servers().size();
    }


    private static String skillStatusSummary(SkillRegistry skillRegistry) {
        if (skillRegistry == null || skillRegistry.allSkills().isEmpty()) {
            return "Skill 0";
        }
        return "Skill " + skillRegistry.enabledSkills().size() + "/" + skillRegistry.allSkills().size();
    }


    static String appendStartupNote(String current, String next) {
        if (next == null || next.isBlank()) {
            return current == null ? "" : current;
        }
        if (current == null || current.isBlank()) {
            return next;
        }
        return current + "\n" + next;
    }


    static Duration mcpStartupWait() {
        String configured = System.getProperty("simplecli.mcp.startup.wait.seconds");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("SIMPLECLI_MCP_STARTUP_WAIT_SECONDS");
        }
        if (configured == null || configured.isBlank()) {
            return Duration.ofSeconds(8);
        }
        try {
            long seconds = Long.parseLong(configured.trim());
            return seconds > 0 ? Duration.ofSeconds(seconds) : Duration.ofSeconds(8);
        } catch (NumberFormatException ignored) {
            return Duration.ofSeconds(8);
        }
    }


    static void printStartupScreen(PrintStream out, StartupScreenInfo info) {
        for (String line : startupScreenLines(info)) {
            out.println(line);
        }
    }


    static List<String> startupScreenLines(StartupScreenInfo info) {
        List<String> lines = new ArrayList<>(startupBannerLines(info));
        lines.add("");
        return lines;
    }


    static List<String> startupBannerLines() {
        return startupBannerLines(terminalColumns());
    }


    static List<String> startupBannerLines(int columns) {
        return startupBannerLines(new StartupScreenInfo(
                "auto",
                "model",
                0,
                0,
                0,
                0,
                0,
                ""), columns);
    }


    static List<String> startupBannerLines(StartupScreenInfo info) {
        return startupBannerLines(info, terminalColumns());
    }


    static List<String> startupBannerLines(StartupScreenInfo info, int columns) {
        String model = info.model() == null || info.model().isBlank() ? "auto" : info.model();
        String provider = info.provider() == null || info.provider().isBlank() ? "model" : info.provider();
        String mcp = info.mcpTotal() <= 0
                ? "MCP not configured"
                : "MCP " + info.mcpReady() + "/" + info.mcpTotal() + " · " + info.mcpTools() + " tools";
        String skills = info.skillsTotal() <= 0
                ? "0 skills"
                : info.skillsEnabled() + "/" + info.skillsTotal() + " skills";
        int width = Math.max(20, columns);
        List<String> lines = new ArrayList<>();
        List<String> header = List.of(
                AnsiStyle.emphasis("SimpleCLI") + "  " + AnsiStyle.subtle("v" + VERSION),
                AnsiStyle.section("READY") + "  Model " + model + " (" + provider + ")",
                AnsiStyle.subtle(mcp + "  ·  " + skills));
        if (width >= 64 && AnsiStyle.isEnabled()) {
            List<String> mascot = startupMascotLines();
            List<String> details = new ArrayList<>();
            for (String line : header) {
                details.addAll(List.of(TerminalTable.wrap(line, width - 22).split("\n")));
            }
            for (int i = 0; i < Math.max(mascot.size(), details.size()); i++) {
                String sprite = i < mascot.size() ? mascot.get(i) : " ".repeat(18);
                String detail = i < details.size() ? details.get(i) : "";
                lines.add("  " + sprite + "  " + detail);
            }
        } else {
            for (String line : header) {
                lines.addAll(List.of(TerminalTable.wrap("  " + line, width).split("\n")));
            }
            lines.add("  /\\_/\\");
            lines.add("  (o.o) >");
        }
        lines.add("");
        String shortcut = width < 45
                ? "  / 命令 · @path 文件"
                : "  / 命令  ·  @path 文件  ·  @image: 图片";
        lines.addAll(List.of(TerminalTable.wrap(shortcut, width).split("\n")));
        if (width >= 58) {
            lines.add("  " + AnsiStyle.subtle("输入任务并按 Enter 开始 · Shift+Tab 切换模式"));
        } else {
            lines.addAll(List.of(TerminalTable.wrap("  " + AnsiStyle.subtle("输入任务并按 Enter 开始"), width).split("\n")));
        }
        if (info.note() != null && !info.note().isBlank()) {
            lines.add("");
            for (String line : TerminalTable.wrap(info.note().strip(), width).split("\n")) {
                lines.add(AnsiStyle.subtle(line));
            }
        }
        return lines;
    }

    /** Simi 的 18×12 像素图，每个半块字符显示两个垂直像素。 */
    private static List<String> startupMascotLines() {
        String[] pixels = {
                "  M      MM       ",
                " MMM    MMM       ",
                " MDDM  MDDMMCCC   ",
                " MDMMMMMMMDMMCCC  ",
                " MMMMMMMMMM MMCMMM",
                " MMMDMMMDMM  MMMMM",
                "MCCMDMMMDMCM  MMM ",
                " CCCMMMMMCCCMMMM  ",
                "   CMMMMCC MMMM   ",
                "  DMMMMMMMDMMM    ",
                "  DDMMMMMDDM      ",
                "   DMD DMD        "
        };
        List<String> lines = new ArrayList<>();
        for (int row = 0; row < pixels.length; row += 2) {
            StringBuilder line = new StringBuilder();
            for (int col = 0; col < pixels[row].length(); col++) {
                char top = pixels[row].charAt(col);
                char bottom = pixels[row + 1].charAt(col);
                if (top == ' ' && bottom == ' ') {
                    line.append(' ');
                } else if (top == ' ') {
                    line.append(mascotColor(bottom, false)).append('▄').append("\u001b[0m");
                } else {
                    line.append(mascotColor(top, false));
                    if (bottom != ' ') {
                        line.append(mascotColor(bottom, true));
                    }
                    line.append('▀').append("\u001b[0m");
                }
            }
            lines.add(line.toString());
        }
        return lines;
    }

    private static String mascotColor(char pixel, boolean background) {
        String rgb = switch (pixel) {
            case 'M' -> "31;215;162";
            case 'D' -> "0;70;77";
            case 'C' -> "250;235;200";
            default -> throw new IllegalArgumentException("Unknown mascot pixel: " + pixel);
        };
        return "\u001b[" + (background ? "48" : "38") + ";2;" + rgb + "m";
    }


    static McpConfigBootstrapResult ensureDefaultMcpConfig(Path userHome) throws IOException {
        Path configFile = userHome.resolve(".simplecli").resolve("mcp.json");
        if (Files.notExists(configFile)) {
            Files.createDirectories(configFile.getParent());
            Files.writeString(configFile, DEFAULT_CHROME_DEVTOOLS_MCP_JSON);
            return new McpConfigBootstrapResult(true,
                    "✅ 已创建默认 MCP 配置: " + configFile
                            + "\n   默认启用 chrome-devtools（isolated 模式）。");
        }
        String content = Files.readString(configFile);
        if (!content.contains("\"chrome-devtools\"")) {
            return new McpConfigBootstrapResult(false,
                    "ℹ️ 检测到 ~/.simplecli/mcp.json 未配置 chrome-devtools，建议参考 README 添加浏览器 MCP server。");
        }
        return new McpConfigBootstrapResult(false, "");
    }


    static String formatMemoryEntries(String title, List<MemoryEntry> entries, MemoryManager memoryManager) {
        StringBuilder sb = new StringBuilder(title).append("：\n");
        if (entries == null || entries.isEmpty()) {
            return sb.append("📭 没有匹配的长期记忆。").toString();
        }
        for (MemoryEntry entry : entries) {
            String scope = LongTermMemory.scopeOf(entry);
            String project = entry.getMetadata().get("project");
            sb.append("- ")
                    .append(entry.getId())
                    .append(" [").append(scope).append("]");
            if ("project".equals(scope) && project != null && !project.isBlank()) {
                sb.append(" ").append(shortenPath(project));
            }
            sb.append(" · 写入 ").append(entry.getTimestamp());
            if ("true".equals(entry.getMetadata().get("verification_pending"))) {
                sb.append(" · 尚未经用户核实");
            } else {
                sb.append(" · 最后核实 ").append(entry.getLastVerifiedAt());
            }
            if (memoryManager.isStale(entry)) {
                sb.append(" · ⚠️ 可能已过时");
            }
            if ("true".equals(entry.getMetadata().get("verification_pending"))) {
                sb.append(" · 🔎 自动提取，待核实");
            }
            if ("true".equals(entry.getMetadata().get(ExternalContextTracker.METADATA_FLAG))) {
                sb.append(" · 🌐 写入时会话含外部内容(")
                        .append(entry.getMetadata().getOrDefault(ExternalContextTracker.METADATA_SOURCES, ""))
                        .append(")");
            }
            sb.append("\n").append("  ").append(entry.getContent()).append("\n");
        }
        return sb.toString().trim();
    }


    private static String shortenPath(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        try {
            Path p = Path.of(path);
            int count = p.getNameCount();
            if (count <= 3) {
                return path;
            }
            return "..." + File.separator + p.subpath(count - 3, count);
        } catch (Exception e) {
            return path;
        }
    }


    record McpConfigBootstrapResult(boolean created, String message) {
    }
}
