package com.paicli.cli;

import com.paicli.agent.Agent;
import com.paicli.agent.AgentOrchestrator;
import com.paicli.agent.ExecutionOutcome;
import com.paicli.agent.PlanExecuteAgent;
import com.paicli.agent.TaskContract;
import com.paicli.agent.TaskUnderstandingEngine;
import com.paicli.browser.BrowserAuditMetadata;
import com.paicli.browser.BrowserConnectivityCheck;
import com.paicli.browser.BrowserGuard;
import com.paicli.browser.BrowserMode;
import com.paicli.browser.BrowserSession;
import com.paicli.browser.SensitivePagePolicy;
import com.paicli.config.PaiCliConfig;
import com.paicli.hitl.HitlHandler;
import com.paicli.hitl.HitlToolRegistry;
import com.paicli.hitl.SwitchableHitlHandler;
import com.paicli.hitl.RendererHitlHandler;
import com.paicli.hitl.TerminalHitlHandler;
import com.paicli.history.ConversationLedger;
import com.paicli.harness.BetterHarnessOptions;
import com.paicli.harness.BetterHarnessRunner;
import com.paicli.llm.LlmClient;
import com.paicli.config.ModelCatalog;
import com.paicli.config.LlmClientFactory;
import com.paicli.memory.LongTermMemory;
import com.paicli.memory.MemoryCommandArgs;
import com.paicli.memory.MemoryEntry;
import com.paicli.memory.ExternalContextTracker;
import com.paicli.memory.MemoryManager;
import com.paicli.memory.MemoryWriteResult;
import com.paicli.render.Renderer;
import com.paicli.render.RendererFactory;
import com.paicli.tui.BlockRegistry;
import com.paicli.tui.PlanReviewInputParser;
import com.paicli.tui.StatusInfo;
import com.paicli.render.inline.InlineRenderer;
import com.paicli.image.ClipboardImage;
import com.paicli.mcp.McpServer;
import com.paicli.mcp.McpServerManager;
import com.paicli.mcp.McpServerStatus;
import com.paicli.mcp.mention.AtMentionExpander;
import com.paicli.plan.ExecutionPlan;
import com.paicli.rag.CodeIndex;
import com.paicli.hitl.ApprovalPolicy;
import com.paicli.policy.AuditLog;
import com.paicli.rag.CodeRetriever;
import com.paicli.rag.CodeRelation;
import com.paicli.rag.SearchResultFormatter;
import com.paicli.ai.runtime.CancellationContext;
import com.paicli.ai.runtime.CancellationToken;
import com.paicli.runtime.RootTaskScope;
import com.paicli.runtime.RootTaskLlmClient;
import com.paicli.observability.LangfuseTelemetry;
import com.paicli.runtime.api.RuntimeApiServer;
import com.paicli.runtime.api.RuntimeThreadStore;
import com.paicli.runtime.task.DurableTaskManager;
import com.paicli.runtime.task.TaskCommandFormatter;
import com.paicli.snapshot.RestoreResult;
import com.paicli.snapshot.SnapshotService;
import com.paicli.snapshot.TurnSnapshot;
import com.paicli.skill.SkillRegistry;
import com.paicli.tool.ToolRegistry;
import com.paicli.tui.AnsiStyle;
import com.paicli.tui.TerminalInputLock;
import com.paicli.tui.TerminalTable;
import com.paicli.tui.TerminalMarkdownRenderer;
import com.paicli.wechat.IlinkClient;
import com.paicli.wechat.WechatAccount;
import com.paicli.wechat.WechatAccountStore;
import com.paicli.wechat.WechatCommandMain;
import com.paicli.wechat.WechatLoginResult;
import com.paicli.wechat.WechatMessageLoop;
import com.paicli.wechat.WechatQrLogin;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.terminal.Attributes;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.MaskingCallback;
import org.jline.reader.EndOfFileException;
import org.jline.reader.History;
import org.jline.reader.UserInterruptException;
import org.jline.reader.Reference;
import org.jline.utils.NonBlockingReader;
import org.jline.utils.AttributedString;
import org.jline.widget.AutosuggestionWidgets;
import org.jline.widget.AutopairWidgets;
import org.jline.console.CmdDesc;
import org.jline.keymap.KeyMap;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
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
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static com.paicli.cli.Main.*;

/**
 * 交互式 CLI 会话：装配终端、模型、工具与界面组件，跑命令分发和任务执行的主循环。
 * 这段逻辑从 Main.main() 原样搬出（阶段 5 步骤 1），行为保持一致；Main 只负责启动、选择入口和退出。
 */
final class InteractiveCliSession {

