package com.simplecli.cli;

import com.simplecli.agent.Agent;
import com.simplecli.agent.AgentOrchestrator;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.agent.PlanExecuteAgent;
import com.simplecli.agent.TaskContract;
import com.simplecli.agent.TaskAcceptance;
import com.simplecli.agent.TaskUnderstandingEngine;
import com.simplecli.browser.BrowserConnectivityCheck;
import com.simplecli.browser.BrowserGuard;
import com.simplecli.browser.BrowserSession;
import com.simplecli.browser.SensitivePagePolicy;
import com.simplecli.config.SimpleCliConfig;
import com.simplecli.hitl.HitlToolRegistry;
import com.simplecli.hitl.SwitchableHitlHandler;
import com.simplecli.hitl.RendererHitlHandler;
import com.simplecli.hitl.TerminalHitlHandler;
import com.simplecli.history.BranchSummaries;
import com.simplecli.history.ConversationLedger;
import com.simplecli.harness.BetterHarnessOptions;
import com.simplecli.harness.BetterHarnessRunner;
import com.simplecli.llm.LlmClient;
import com.simplecli.config.ModelCatalog;
import com.simplecli.config.LlmClientFactory;
import com.simplecli.memory.MemoryCommandArgs;
import com.simplecli.memory.MemoryEntry;
import com.simplecli.memory.MemoryWriteResult;
import com.simplecli.render.Renderer;
import com.simplecli.render.RendererFactory;
import com.simplecli.tui.BlockRegistry;
import com.simplecli.tui.PlanReviewInputParser;
import com.simplecli.render.inline.InlineRenderer;
import com.simplecli.image.ClipboardImage;
import com.simplecli.mcp.McpServerManager;
import com.simplecli.mcp.mention.AtMentionExpander;
import com.simplecli.plan.ExecutionPlan;
import com.simplecli.rag.CodeIndex;
import com.simplecli.rag.CodeRetriever;
import com.simplecli.rag.CodeRelation;
import com.simplecli.rag.SearchResultFormatter;
import com.simplecli.ai.runtime.CancellationContext;
import com.simplecli.runtime.ModeAgents;
import com.simplecli.runtime.RootTaskScope;
import com.simplecli.runtime.InteractiveInput;
import com.simplecli.runtime.RootTaskLlmClient;
import com.simplecli.observability.LangfuseTelemetry;
import com.simplecli.runtime.task.DurableTaskManager;
import com.simplecli.runtime.task.TaskCommandFormatter;
import com.simplecli.snapshot.SnapshotService;
import com.simplecli.snapshot.WorkspaceRestorePlanner;
import com.simplecli.snapshot.WorkspaceRestoreService;
import com.simplecli.snapshot.SnapshotService.TreeTurnCapture;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.history.TreeSession;
import com.simplecli.skill.SkillRegistry;
import com.simplecli.tui.TerminalInputLock;
import com.simplecli.tool.ToolRegistry;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.MaskingCallback;
import org.jline.reader.EndOfFileException;
import org.jline.reader.UserInterruptException;
import org.jline.reader.Reference;
import org.jline.widget.AutosuggestionWidgets;
import org.jline.widget.AutopairWidgets;
import org.jline.keymap.KeyMap;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

import static com.simplecli.cli.CliTerminalInput.*;
import static com.simplecli.cli.CliStatusDisplay.*;
import static com.simplecli.cli.CliModelConfigCommands.*;
import static com.simplecli.cli.BrowserChannelCommands.*;
import static com.simplecli.cli.WechatChannelControl.*;

/**
 * 交互式 CLI 会话：装配终端、模型、工具与界面组件，跑命令分发和任务执行的主循环。
 * 这段逻辑从 Main.main() 原样搬出（阶段 5 步骤 1），行为保持一致；Main 只负责启动、选择入口和退出。
 */
final class InteractiveCliSession {

    void run() throws IOException {
        SimpleCliConfig config = SimpleCliConfig.load();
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
            com.simplecli.hitl.LlmApprovalClassifier approvalClassifier = new com.simplecli.hitl.LlmApprovalClassifier(
                    approvalClassifierClient(llmClientRef, config));
            hitlToolRegistry.setAutoApprovalReviewer(approvalClassifier);
            BrowserSession browserSession = new BrowserSession();
            BrowserConnectivityCheck browserConnectivityCheck = new BrowserConnectivityCheck();
            hitlToolRegistry.setBrowserGuard(new BrowserGuard(browserSession, new SensitivePagePolicy()));
            McpServerManager mcpServerManager = new McpServerManager(hitlToolRegistry, Path.of("."));
            AtomicReference<SkillRegistry> skillRegistryRef = new AtomicReference<>();
            hitlToolRegistry.setBrowserConnector(new com.simplecli.browser.BrowserConnector() {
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
                    .history(new SimpleCliHistory())
                    .completer(new SimpleCliCompleter(mcpServerManager::resourceCandidates,
                            () -> skillRegistryRef.get() == null ? List.of() : skillRegistryRef.get().allSkills(), () -> config))
                    .highlighter(new SimpleCliHighlighter())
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
                Runtime.getRuntime().addShutdownHook(new Thread(mcpServerManager::close, "simplecli-mcp-shutdown"));
            } catch (Exception e) {
                startupNote = "MCP 初始化失败: " + e.getMessage();
            }
            AtMentionExpander mentionExpander = new AtMentionExpander(mcpServerManager);
            LocalPathMentionExpander localPathMentionExpander = new LocalPathMentionExpander(Path.of("."));

            // === Skill 系统初始化 ===
            Path home = Path.of(System.getProperty("user.home"));
            Path skillsCacheDir = home.resolve(".simplecli/skills-cache");
            Path userSkillsDir = home.resolve(".simplecli/skills");
            Path projectSkillsDir = Path.of(".simplecli/skills").toAbsolutePath();
            try {
                new com.simplecli.skill.SkillBuiltinExtractor(skillsCacheDir).extractAll();
            } catch (Exception e) {
                startupNote = appendStartupNote(startupNote, "内置 skill 解压失败: " + e.getMessage());
            }
            com.simplecli.skill.SkillStateStore skillStateStore = new com.simplecli.skill.SkillStateStore(home.resolve(".simplecli/skills.json"));
            com.simplecli.skill.SkillRegistry skillRegistry = new com.simplecli.skill.SkillRegistry(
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
            com.simplecli.tool.CommandSandboxStatus sandboxStatus = hitlToolRegistry.configureCommandSandbox(
                    com.simplecli.tool.CommandSandboxMode.fromConfiguration(),
                    Path.of(hitlToolRegistry.getProjectPath()));
            startupNote = appendStartupNote(startupNote, sandboxStatus.message());

            Agent reactAgent = new Agent(llmClient, hitlToolRegistry);
            reactAgent.getMemoryManager().setAutoFactExtractionEnabled(
                    com.simplecli.memory.AutoFactExtractor.enabledByConfiguration());
            reactAgent.setConversationLedger(conversationLedger);
            com.simplecli.history.SessionResume.recordSessionStart(
                    conversationLedger, reactAgent.getToolRegistry().getProjectPath());
            reactAgent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
            reactAgent.setSkillRegistry(skillRegistry);
            Path projectRoot = Path.of(reactAgent.getToolRegistry().getProjectPath());
            DurableTaskManager taskManager = HeadlessTaskEntry.openTaskManager(llmClientRef, projectRoot);
            // 先把工作区初始化为检查中并运行启动扫描，扫描结论为 CLEAN 才允许后台领取；
            // SQLite 初始化（openTaskManager 内）和过期租约回收保持可用：查询、取消、终端恢复命令不受影响。
            taskManager.blockAdmission("启动工作区检查进行中，后台任务暂停领取");
            WorkspaceRestoreService workspaceRestoreService = WorkspaceRestoreService.forAgent(reactAgent);
            WorkspaceRestoreService.ScanResult startupPendingScan =
                    workspaceRestoreService.scanPendingOnStartup(reactAgent);
            // 检查结束：按结论一次性开闸或保持阻塞；不因 PENDING/FAILED 退出 CLI。
            com.simplecli.snapshot.WorkspaceActivityAccess.WorkspaceActivityView taskAdmission =
                    com.simplecli.snapshot.WorkspaceActivityAccess.forProject(projectRoot);
            applyTaskAdmission(taskManager, taskAdmission);
            Runtime.getRuntime().addShutdownHook(new Thread(taskManager::close, "simplecli-task-shutdown"));
            WechatRuntimeController wechatRuntime = new WechatRuntimeController(renderer);
            Runtime.getRuntime().addShutdownHook(new Thread(wechatRuntime::stop, "simplecli-wechat-shutdown"));
            if (!startupPendingScan.output().isBlank()) {
                startupNote = appendStartupNote(startupNote,
                        taskAdmission.scanState() == com.simplecli.snapshot.WorkspaceActivityAccess.ScanState.FAILED
                                ? "工作区恢复检查不完整，已暂停新任务；请按下方提示执行 /recovery rescan"
                                : "发现未完成的文件恢复记录，请查看下方提示");
            }
            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
            StartupScreenInfo startupScreenInfo = startupScreenInfo(llmClient, mcpServerManager, skillRegistry, startupNote);
            if (renderer instanceof InlineRenderer inline) {
                inline.installStartupScreen(startupScreenLines(startupScreenInfo), 3);
            } else {
                printStartupScreen(ui, startupScreenInfo);
            }
            if (!startupPendingScan.output().isBlank()) {
                ui.println(startupPendingScan.output());
            }
            boolean nextTaskUsePlanMode = false;
            // 独立索引目标：/index 记录它，/search、/graph 读取它；与工作区互不影响
            String indexTarget = ".";
            boolean nextTaskUseTeamMode = false;

            // 扫描已完成（CLEAN 或保持阻塞）：现在才启动后台 Worker。检查通过前 worker 不领取。
            taskManager.start();

            // === TUI / CLI 分支判断 ===
            // 旧 SIMPLECLI_TUI=true 路径仍走 Lanterna 全屏 TUI（Day 5 后由 LanternaRenderer 接管）。
            if (com.simplecli.tui.lanterna.TuiBootstrap.shouldUseTui(terminal)) {
                try {
                    com.simplecli.tui.lanterna.TuiBootstrap.launch(config, llmClient, reactAgent, hitlHandler);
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

            InteractiveInput busyInput = new InteractiveInput();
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
                    String queued = busyInput.next();
                    if (queued != null) {
                        promptInput = PromptInput.submitted(queued);
                    } else if (busyInput.hasDraft()) {
                        promptInput = PromptInput.submitted(lineReader.readLine(renderer.inputPrompt(),
                                renderer.inputRightPrompt(), (org.jline.reader.MaskingCallback) null, busyInput.takeDraft()));
                    } else {
                        promptInput = readPromptInput(terminal, lineReader, renderer,
                                nextTaskUsePlanMode || nextTaskUseTeamMode, spaciousPrompt);
                    }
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
                                ui.println("   这份 SIMPLECLI.md 会在后续 system prompt 的 Project Context 中注入。\n");
                            } else {
                                ui.println("ℹ️ " + result.message());
                                ui.println("   路径: " + result.path() + "\n");
                            }
                        } catch (IOException e) {
                            ui.println("❌ 生成 SIMPLECLI.md 失败: " + e.getMessage() + "\n");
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
                        String payload = command.payload();
                        if (payload != null && "clean".equalsIgnoreCase(payload.trim())) {
                            SnapshotService snapshotService =
                                    reactAgent.getToolRegistry().getSnapshotService();
                            String preview = snapshotService.clean();
                            if (!preview.startsWith("⚠️")) {
                                ui.println(preview);
                                ui.println();
                                continue;
                            }
                            ui.println(preview);
                            boolean confirmed = false;
                            try {
                                String answer = lineReader.readLine(
                                        "在本地终端输入 yes 确认清理 Side-Git 快照；其他任意输入取消（默认取消）> ");
                                confirmed = answer != null && "yes".equalsIgnoreCase(answer.trim());
                            } catch (RuntimeException ignored) {
                                confirmed = false;
                            }
                            if (confirmed) {
                                ui.println(snapshotService.cleanConfirmed());
                            } else {
                                ui.println("已取消清理快照，未删除任何内容。");
                            }
                            ui.println();
                            continue;
                        }
                        printSnapshotCommand(ui, reactAgent.getToolRegistry().getSnapshotService(), payload);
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
                    case TREE -> {
                        TreeCommandHandler.Result result =
                                TreeCommandHandler.handleTree(reactAgent, command.payload());
                        ui.println(result.output());
                        if (result.selectionChanged()) {
                            hitlHandler.clearApprovedAll();
                            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        }
                        continue;
                    }
                    case SWITCH -> {
                        TreeCommandHandler.Result result = TreeCommandHandler.handleSwitch(
                                reactAgent,
                                command.payload(),
                                workspaceRestoreService,
                                prompt -> {
                                    String answer = lineReader.readLine(prompt);
                                    return answer != null && "yes".equalsIgnoreCase(answer.trim());
                                },
                                prompt -> BranchSummaries.chooseFromInput(lineReader::readLine, prompt));
                        ui.println(result.output());
                        if (result.selectionChanged()) {
                            hitlHandler.clearApprovedAll();
                            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        }
                        continue;
                    }
                    case RECOVERY -> {
                        RecoveryCommandHandler.Result result = RecoveryCommandHandler.handle(
                                reactAgent,
                                command.payload(),
                                workspaceRestoreService,
                                prompt -> {
                                    // 无可用终端、拒绝、空输入、取消、EOF 都不算确认；
                                    // 只认本地输入 yes，不继承自动批准。
                                    String answer;
                                    try {
                                        answer = lineReader.readLine(prompt);
                                    } catch (RuntimeException unavailable) {
                                        return false;
                                    }
                                    return answer != null && "yes".equalsIgnoreCase(answer.trim());
                                });
                        ui.println(result.output());
                        if (result.taskAdmissionChanged()) {
                            applyTaskAdmission(taskManager,
                                    com.simplecli.snapshot.WorkspaceActivityAccess.forProject(
                                            Path.of(reactAgent.getToolRegistry().getProjectPath())));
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
                            List<com.simplecli.rag.VectorStore.SearchResult> results = retriever.hybridSearch(query, 5);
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
                root.attachInteractiveInput(busyInput);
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
                    StringBuilder approvalRequest = new StringBuilder(submittedInput);
                    root.setSteeringObserver(supplement -> {
                        approvalRequest.append("\nUser supplement: ").append(supplement);
                        approvalClassifier.setCurrentUserRequest(approvalRequest.toString());
                        hitlToolRegistry.startAutoReviewTurn();
                    });
                    root.enableSteering();
                    runTask = () -> reactAgent.runWithOutcome(taskInput, confirmedContract);
                }
                SnapshotService snapshotService = reactAgent.getToolRegistry().getSnapshotService();
                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, snapshotMode));
                ExecutionOutcome outcome;
                String treeTurnNotice = "";
                if ("react".equals(snapshotMode)) {
                    String turnId = "react-" + java.util.UUID.randomUUID();
                    String nodeId = java.util.UUID.randomUUID().toString();
                    Agent.TreeTurnStart startResult = reactAgent.startTreeTurn(turnId, nodeId);
                    if (startResult.started()) {
                        final String finalTurnId = turnId;
                        final Agent.TreeTurnStart started = startResult;
                        final ExecutionOutcome[] holder = new ExecutionOutcome[1];
                        final String[] notice = new String[1];
                        final String treeSummary = treeTurnSummary(taskInput);
                        outcome = runOutcomeWithCancelSupport(terminal, ui, root, () -> {
                            TreeTurnCapture<ExecutionOutcome> capture = null;
                            boolean finalized = false;
                            try {
                                capture = snapshotService.runTreeTurn(finalTurnId, treeSummary, () -> {
                                    ExecutionOutcome value = reactAgent.runWithOutcome(taskInput, confirmedContract);
                                    holder[0] = value;
                                    return value;
                                });
                                SessionTreeIndex.SnapshotRef snapshotRef =
                                        snapshotRefForCapture(finalTurnId, capture);
                                Agent.TreeTurnCompletion completion =
                                        reactAgent.completeTreeTurn(started.sessionStart(), holder[0], snapshotRef);
                                finalized = true;
                                notice[0] = treeTurnNotice(completion);
                                if (capture.failure() != null) {
                                    Throwable failure = capture.failure();
                                    if (failure instanceof Exception exception) {
                                        throw exception;
                                    }
                                    if (failure instanceof Error error) {
                                        throw error;
                                    }
                                    throw new RuntimeException(failure);
                                }
                                if (holder[0] == null) {
                                    throw new IllegalStateException("本轮未返回执行结果");
                                }
                                return holder[0];
                            } finally {
                                if (!finalized) {
                                    try {
                                        SessionTreeIndex.SnapshotRef snapshotRef = capture == null
                                                ? SessionTreeIndex.SnapshotRef.empty("轮次包装异常，未完成同步快照")
                                                : snapshotRefForCapture(finalTurnId, capture);
                                        Agent.TreeTurnCompletion completion = reactAgent.completeTreeTurn(
                                                started.sessionStart(), holder[0], snapshotRef);
                                        notice[0] = treeTurnNotice(completion);
                                    } catch (RuntimeException ignored) {
                                        // 内存提交失败已由 TreeSession 标记 dirty/基准失效。
                                    }
                                }
                            }
                        });
                        if (notice[0] != null) {
                            treeTurnNotice = notice[0];
                        }
                    } else {
                        if (reactAgent.getConversationLedger().isEnabled()) {
                            treeTurnNotice = "⚠️ 本轮未进入会话树: " + startResult.reason() + "\n";
                        }
                        outcome = runOutcomeWithCancelSupport(terminal,
                                ui,
                                root,
                                () -> snapshotService.runTurn(snapshotMode, taskInput, runTask::call));
                    }
                } else {
                    outcome = runOutcomeWithCancelSupport(terminal,
                            ui,
                            root,
                            () -> snapshotService.runTurn(snapshotMode, taskInput, runTask::call));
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
                if (renderer instanceof InlineRenderer inline) {
                    boolean completed = outcome.reason() == ExecutionOutcome.Reason.COMPLETED
                            && (outcome.acceptance() == null
                            || outcome.acceptance().verdict() == TaskAcceptance.Verdict.VERIFIED
                            || outcome.acceptance().verdict() == TaskAcceptance.Verdict.UNVERIFIABLE);
                    inline.finishTask(completed);
                }
                if (!treeTurnNotice.isBlank()) {
                    ui.println(treeTurnNotice.trim());
                    ui.println();
                }
                }
            }
            ui.println("\n👋 再见!");
            wechatRuntime.stop();
            renderer.close();
        }
    }