    void run() throws IOException {
        PaiCliConfig config = PaiCliConfig.load();
        LlmClient llmClient = LlmClientFactory.createFromConfig(config);
        if (llmClient == null) {
            System.err.println("❌ 错误: 未找到可用的 API Key");
            System.err.println("请在 .env 文件中添加 DEEPSEEK_API_KEY、GLM_API_KEY、HUNYUAN_API_KEY、STEP_API_KEY、KIMI_API_KEY、FREELLMAPI_API_KEY、XFYUN_MAAS_API_KEY 或 AGNES_API_KEY");
            System.exit(1);
        }
        llmClient = RootTaskLlmClient.wrap(llmClient);
        AtomicReference<LlmClient> llmClientRef = new AtomicReference<>(llmClient);

        try (Terminal terminal = TerminalBuilder.builder().system(true).dumb(true).build()) {
            refreshTerminalColumns(terminal);
            TerminalHitlHandler terminalHitlHandler = new TerminalHitlHandler(false);
            SwitchableHitlHandler hitlHandler = new SwitchableHitlHandler(terminalHitlHandler);
            // 交互式 CLI 默认确认高危操作（执行命令、回滚快照、MCP 工具），/hitl off 可全部关闭
            hitlHandler.setHighRiskConfirmationEnabled(true);
            SessionModeController sessionModes = new SessionModeController(hitlHandler);
            HitlToolRegistry hitlToolRegistry = new HitlToolRegistry(hitlHandler);
            // auto 模式的 Shell 命令审查：跟随当前会话的供应商，关闭思考的轻量请求；切换模型后自动重建
            com.paicli.hitl.LlmApprovalClassifier approvalClassifier = new com.paicli.hitl.LlmApprovalClassifier(
                    approvalClassifierClient(llmClientRef, config));
            hitlToolRegistry.setAutoApprovalReviewer(approvalClassifier);
            BrowserSession browserSession = new BrowserSession();
            BrowserConnectivityCheck browserConnectivityCheck = new BrowserConnectivityCheck();
            hitlToolRegistry.setBrowserGuard(new BrowserGuard(browserSession, new SensitivePagePolicy()));
            McpServerManager mcpServerManager = new McpServerManager(hitlToolRegistry, Path.of("."));
            AtomicReference<SkillRegistry> skillRegistryRef = new AtomicReference<>();
            hitlToolRegistry.setBrowserConnector(new com.paicli.browser.BrowserConnector() {
                @Override
                public String status() {
                    return handleBrowserCommand("status", browserSession, browserConnectivityCheck,
                            mcpServerManager, hitlToolRegistry, hitlHandler);
                }

                @Override
                public String connectDefault() {
                    return handleBrowserCommand("connect", browserSession, browserConnectivityCheck,
                            mcpServerManager, hitlToolRegistry, hitlHandler);
                }

                @Override
                public String disconnect() {
                    return handleBrowserCommand("disconnect", browserSession, browserConnectivityCheck,
                            mcpServerManager, hitlToolRegistry, hitlHandler);
                }
            });

            LineReader lineReader = LineReaderBuilder.builder()
                    .terminal(terminal)
                    .history(new PaiCliHistory())
                    .completer(new PaiCliCompleter(mcpServerManager::resourceCandidates,
                            () -> skillRegistryRef.get() == null ? List.of() : skillRegistryRef.get().allSkills(), () -> config))
                    .highlighter(new PaiCliHighlighter())
                    .build();
            lineReader.option(LineReader.Option.BRACKETED_PASTE, true);
            lineReader.option(LineReader.Option.AUTO_LIST, true);
            lineReader.option(LineReader.Option.AUTO_MENU, true);
            configureHistory(lineReader, Path.of(System.getProperty("user.home")));
            configureSlashCommandHint(lineReader);
            configureJLineInteractiveWidgets(lineReader);

            // JLine-first：启动输出、命令输出、Agent 流式内容都走同一条 Renderer.stream() 通道。
            // inline 首屏要挂到 LineReader 首次初始化回调里，避免在 readLine 接管屏幕前用裸输出抢光标。
            Renderer renderer = RendererFactory.create(RendererFactory.resolveMode(), terminal);
            RendererHitlHandler rendererHitl = new RendererHitlHandler(renderer, hitlHandler.isEnabled());
            hitlHandler.setDelegate(rendererHitl);
            if (renderer instanceof InlineRenderer inline) {
                inline.bindLineReader(lineReader);
            }
            PrintStream ui = renderer.stream();
            renderer.start();
            renderer.updateStatus(statusInfo(llmClient, hitlHandler, "idle", mcpServerManager, null)
                    .withSessionMode(sessionModes.current().statusLabel()));

            String startupNote = "";
            try {
                McpConfigBootstrapResult bootstrapResult = ensureDefaultMcpConfig(Path.of(System.getProperty("user.home")));
                if (!bootstrapResult.message().isBlank()) {
                    startupNote = bootstrapResult.message();
                }
                mcpServerManager.loadConfiguredServers();
                mcpServerManager.startAll(ui, mcpStartupWait());
                startupNote = appendStartupNote(startupNote, mcpServerManager.untrustedStartupNote());
                Runtime.getRuntime().addShutdownHook(new Thread(mcpServerManager::close, "paicli-mcp-shutdown"));
            } catch (Exception e) {
                startupNote = "MCP 初始化失败: " + e.getMessage();
            }
            AtMentionExpander mentionExpander = new AtMentionExpander(mcpServerManager);
            LocalPathMentionExpander localPathMentionExpander = new LocalPathMentionExpander(Path.of("."));

            // === Skill 系统初始化 ===
            Path home = Path.of(System.getProperty("user.home"));
            Path skillsCacheDir = home.resolve(".paicli/skills-cache");
            Path userSkillsDir = home.resolve(".paicli/skills");
            Path projectSkillsDir = Path.of(".paicli/skills").toAbsolutePath();
            try {
                new com.paicli.skill.SkillBuiltinExtractor(skillsCacheDir).extractAll();
            } catch (Exception e) {
                startupNote = appendStartupNote(startupNote, "内置 skill 解压失败: " + e.getMessage());
            }
            com.paicli.skill.SkillStateStore skillStateStore = new com.paicli.skill.SkillStateStore(home.resolve(".paicli/skills.json"));
            com.paicli.skill.SkillRegistry skillRegistry = new com.paicli.skill.SkillRegistry(
                    skillsCacheDir, userSkillsDir, projectSkillsDir, skillStateStore);
            skillRegistry.reload();
            skillRegistryRef.set(skillRegistry);
            hitlToolRegistry.setSkillRegistry(skillRegistry);

            ConversationLedger conversationLedger;
            try {
                conversationLedger = ConversationLedger.openDefault(home);
            } catch (IOException e) {
                conversationLedger = ConversationLedger.disabled();
                startupNote = appendStartupNote(
                        startupNote,
                        "会话记录文件初始化失败（本次会话不会被保存，/resume 也找不回）: " + e.getMessage());
            }

            // execute_command 沙箱：默认 OFF 与旧行为一致；auto/required 时探测 Seatbelt / bubblewrap 并提示结果。
            com.paicli.tool.CommandSandboxStatus sandboxStatus = hitlToolRegistry.configureCommandSandbox(
                    com.paicli.tool.CommandSandboxMode.fromConfiguration(),
                    Path.of(hitlToolRegistry.getProjectPath()));
            startupNote = appendStartupNote(startupNote, sandboxStatus.message());

            Agent reactAgent = new Agent(llmClient, hitlToolRegistry);
            reactAgent.getMemoryManager().setAutoFactExtractionEnabled(
                    com.paicli.memory.AutoFactExtractor.enabledByConfiguration());
            reactAgent.setConversationLedger(conversationLedger);
            com.paicli.history.SessionResume.recordSessionStart(
                    conversationLedger, reactAgent.getToolRegistry().getProjectPath());
            reactAgent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
            reactAgent.setSkillRegistry(skillRegistry);
            DurableTaskManager taskManager = openTaskManager(llmClientRef);//创建管理器对象
            taskManager.start();
            Runtime.getRuntime().addShutdownHook(new Thread(taskManager::close, "paicli-task-shutdown"));
            WechatRuntimeController wechatRuntime = new WechatRuntimeController(renderer);
            Runtime.getRuntime().addShutdownHook(new Thread(wechatRuntime::stop, "paicli-wechat-shutdown"));
            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
            StartupScreenInfo startupScreenInfo = startupScreenInfo(llmClient, mcpServerManager, skillRegistry, startupNote);
            if (renderer instanceof InlineRenderer inline) {
                inline.installStartupScreen(startupScreenLines(startupScreenInfo), 3);
            } else {
                printStartupScreen(ui, startupScreenInfo);
            }
            boolean nextTaskUsePlanMode = false;
            // 独立索引目标：/index 记录它，/search、/graph 读取它；与工作区互不影响
            String indexTarget = ".";
            boolean nextTaskUseTeamMode = false;

            // === TUI / CLI 分支判断 ===
            // 旧 PAICLI_TUI=true 路径仍走 Lanterna 全屏 TUI（Day 5 后由 LanternaRenderer 接管）。
            if (com.paicli.tui.lanterna.TuiBootstrap.shouldUseTui(terminal)) {
                try {
                    com.paicli.tui.lanterna.TuiBootstrap.launch(config, llmClient, reactAgent, hitlHandler);
                    return;  // TUI 启动成功，不进入 CLI 循环
                } catch (Exception e) {
                    hitlHandler.setDelegate(terminalHitlHandler);
                    System.err.println("❌ TUI 启动失败，降级到 CLI: " + e.getMessage());
                    e.printStackTrace();
                    // 降级到 CLI 继续执行
                }
            }

            reactAgent.setRenderer(renderer);
            reactAgent.setHitlEnabledSupplier(hitlHandler::isConfirmationActive);
            reactAgent.setSessionModeSupplier(() -> sessionModes.current().statusLabel());
            bindSessionModeCycle(lineReader, () -> {
                SessionMode mode = sessionModes.cycle();
                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistryRef.get(), "idle"));
                if (!(renderer instanceof InlineRenderer inline && inline.hasStatusBar())) {
                    // 没有底部状态栏时，在提示符上方打印一行，否则切换没有任何可见反馈
                    lineReader.printAbove("模式：" + SessionModeController.describe(mode));
                }
            });
            reactAgent.getToolRegistry().setWriteFileObserver(
                    (path, ba) -> renderer.appendDiff(path, ba[0], ba[1]));

            // Day 3：inline 模式绑 Ctrl+O 到 BlockRegistry.toggleLast 实现折叠块展开/收起
            boolean spaciousPrompt = false;
            if (renderer instanceof InlineRenderer inline) {
                bindCtrlOToFoldableBlocks(lineReader, inline);
            }
            spaciousPrompt = defaultSpaciousPrompt(spaciousPrompt);
            bindCtrlVToClipboardImage(lineReader);
            bindEscToClearInput(lineReader);

            while (true) {
                refreshTerminalColumns(terminal);
                List<String> mcpNotices = mcpServerManager.drainNotices();
                if (!mcpNotices.isEmpty()) {
                    mcpNotices.forEach(ui::println);
                    ui.println();
                    renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistryRef.get(), "idle"));
                }
                PromptInput promptInput;
                try {
                    promptInput = readPromptInput(terminal, lineReader, renderer,
                            nextTaskUsePlanMode || nextTaskUseTeamMode, spaciousPrompt);
                } catch (UserInterruptException e) {
                    continue;  // Ctrl+C 跳过
                } catch (EndOfFileException e) {
                    break;  // Ctrl+D 退出
                }
                if (renderer instanceof InlineRenderer inline) {
                    inline.clearAcceptedInput(promptInput.text());
                }

                if (promptInput.canceled()) {
                    if (nextTaskUsePlanMode) {
                        nextTaskUsePlanMode = false;
                        ui.println("↩️ 已取消待执行的 Plan-and-Execute，" + returnModeHint(sessionModes, "回到") + "。\n");
                    }
                    if (nextTaskUseTeamMode) {
                        nextTaskUseTeamMode = false;
                        ui.println("↩️ 已取消待执行的 Multi-Agent，" + returnModeHint(sessionModes, "回到") + "。\n");
                    }
                    continue;
                }

                String input = promptInput.text().trim();

                if (input.isEmpty()) {
                    continue;
                }

                CliCommandParser.ParsedCommand command = CliCommandParser.parse(input);
                boolean submittedInputRendered = false;
                if (command.type() != CliCommandParser.CommandType.NONE) {
                    renderer.beginTurn();
                    printSubmittedInput(renderer, ui, input);
                    submittedInputRendered = true;
                }
                switch (command.type()) {
                    case UNKNOWN_COMMAND -> {
                        ui.println("❌ 未知命令: " + command.payload());
                        printSlashCommandHelp(ui);
                        continue;
                    }
                    case EXIT -> {
                        ui.println("\n👋 再见!");
                        wechatRuntime.stop();
                        renderer.close();
                        return;
                    }
                    case CANCEL -> {
                        ui.println("当前没有正在运行的任务。\n");
                        continue;
                    }
                    case CLEAR -> {
                        reactAgent.clearHistory();
                        hitlHandler.clearApprovedAll();
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        ui.println("🗑️ 当前对话历史已清空，长期记忆保持不变\n");
                        continue;
                    }
                    case COMPACT -> {
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "compacting"));
                        boolean activityPanel = renderer.supportsActivityPanel();
                        if (activityPanel) {
                            renderer.beginActivity("Compacting conversation", "正在整理早期对话并生成摘要");
                        } else {
                            ui.println("⏳ 压缩中，等一下下哦...\n");
                        }
                        Agent.CompactionResult result;
                        try {
                            result = reactAgent.compactHistoryNow();
                        } finally {
                            if (activityPanel) {
                                renderer.endActivity();
                            }
                            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        }
                        if (result.error() != null && !result.error().isBlank()) {
                            ui.println("❌ 手动压缩失败: " + result.error() + "\n");
                        } else if (result.compacted()) {
                            ui.printf("📦 已手动压缩历史上下文: %,d -> %,d tokens%n%n",
                                    result.beforeTokens(), result.afterTokens());
                        } else {
                            ui.println("📭 当前没有需要压缩的历史上下文\n");
                        }
                        continue;
                    }
                    case HISTORY_CLEAR -> {
                        clearLineReaderHistory(lineReader);
                        ui.println("🧹 输入历史已清空\n");
                        continue;
                    }
                    case INIT_PROJECT_MEMORY -> {
                        String payload = command.payload();
                        boolean force = payload != null && payload.trim().equalsIgnoreCase("--force");
                        if (payload != null && !payload.isBlank() && !force) {
                            ui.println("❌ 未知 /init 参数: " + payload);
                            ui.println("   用法: /init 或 /init --force\n");
                            continue;
                        }
                        try {
                            ProjectMemoryInitializer.InitResult result = ProjectMemoryInitializer.initialize(
                                    Path.of(reactAgent.getToolRegistry().getProjectPath()), force);
                            if (result.written()) {
                                ui.println("✅ " + result.message());
                                ui.println("   路径: " + result.path());
                                ui.println("   这份 PAI.md 会在后续 system prompt 的 Project Context 中注入。\n");
                            } else {
                                ui.println("ℹ️ " + result.message());
                                ui.println("   路径: " + result.path() + "\n");
                            }
                        } catch (IOException e) {
                            ui.println("❌ 生成 PAI.md 失败: " + e.getMessage() + "\n");
                        }
                        continue;
                    }
                    case CONTEXT_STATUS -> {
                        ui.println("📋 上下文状态：");
                        ui.println(reactAgent.getContextStatus());
                        ui.println();
                        continue;
                    }
                    case MEMORY_STATUS -> {
                        ui.println("📋 记忆系统状态：");
                        ui.println(reactAgent.getMemoryManager().getSystemStatus());
                        ui.println("   当前项目作用域: " + reactAgent.getMemoryManager().getCurrentProject());
                        ui.println("   /memory list - 查看长期记忆");
                        ui.println("   /memory search <关键词> - 搜索当前项目可见长期记忆");
                        ui.println("   /memory delete <id> - 删除单条长期记忆");
                        ui.println("   /memory verify <id> - 确认记忆仍然成立，刷新最后核实时间");
                        ui.println("   /memory replace <id> <新事实> - 用新内容替换冲突/过时的记忆");
                        ui.println("   /memory clear - 清空长期记忆");
                        ui.println("   /save <事实> - 保存项目级长期记忆；/save --global <事实> 保存全局记忆");
                        ui.println("   /save --force <事实> - 与已有记忆冲突时仍保留两条");
                        ui.println();
                        continue;
                    }
                    case MEMORY_LIST -> {
                        List<MemoryEntry> entries = reactAgent.getMemoryManager().listLongTerm();
                        ui.println(formatMemoryEntries("📋 长期记忆列表", entries, reactAgent.getMemoryManager()));
                        ui.println();
                        continue;
                    }
                    case MEMORY_SEARCH -> {
                        String query = command.payload();
                        if (query == null || query.isBlank()) {
                            ui.println("❌ 请提供搜索关键词，例如 /memory search Chrome 登录态\n");
                        } else {
                            List<MemoryEntry> entries = reactAgent.getMemoryManager().searchLongTerm(query, 20);
                            ui.println(formatMemoryEntries("🔎 长期记忆搜索: " + query, entries,
                                    reactAgent.getMemoryManager()));
                            ui.println();
                        }
                        continue;
                    }
                    case MEMORY_DELETE -> {
                        String id = command.payload();
                        if (id == null || id.isBlank()) {
                            ui.println("❌ 请提供要删除的记忆 id，例如 /memory delete fact-abcd1234\n");
                        } else if (reactAgent.getMemoryManager().deleteLongTerm(id)) {
                            ui.println("🗑️ 已删除长期记忆: " + id + "\n");
                        } else {
                            ui.println("📭 未找到长期记忆: " + id + "\n");
                        }
                        continue;
                    }
                    case MEMORY_CLEAR -> {
                        reactAgent.getMemoryManager().clearLongTerm();
                        ui.println("🧹 长期记忆已清空\n");
                        ui.println();
                        continue;
                    }
                    case MEMORY_SAVE -> {
                        MemoryCommandArgs.SaveRequest saveRequest = MemoryCommandArgs.parseSave(command.payload());
                        if (saveRequest.fact().isEmpty()) {
                            ui.println("❌ 请提供要保存的内容，例如 /save 这个项目使用Java 17，或 /save --global 默认用中文回答\n");
                        } else {
                            MemoryWriteResult result = reactAgent.getMemoryManager().storeFact(
                                    saveRequest.fact(), saveRequest.scope(), null, saveRequest.force());
                            ui.println(result.describe() + "\n");
                        }
                        continue;
                    }
                    case MEMORY_VERIFY -> {
                        String id = command.payload();
                        if (id == null || id.isBlank()) {
                            ui.println("❌ 请提供要核实的记忆 id，例如 /memory verify fact-abcd1234\n");
                        } else {
                            ui.println(reactAgent.getMemoryManager().verifyLongTerm(id)
                                    .map(entry -> "✅ 已刷新核实时间: " + entry.getId() + " " + entry.getContent())
                                    .orElse("📭 未找到长期记忆: " + id) + "\n");
                        }
                        continue;
                    }
                    case MEMORY_REPLACE -> {
                        MemoryCommandArgs.ReplaceRequest replaceRequest = MemoryCommandArgs.parseReplace(command.payload());
                        if (!replaceRequest.valid()) {
                            ui.println("❌ 用法: /memory replace <旧记忆 id> <新事实>，例如 /memory replace fact-abcd1234 项目使用 Java 21\n");
                        } else {
                            ui.println(reactAgent.getMemoryManager()
                                    .replaceFact(replaceRequest.id(), replaceRequest.fact()).describe() + "\n");
                        }
                        continue;
                    }
                    case SWITCH_PLAN -> {
                        if (command.payload() == null || command.payload().isEmpty()) {
                            if (sessionModes.planMode()) {
                                ui.println("📋 当前已是 plan 模式，每条任务都会先规划再执行；Shift+Tab 或 /mode 可切换。\n");
                                continue;
                            }
                            nextTaskUsePlanMode = true;
                            nextTaskUseTeamMode = false;
                            ui.println("📋 下一条任务将使用 Plan-and-Execute 模式，输入任务前按 ESC 可取消，"
                                    + returnModeHint(sessionModes, "执行完成后回到") + "。\n");
                            continue;
                        }
                        input = command.payload();
                    }
                    case SWITCH_TEAM -> {
                        if (command.payload() == null || command.payload().isEmpty()) {
                            nextTaskUseTeamMode = true;
                            nextTaskUsePlanMode = false;
                            ui.println("👥 下一条任务将使用 Multi-Agent 协作模式（规划者 + 执行者 + 检查者），输入任务前按 ESC 可取消，"
                                    + returnModeHint(sessionModes, "执行完成后回到") + "。\n");
                            continue;
                        }
                        input = command.payload();
                    }
                    case MODEL_MANAGE -> {
                        try {
                            ui.println(ModelCommands.handle(command.payload(), config, llmClient));
                        } catch (IOException | IllegalArgumentException e) {
                            ui.println("❌ " + e.getMessage());
                        }
                        continue;
                    }
                    case SWITCH_MODEL -> {
                        String selection = command.payload();
                        if (selection == null || selection.isEmpty()) {
                            ui.println("🤖 当前模型: " + ModelCatalog.displayName(llmClient.getProviderName(), llmClient.getModelName())
                                    + " (" + llmClient.getProviderName() + ")");
                            ui.println();
                            Map<String, String> providerItems = ModelCommands.providerPaletteItems(config, llmClient);
                            int providerIdx = renderer.openPalette("选择供应商 / provider", new ArrayList<>(providerItems.values()));
                            if (providerIdx < 0) {
                                // 取消选择时仍给出总览，方便用命令行的方式查看
                                ui.println(ModelCommands.providers(config, llmClient));
                                ui.println();
                                continue;
                            }
                            String provider = new ArrayList<>(providerItems.keySet()).get(providerIdx);
                            String apiKey = config.getApiKey(provider);
                            if (apiKey == null || apiKey.isBlank()) {
                                ui.println("❌ 未配置 " + provider + " 的 API Key，先用 /config provider " + provider
                                        + " --api-key <key> 配置\n");
                                continue;
                            }
                            Map<String, String> modelItems = ModelCommands.modelPaletteItems(config, provider, llmClient);
                            int modelIdx = renderer.openPalette("选择模型 / " + provider, new ArrayList<>(modelItems.values()));
                            if (modelIdx < 0) {
                                ui.println("(已取消)\n");
                                continue;
                            }
                            String model = new ArrayList<>(modelItems.keySet()).get(modelIdx);
                            try {
                                ModelSelection target = new ModelSelection(provider, model, true);
                                LlmClient newClient = RootTaskLlmClient.wrap(ModelCommands.switchModel(config, target));
                                llmClient = newClient;
                                llmClientRef.set(newClient);
                                reactAgent.setLlmClient(llmClient);
                                ui.println(ModelCommands.switchSummary(llmClient));
                                ui.println();
                                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                            } catch (IOException | IllegalArgumentException e) {
                                ui.println("❌ 切换失败: " + e.getMessage());
                            }
                        } else {
                            String browse = ModelCommands.providerBrowse(selection, config, llmClient);
                            if (browse != null) {
                                ui.println(browse);
                                ui.println();
                            } else {
                                try {
                                    ModelSelection target = resolveModelSelection(selection, config);
                                    LlmClient newClient = RootTaskLlmClient.wrap(ModelCommands.switchModel(config, target));
                                    llmClient = newClient;
                                    llmClientRef.set(newClient);
                                    reactAgent.setLlmClient(llmClient);
                                    ui.println(ModelCommands.switchSummary(llmClient));
                                    ui.println();
                                    renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                                } catch (IOException | IllegalArgumentException e) {
                                    ui.println("❌ 切换失败: " + e.getMessage());
                                }
                            }
                        }
                        continue;
                    }
                    case SESSION_MODE -> {
                        ui.println("🧭 " + sessionModes.handleCommand(command.payload()) + "\n");
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case SWITCH_HITL -> {
                        String payload = command.payload();
                        ui.println("🔒 " + hitlHandler.switchConfirmationMode(payload == null ? "" : payload) + "\n");
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case POLICY_STATUS -> {
                        printPolicyStatus(ui, reactAgent);
                        continue;
                    }
                    case CONFIG -> {
                        if (command.payload() == null || command.payload().isBlank()) {
                            handleConfigPalette(renderer, config, llmClient, hitlHandler, skillRegistry);
                        } else {
                            ui.println(handleConfigCommand(config, command.payload()));
                            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        }
                        continue;
                    }
                    case AUDIT_TAIL -> {
                        printAuditTail(ui, reactAgent, command.payload());
                        continue;
                    }
                    case SNAPSHOT -> {
                        printSnapshotCommand(ui, reactAgent.getToolRegistry().getSnapshotService(), command.payload());
                        continue;
                    }
                    case RESTORE_SNAPSHOT -> {
                        printRestoreCommand(ui, reactAgent.getToolRegistry().getSnapshotService(), command.payload());
                        continue;
                    }
                    case MCP_LIST -> {
                        ui.println(mcpServerManager.formatStatus());
                        ui.println();
                        continue;
                    }
                    case MCP_RESTART -> {
                        printMcpCommandResult(ui, mcpServerManager.restart(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_LOGS -> {
                        printMcpCommandResult(ui, mcpServerManager.logs(command.payload()));
                        continue;
                    }
                    case MCP_DISABLE -> {
                        printMcpCommandResult(ui, mcpServerManager.disable(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_ENABLE -> {
                        printMcpCommandResult(ui, mcpServerManager.enable(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_TRUST -> {
                        printMcpCommandResult(ui, mcpServerManager.trust(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_RESOURCES -> {
                        printMcpCommandResult(ui, mcpServerManager.resources(command.payload()));
                        continue;
                    }
                    case MCP_PROMPTS -> {
                        printMcpCommandResult(ui, mcpServerManager.prompts(command.payload()));
                        continue;
                    }
                    case BROWSER -> {
                        printMcpCommandResult(ui, handleBrowserCommand(
                                command.payload(),
                                browserSession,
                                browserConnectivityCheck,
                                mcpServerManager,
                                hitlToolRegistry,
                                hitlHandler));
                        continue;
                    }
                    case WECHAT -> {
                        ui.println(handleWechatCommand(command.payload(), lineReader, renderer, ui, wechatRuntime));
                        continue;
                    }
                    case TASK -> {
                        printMcpCommandResult(ui, TaskCommandFormatter.handle(taskManager, command.payload()));
                        continue;
                    }
                    case SKILL_LIST -> {
                        ui.println(SkillCommandHandler.list(skillRegistry));
                        continue;
                    }
                    case SKILL_SHOW -> {
                        ui.println(SkillCommandHandler.show(skillRegistry, command.payload()));
                        continue;
                    }
                    case SKILL_ON -> {
                        ui.println(SkillCommandHandler.enable(skillRegistry, skillStateStore, command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case SKILL_OFF -> {
                        ui.println(SkillCommandHandler.disable(skillRegistry, skillStateStore, command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case SKILL_TRUST -> {
                        ui.println(SkillCommandHandler.trust(skillRegistry, command.payload()));
                        continue;
                    }
                    case SKILL_RELOAD -> {
                        skillRegistry.reload();
                        ui.println("🔄 已重新扫描 skill 目录");
                        ui.println(SkillCommandHandler.startupSummary(skillRegistry));
                        ui.println("✅ 下一轮 LLM 调用生效");
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case BETTER_HARNESS -> {
                        BetterHarnessOptions.ParseResult parsed =
                                BetterHarnessOptions.parse(command.payload());
                        if (!parsed.valid()) {
                            ui.println("❌ " + parsed.error() + "\n");
                            continue;
                        }
                        ui.println("🔎 Better Harness 开始审查当前项目\n");
                        renderer.updateStatus(
                                statusInfo(reactAgent, mcpServerManager, skillRegistry, "harness"));
                        boolean activityPanel = renderer.supportsActivityPanel();
                        if (activityPanel) {
                            renderer.beginActivity(
                                    "Better Harness",
                                    "正在准备审计 · 按 ESC 可取消",
                                    true);
                        } else {
                            ui.println("⏳ 0/5 · 正在准备审计 · 按 ESC 可取消");
                        }
                        AtomicReference<BetterHarnessRunner.RunResult> resultRef =
                                new AtomicReference<>();
                        String runStatus;
                        try {
                            BetterHarnessRunner runner = new BetterHarnessRunner(
                                    llmClient,
                                    Path.of(reactAgent.getToolRegistry().getProjectPath()),
                                    reactAgent.getConversationLedger(),
                                    skillRegistry);
                            runStatus = runWithCancelSupport(
                                    terminal,
                                    ui,
                                    () -> {
                                        resultRef.set(runner.run(
                                                parsed.options(),
                                                event -> {
                                                    String progress =
                                                            formatBetterHarnessProgress(event);
                                                    if (activityPanel) {
                                                        renderer.updateActivity(
                                                                event.message(),
                                                                event.completed(),
                                                                event.total());
                                                    } else {
                                                        ui.println("⏳ " + progress);
                                                    }
                                                }));
                                        return "";
                                    });
                        } finally {
                            if (activityPanel) {
                                renderer.endActivity();
                            }
                            renderer.updateStatus(
                                    statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        }
                        BetterHarnessRunner.RunResult result = resultRef.get();
                        if (result == null) {
                            ui.println(runStatus == null || runStatus.isBlank()
                                    ? "❌ Better Harness 未生成报告\n"
                                    : runStatus + "\n");
                            continue;
                        }
                        ui.print(renderBetterHarnessMarkdown(
                                result.reportMarkdown(),
                                renderer.terminalColumns()));
                        ui.println();
                        if (result.durable()) {
                            ui.println("✅ " + result.findingCount() + " 个 findings");
                            ui.println("   Markdown: " + result.reportMarkdownPath());
                            ui.println("   HTML: " + result.reportHtmlPath());
                            ui.println("   JSON: " + result.findingsJsonPath());
                            ui.println();
                        }
                        continue;
                    }
                    case EXPORT -> {
                        handleExportCommand(ui, reactAgent);
                        continue;
                    }
                    case RESUME -> {
                        ResumeCommandHandler.Result result =
                                ResumeCommandHandler.handle(reactAgent, command.payload());
                        ui.println(result.output());
                        if (result.restored()) {
                            hitlHandler.clearApprovedAll();
                        }
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case INDEX_CODE -> {
                        String indexPath = command.payload() != null ? command.payload() : ".";
                        CodeIndex indexer = new CodeIndex(ui::println);
                        indexer.index(indexPath);
                        ui.println();
                        // 独立索引选择：只记录索引目标，不改工作区。
                        // 文件写入、命令、记忆与快照回滚仍限定原项目；索引失败保留先前选择
                        indexTarget = applyIndexSelection(indexPath, reactAgent.getToolRegistry());
                        continue;
                    }
                    case SEARCH_CODE -> {
                        String query = command.payload();
                        if (query == null || query.isEmpty()) {
                            ui.println("❌ 请提供检索关键词，例如 /search 用户登录实现\n");
                            continue;
                        }
                        ui.println("🔍 检索: " + query);
                        try (CodeRetriever retriever = new CodeRetriever(indexTarget)) {
                            var stats = retriever.getStats();
                            if (stats.chunkCount() == 0) {
                                ui.println("⚠️ 代码库尚未索引，请先使用 /index 命令\n");
                                continue;
                            }
                            List<com.paicli.rag.VectorStore.SearchResult> results = retriever.hybridSearch(query, 5);
                            if (results.isEmpty()) {
                                ui.println("📭 未找到相关代码\n");
                            } else {
                                ui.println(SearchResultFormatter.formatForCli(query, results) + "\n");
                            }
                        } catch (Exception e) {
                            ui.println("❌ 检索失败: " + e.getMessage() + "\n");
                        }
                        continue;
                    }
                    case GRAPH_QUERY -> {
                        String className = command.payload();
                        if (className == null || className.isEmpty()) {
                            ui.println("❌ 请提供类名，例如 /graph Main\n");
                            continue;
                        }
                        ui.println("🕸️ 查询类关系图谱: " + className);
                        try (CodeRetriever retriever = new CodeRetriever(indexTarget)) {
                            var stats = retriever.getStats();
                            if (stats.chunkCount() == 0) {
                                ui.println("⚠️ 代码库尚未索引，请先使用 /index 命令\n");
                                continue;
                            }
                            List<CodeRelation> relations = retriever.getRelationGraph(className);
                            if (relations.isEmpty()) {
                                ui.println("📭 未找到相关关系\n");
                            } else {
                                ui.println("📋 找到 " + relations.size() + " 条关系:\n");
                                for (CodeRelation rel : relations) {
                                    String arrow = rel.relationType().equals("contains") ? "├── contains -->"
                                            : rel.relationType().equals("extends") ? "└── extends -->"
                                            : rel.relationType().equals("implements") ? "└── implements -->"
                                            : rel.relationType().equals("calls") ? "├── calls -->"
                                            : "├── " + rel.relationType() + " -->";
                                    ui.printf("   %s %s [%s]%n", rel.fromName(), arrow,
                                            rel.toName() != null ? rel.toName() : "unknown");
                                }
                                ui.println();
                            }
                        } catch (Exception e) {
                            ui.println("❌ 查询失败: " + e.getMessage() + "\n");
                        }
                        continue;
                    }
                    case NONE -> {
                    }
                }

                // 运行 Agent
                try (RootTaskScope root = new RootTaskScope();
                     CancellationContext.Scope rootBinding = root.bind();
                     LangfuseTelemetry.RootTrace trace = LangfuseTelemetry.openRootTask(root.taskId())) {
                String submittedInput = input;
                final String understandingInput = submittedInput;
                final LlmClient understandingClient = llmClient;
                AtomicReference<TaskContract> understood = new AtomicReference<>();
                ExecutionOutcome understandingOutcome = runOutcomeWithCancelSupport(terminal, ui, root,
                        () -> {
                            understood.set(new TaskUnderstandingEngine(understandingClient).understand(understandingInput));
                            return ExecutionOutcome.completed("");
                        });
                if (understandingOutcome.reason() != ExecutionOutcome.Reason.COMPLETED) {
                    LangfuseTelemetry.recordFailure(understandingOutcome.reason().name());
                    ui.println(understandingOutcome.displayContent());
                    continue;
                }
                TaskContract contract = understood.get();
                if (root.exhausted()) {
                    ExecutionOutcome stopped = new ExecutionOutcome(root.requestLimitReached()
                            ? ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED
                            : ExecutionOutcome.Reason.TOKEN_BUDGET_EXCEEDED,
                            "⚠️ 根任务模型预算已耗尽，执行阶段没有可用请求。");
                    LangfuseTelemetry.recordFailure(stopped.reason().name());
                    ui.println(stopped.displayContent());
                    continue;
                }
                if (contract.needsConfirmation()) {
                    ui.println(contract.confirmationSummary());
                    String correction = lineReader.readLine("回车按原任务执行；输入完整修改任务；/cancel 取消> ").trim();
                    if ("/cancel".equalsIgnoreCase(correction)) {
                        root.token().cancel();
                        LangfuseTelemetry.recordFailure("CANCELLED");
                        continue;
                    }
                    if (!correction.isEmpty()) {
                        submittedInput = correction;
                        input = correction;
                        contract = TaskContract.understand(correction).withUserConfirmed();
                    }
                }
                final TaskContract confirmedContract = contract;
                final String confirmedInput = submittedInput;
                input = mentionExpander.expand(input);
                input = localPathMentionExpander.expand(input);
                if (!(renderer instanceof InlineRenderer)) {
                    ui.println();
                }
                if (!submittedInputRendered) {
                    renderer.beginTurn();
                    printSubmittedInput(renderer, ui, submittedInput);
                }
                final String taskInput = input;
                approvalClassifier.setCurrentUserRequest(submittedInput);
                hitlToolRegistry.startAutoReviewTurn();
                Callable<ExecutionOutcome> runTask;
                String snapshotMode;
                String runMode = resolveRunMode(command.type(), nextTaskUsePlanMode, nextTaskUseTeamMode,
                        sessionModes.planMode());
                if ("plan".equals(runMode)) {
                    snapshotMode = "plan";
                    LlmClient activeClient = llmClient;
                    runTask = () -> {
                        PlanExecuteAgent planAgent = createPlanAgent(activeClient, reactAgent, terminal, lineReader, ui);
                        planAgent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
                        planAgent.setSkillRegistry(skillRegistry);
                        return planAgent.runWithOutcome(taskInput, confirmedContract);
                    };
                } else if ("team".equals(runMode)) {
                    snapshotMode = "team";
                    LlmClient activeClient = llmClient;
                    runTask = () -> {
                        AgentOrchestrator orchestrator = createTeamAgent(activeClient, reactAgent, ui);
                        orchestrator.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
                        orchestrator.setSkillSystem(skillRegistry);
                        return orchestrator.runWithOutcome(taskInput, confirmedContract);
                    };
                } else {
                    snapshotMode = "react";
                    runTask = () -> reactAgent.runWithOutcome(taskInput, confirmedContract);
                }
                SnapshotService snapshotService = reactAgent.getToolRegistry().getSnapshotService();
                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, snapshotMode));
                ExecutionOutcome outcome = runOutcomeWithCancelSupport(terminal,
                        ui,
                        root,
                        () -> snapshotService.runTurn(snapshotMode, taskInput, runTask::call));
                if (root.token().isCancelled() && outcome.reason() != ExecutionOutcome.Reason.CANCELLED) {
                    outcome = new ExecutionOutcome(ExecutionOutcome.Reason.CANCELLED,
                            outcome.content(), outcome.displayContent(), outcome.acceptance());
                } else if (root.admissionBlocked() && outcome.reason() != ExecutionOutcome.Reason.CANCELLED) {
                    outcome = new ExecutionOutcome(root.requestLimitReached()
                            ? ExecutionOutcome.Reason.MODEL_REQUEST_BUDGET_EXCEEDED
                            : ExecutionOutcome.Reason.TOKEN_BUDGET_EXCEEDED,
                            outcome.content(), outcome.displayContent(), outcome.acceptance());
                }
                if (outcome.reason() != ExecutionOutcome.Reason.COMPLETED)
                    LangfuseTelemetry.recordFailure(outcome.reason().name());
                String response = outcome.displayContent();
                if (!"react".equals(snapshotMode)) {
                    renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                }
                nextTaskUsePlanMode = false;
                nextTaskUseTeamMode = false;
                if (response != null && !response.isBlank()) {
                    ui.println(response);
                    ui.println();
                }
                if (outcome.acceptance() != null) {
                    ui.println(outcome.acceptance().terminalSummary());
                    ui.println();
                }
                }
            }
            ui.println("\n👋 再见!");
            wechatRuntime.stop();
            renderer.close();
        }
    }
}