    private static SessionTreeIndex.SnapshotRef snapshotRefForCapture(
            String turnId, TreeTurnCapture<?> capture) {
        if (capture == null) {
            return SessionTreeIndex.SnapshotRef.empty("轮次未返回快照捕获结果");
        }
        boolean complete = capture.complete();
        String pre = capture.pre() != null && capture.pre().captured()
                ? capture.preCommitId() : "";
        String post = complete ? capture.postCommitId() : "";
        return new SessionTreeIndex.SnapshotRef(turnId, pre, post, complete,
                complete ? "" : capture.missingReason(), false);
    }

    private static String treeTurnNotice(Agent.TreeTurnCompletion completion) {
        if (completion == null) {
            return "";
        }
        if (completion.committed()) {
            if (completion.snapshotMissingReason() != null
                    && !completion.snapshotMissingReason().isBlank()) {
                return "⚠️ 本轮对话已发布为节点，但文件快照不可用: "
                        + completion.snapshotMissingReason() + "（仅对话切换可用）";
            }
            return "";
        }
        return "⚠️ 本轮未发布为可切换节点: " + completion.reason();
    }

    private static String treeTurnSummary(String input) {
        String normalized = input == null ? "" : input.replaceAll("\\s+", " ").trim();
        if (normalized.length() > 120) {
            normalized = normalized.substring(0, 120) + "...";
        }
        return "mode=react\ninput=" + normalized;
    }

    /**
     * /index 的索引目标选择：只把目标记进 ToolRegistry 的独立索引位，不改工作区。
     * 路径不存在视为索引失败，保留先前选择。包内可见供回归测试直接调用。
     */
    static String applyIndexSelection(String requestedPath, ToolRegistry toolRegistry) {
        Path root = Path.of(requestedPath).toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            return toolRegistry.ragIndexTarget() != null
                    ? toolRegistry.ragIndexTarget() : toolRegistry.getProjectPath();
        }
        toolRegistry.setRagIndexTarget(root.toString());
        return root.toString();
    }

    private static final int CTRL_O = 15;


    static PlanExecuteAgent createPlanAgent(LlmClient llmClient, Agent reactAgent,
                                                    Terminal terminal, LineReader lineReader, PrintStream out) {
        out.println("📋 使用 Plan-and-Execute 模式\n");
        return ModeAgents.planAgent(
                llmClient,
                reactAgent,
                createPlanReviewHandler(terminal, lineReader, out),
                out);
    }


    static AgentOrchestrator createTeamAgent(LlmClient llmClient, Agent reactAgent, PrintStream out) {
        out.println("👥 使用 Multi-Agent 协作模式\n");
        return ModeAgents.teamAgent(llmClient, reactAgent, out);
    }


    private static PlanExecuteAgent.PlanReviewHandler createPlanReviewHandler(Terminal terminal,
                                                                              LineReader lineReader,
                                                                              PrintStream out) {
        // 审阅在任务线程里读终端，期间主线程的 ESC 监听必须让出输入，否则按键会被抢走
        return (String goal, ExecutionPlan plan) -> TerminalInputLock.exclusive(
                () -> reviewPlan(terminal, lineReader, out, plan));
    }


    private static PlanExecuteAgent.PlanReviewDecision reviewPlan(Terminal terminal,
                                                                  LineReader lineReader,
                                                                  PrintStream out,
                                                                  ExecutionPlan plan) {
        boolean expanded = false;
        out.println(plan.summarize());
        out.println("📝 计划已生成。");
        out.println("   - 回车：按当前计划执行");
        out.println("   - Ctrl+O：展开完整计划");
        out.println("   - ESC：折叠或取消本次计划");
        out.println("   - I：输入补充要求，在当前计划上修改\n");

        while (true) {
            KeyReadResult keyReadResult = readSingleKeyFromTerminal(terminal);
            if (keyReadResult.ignoredControlSequence()) {
                continue;
            }

            // 审阅时粘贴的内容按补充要求处理：预填进“补充>”，用户确认后回车再提交
            if (keyReadResult.pastedText() != null) {
                out.println();
                String supplementInput = lineReader.readLine(
                        "补充> ", null, (MaskingCallback) null, keyReadResult.pastedText()).trim();
                return mapReviewDecision(PlanReviewInputParser.parse(supplementInput));
            }

            Integer key = keyReadResult.key();
            if (key != null) {
                // Enter
                if (key == '\n' || key == '\r') {
                    out.println();
                    return PlanExecuteAgent.PlanReviewDecision.execute();
                }

                // ESC (27)
                if (key == 27) {
                    out.println();
                    if (expanded) {
                        expanded = false;
                        out.println(plan.summarize());
                        out.println("📁 已退出完整计划视图，继续按 Enter / Ctrl+O / ESC / I。\n");
                        continue;
                    }
                    return PlanExecuteAgent.PlanReviewDecision.cancel();
                }

                // I 或 i
                if (key == 'i' || key == 'I') {
                    out.println();
                    String supplementInput = lineReader.readLine("补充> ").trim();
                    PlanReviewInputParser.Decision supplementDecision =
                            PlanReviewInputParser.parse(supplementInput);
                    return mapReviewDecision(supplementDecision);
                }

                // Ctrl+O
                if (key == CTRL_O) {
                    out.println();
                    out.println(plan.visualize());
                    expanded = true;
                    out.println("👆 已展开完整计划，继续按 Enter / Ctrl+O / ESC / I。\n");
                    continue;
                }

                out.println();
                out.println("未识别按键，请按 Enter / Ctrl+O / ESC / I。\n");
                continue;
            }

            // 如果无法读取单键，回退到行输入模式
            String decisionInput = lineReader.readLine("操作/补充> ").trim();
            if (decisionInput.equalsIgnoreCase("/view")) {
                out.println();
                out.println(plan.visualize());
                expanded = true;
                out.println("👆 已展开完整计划，继续输入 Enter / /cancel / 补充要求。\n");
                continue;
            }
            PlanReviewInputParser.Decision decision = PlanReviewInputParser.parse(decisionInput);
            return mapReviewDecision(decision);
        }
    }


    static void configureSlashCommandHint(LineReader lineReader) {
        if (lineReader == null) {
            return;
        }
        lineReader.getWidgets().put("simplecli-slash-command-hint", () -> {
            lineReader.getBuffer().write("/");
            return true;
        });
        Reference slashHint = new Reference("simplecli-slash-command-hint");
        bindSlashWidget(lineReader, LineReader.MAIN, slashHint);
        bindSlashWidget(lineReader, LineReader.EMACS, slashHint);
        bindSlashWidget(lineReader, LineReader.VIINS, slashHint);
    }


    static void configureJLineInteractiveWidgets(LineReader lineReader) {
        if (lineReader == null) {
            return;
        }
        new AutosuggestionWidgets(lineReader).enable();
        new AutopairWidgets(lineReader).enable();
        // JLine TailTipWidgets 会通过 Status 预留多行底部区域；如果在首屏前 enable，
        // banner 前会出现大段空白，输入行下方也会长期空出一块。命令说明后续用
        // 不预留布局的方式展示，避免破坏 Claude Code / Qoder 风格的 inline 体验。
    }


    /**
     * 审批分类器优先选当前供应商目录中的 Flash 模型（请求时关闭思考）；
     * 没有 Flash 入口时沿用会话模型。可用 SIMPLECLI_AUTO_CLASSIFIER_MODEL 覆盖。按供应商 + 模型缓存。
     */
    static java.util.function.Supplier<LlmClient> approvalClassifierClient(AtomicReference<LlmClient> current,
                                                                         SimpleCliConfig config) {
        AtomicReference<String> cachedKey = new AtomicReference<>();
        AtomicReference<LlmClient> cachedClient = new AtomicReference<>();
        return () -> {
            LlmClient session = current.get();
            if (session == null) {
                return null;
            }
            String override = CliStartup.loadConfigValue("SIMPLECLI_AUTO_CLASSIFIER_MODEL", null);
            String model = override == null || override.isBlank()
                    ? ModelCatalog.approvalModel(session.getProviderName(), session.getModelName())
                    : override.trim();
            String key = session.getProviderName() + "/" + model;
            if (!key.equals(cachedKey.get())) {
                cachedClient.set(LlmClientFactory.createApprovalClassifier(session.getProviderName(), model, config));
                cachedKey.set(key);
            }
            return cachedClient.get();
        };
    }


    /** Shift+Tab 在终端里发送 ESC [ Z，绑定成循环切换会话模式。 */
    static final String SHIFT_TAB = "\033[Z";


    /**
     * 决定这条输入走哪条执行路径：本条输入里显式写的 /plan、/team 优先，
     * 其次是上一条 /plan、/team 留下的一次性标记，最后才是 plan 会话模式。
     */
    static String resolveRunMode(CliCommandParser.CommandType commandType,
                                 boolean pendingPlan,
                                 boolean pendingTeam,
                                 boolean planSessionMode) {
        if (commandType == CliCommandParser.CommandType.SWITCH_PLAN) {
            return "plan";
        }
        if (commandType == CliCommandParser.CommandType.SWITCH_TEAM) {
            return "team";
        }
        if (pendingPlan) {
            return "plan";
        }
        if (pendingTeam) {
            return "team";
        }
        return planSessionMode ? "plan" : "react";
    }


    static String returnModeHint(SessionModeController sessionModes, String verb) {
        return verb + (sessionModes.planMode() ? " plan 模式" : "默认 ReAct");
    }


    static void bindSessionModeCycle(LineReader lineReader, Runnable onCycle) {
        if (lineReader == null) {
            return;
        }
        lineReader.getWidgets().put("simplecli-cycle-session-mode", () -> {
            onCycle.run();
            if (lineReader.isReading()) {
                lineReader.callWidget(LineReader.REDISPLAY);
            }
            return true;
        });
        Reference cycle = new Reference("simplecli-cycle-session-mode");
        for (String keyMapName : List.of(LineReader.MAIN, LineReader.EMACS, LineReader.VIINS)) {
            KeyMap<org.jline.reader.Binding> keyMap = lineReader.getKeyMaps().get(keyMapName);
            if (keyMap != null) {
                keyMap.bind(cycle, SHIFT_TAB);
            }
        }
    }


    private static void bindSlashWidget(LineReader lineReader, String keyMapName, Reference slashHint) {
        KeyMap<org.jline.reader.Binding> keyMap = lineReader.getKeyMaps().get(keyMapName);
        if (keyMap != null) {
            keyMap.bind(slashHint, "/");
        }
    }


    static void bindCtrlOToFoldableBlocks(LineReader lineReader, InlineRenderer inline) {
        if (lineReader == null || inline == null) {
            return;
        }
        lineReader.getWidgets().put("simplecli-toggle-foldable", () -> {
            inline.toggleLastBlock();
            lineReader.callWidget(LineReader.REDISPLAY);
            return true;
        });
        Reference ref = new Reference("simplecli-toggle-foldable");
        String ctrlO = String.valueOf((char) 15);  // Ctrl+O
        for (String mapName : new String[]{LineReader.MAIN, LineReader.EMACS, LineReader.VIINS}) {
            KeyMap<org.jline.reader.Binding> map = lineReader.getKeyMaps().get(mapName);
            if (map != null) {
                map.bind(ref, ctrlO);
            }
        }
    }


    // Ctrl+V 抓系统剪贴板里的图片到 ~/.simplecli/cache/ 并把 @image:<path> 注入当前输入行。
    // 失败（无图 / headless / IO 错误）时只打提示，不破坏现有 buffer，覆盖掉 JLine 默认的
    // quoted-insert 没有交互价值。注意 macOS Cmd+V 通常被终端劫持成本地粘贴文本，所以这里
    // 绑的是 Ctrl+V（ASCII 22 / SYN），iTerm / Terminal.app 默认不会拦截。
    //
    // 输入层不按模型名拦截图片：与 Claude Code 类似，先把图片读成附件收进
    // prompt；模型是否接受 image block 由 provider API 自己处理。
    static void bindCtrlVToClipboardImage(LineReader lineReader) {
        if (lineReader == null) {
            return;
        }
        lineReader.getWidgets().put("simplecli-paste-clipboard-image", () -> {
            ClipboardImage.GrabResult grab = ClipboardImage.grab();
            if (!grab.ok()) {
                lineReader.printAbove("⚠️ Ctrl+V 抓图失败: " + grab.error());
                lineReader.callWidget(LineReader.REDISPLAY);
                return true;
            }
            String token = "@image:<" + grab.path().toAbsolutePath() + "> ";
            lineReader.getBuffer().write(token);
            lineReader.callWidget(LineReader.REDISPLAY);
            return true;
        });
        Reference ref = new Reference("simplecli-paste-clipboard-image");
        String ctrlV = String.valueOf((char) 22);  // Ctrl+V (SYN)
        for (String mapName : new String[]{LineReader.MAIN, LineReader.EMACS, LineReader.VIINS}) {
            KeyMap<org.jline.reader.Binding> map = lineReader.getKeyMaps().get(mapName);
            if (map != null) {
                map.bind(ref, ctrlV);
            }
        }
    }


    static void bindEscToClearInput(LineReader lineReader) {
        if (lineReader == null) {
            return;
        }
        lineReader.getWidgets().put("simplecli-clear-input", () -> {
            clearInputBuffer(lineReader);
            lineReader.callWidget(LineReader.REDISPLAY);
            return true;
        });
        Reference clearInput = new Reference("simplecli-clear-input");
        String esc = KeyMap.esc();
        for (String mapName : new String[]{LineReader.MAIN, LineReader.EMACS, LineReader.VIINS}) {
            KeyMap<org.jline.reader.Binding> map = lineReader.getKeyMaps().get(mapName);
            if (map != null) {
                map.bind(clearInput, esc);
            }
        }
    }


    static void clearInputBuffer(LineReader lineReader) {
        if (lineReader == null || lineReader.getBuffer() == null) {
            return;
        }
        lineReader.getBuffer().clear();
    }


    /**
     * 按工作区扫描结论开闸或阻塞后台任务领取。CLEAN 才开闸；重复调用不会重复建线程池。
     */
    static void applyTaskAdmission(DurableTaskManager taskManager,
                                   com.simplecli.snapshot.WorkspaceActivityAccess.WorkspaceActivityView activity) {
        // 统一按进程内状态的准入结论开闸/阻塞（包含检查中、待恢复、扫描失败、恢复互斥）；
        // 重复调用只更新状态，不创建新线程池。
        String denied = activity.admissionDeniedReason();
        if (denied == null || denied.isBlank()) {
            taskManager.openAdmission();
        } else {
            taskManager.blockAdmission(denied);
        }
    }

    private static PlanExecuteAgent.PlanReviewDecision mapReviewDecision(PlanReviewInputParser.Decision decision) {
        return switch (decision.type()) {
            case EXECUTE -> PlanExecuteAgent.PlanReviewDecision.execute();
            case CANCEL -> PlanExecuteAgent.PlanReviewDecision.cancel();
            case SUPPLEMENT -> PlanExecuteAgent.PlanReviewDecision.supplement(decision.feedback());
        };
    }
}
