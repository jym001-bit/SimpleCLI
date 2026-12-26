package com.simplecli.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.simplecli.agent.ExecutionOutcome;
import com.simplecli.history.SessionTreeIndex;
import com.simplecli.llm.LlmClient;
import com.simplecli.snapshot.SessionTreeTestSupport;
import com.simplecli.snapshot.WorkspaceRestorePlanner;
import com.simplecli.snapshot.WorkspaceRestoreService;
import com.simplecli.tool.ToolRegistry;
import org.jline.reader.Candidate;
import org.jline.reader.ParsedLine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工作区恢复可靠性改造 R05、R06、R08、R13、R15 的本地 CLI / 无界面入口验收。 */
class RecoveryCommandHardeningTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    private SessionTreeTestSupport.PropertySandbox props;
    private final List<SessionTreeTestSupport.Harness> harnesses = new ArrayList<>();

    @BeforeEach
    void setUp() {
        props = new SessionTreeTestSupport.PropertySandbox(tempDir);
        WorkspaceRestoreService.resetTestHooks();
    }

    @AfterEach
    void tearDown() {
        WorkspaceRestoreService.resetTestHooks();
        for (SessionTreeTestSupport.Harness harness : harnesses) {
            harness.close();
        }
        props.close();
    }

    private SessionTreeTestSupport.Harness harness(Path project, String sessionId) throws Exception {
        SessionTreeTestSupport.Harness harness = new SessionTreeTestSupport.Harness(
                project, tempDir.resolve("history"), sessionId);
        harnesses.add(harness);
        return harness;
    }

    private WorkspaceRestoreService service(SessionTreeTestSupport.Harness h) {
        return new WorkspaceRestoreService(h.project, h.snapshotService,
                tempDir.resolve("private"), 1500, 800);
    }

    private Path project(String name) throws IOException {
        return Files.createDirectories(tempDir.resolve(name));
    }

    private static Path pendingFile(Path project, String opId) {
        return project.resolve(".simplecli/session-tree/pending").resolve(opId + ".json");
    }

    private String interruptedPending(Path project, String sessionId, String beforeB, String afterA)
            throws Exception {
        Files.writeString(project.resolve("b.txt"), "base\n", StandardCharsets.UTF_8);
        SessionTreeTestSupport.Harness h = harness(project, sessionId);
        h.writeTurn("A", "b.txt", afterA);
        SessionTreeIndex.NodeRef a = h.lastNode;
        h.writeTurn("B", "b.txt", beforeB);
        WorkspaceRestoreService restore = service(h);
        WorkspaceRestorePlanner.Plan plan = restore.preview(h.index(), a);
        assertTrue(plan.executable(), plan.previewText());
        AtomicReference<String> opId = new AtomicReference<>();
        WorkspaceRestoreService.testAfterFileAppliedHook = (op, path) -> {
            opId.set(op);
            throw new WorkspaceRestoreService.SimulatedCrash("interrupt after apply");
        };
        try {
            org.junit.jupiter.api.Assertions.assertThrows(WorkspaceRestoreService.SimulatedCrash.class,
                    () -> restore.apply(h.agent, plan));
        } finally {
            WorkspaceRestoreService.resetTestHooks();
        }
        assertNotNull(opId.get());
        assertTrue(Files.exists(pendingFile(project, opId.get())));
        return opId.get();
    }

    private static ParsedLine parsed(String line, String word) {
        return new ParsedLine() {
            @Override public String word() { return word; }
            @Override public int wordCursor() { return word.length(); }
            @Override public int wordIndex() { return 0; }
            @Override public List<String> words() { return List.of(word); }
            @Override public String line() { return line; }
            @Override public int cursor() { return line.length(); }
        };
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 项目目录与前缀私有目录的全部相对路径 + 内容哈希，用来断言“零写入”。 */
    private Map<Path, String> fingerprint() throws IOException {
        java.util.Map<Path, String> result = new TreeMap<>();
        for (Path root : List.of(tempDir.resolve("private"))) {
            if (!Files.exists(root)) {
                continue;
            }
            try (var walk = Files.walk(root)) {
                for (Path path : walk.filter(Files::isRegularFile).toList()) {
                    result.put(root.relativize(path), sha256(Files.readAllBytes(path)));
                }
            }
        }
        return result;
    }

    private static java.util.Map<Path, String> treeFingerprint(Path project, Path privateRoot)
            throws IOException {
        java.util.Map<Path, String> result = new TreeMap<>();
        for (Path root : List.of(project, privateRoot)) {
            if (!Files.exists(root)) {
                continue;
            }
            try (var walk = Files.walk(root)) {
                for (Path path : walk.filter(Files::isRegularFile).toList()) {
                    result.put(root.relativize(path), sha256(Files.readAllBytes(path)));
                }
            }
        }
        return result;
    }

    // R05：命令解析、帮助、补全、空参、额外参数、非法 ID 走本地处理，不进入模型。
    @Test
    void r05RecoveryParsingHelpCompletionAndInvalidArgumentsStayLocal() {
        assertEquals(CliCommandParser.CommandType.RECOVERY,
                CliCommandParser.parse("/recovery").type());
        assertEquals(null, CliCommandParser.parse("/recovery").payload());
        assertEquals("inspect abc", CliCommandParser.parse("/RECOVERY inspect abc").payload());
        assertEquals(CliCommandParser.CommandType.RECOVERY,
                CliCommandParser.parse("/recovery rescan").type());
        assertTrue(CliCommandParser.parse("/recoveryx").type() != CliCommandParser.CommandType.RECOVERY);
        assertTrue(CliCommandParser.parse("/recovery/foo").type() != CliCommandParser.CommandType.RECOVERY);

        // 帮助与补全。
        assertTrue(CliStatusDisplay.slashCommandHints().stream()
                .anyMatch(hint -> hint.insertText().equals("/recovery")));
        assertTrue(CliStatusDisplay.slashCommandHints().stream()
                .anyMatch(hint -> hint.insertText().startsWith("/recovery undo")));
        SimpleCliCompleter completer = new SimpleCliCompleter(List::of);
        List<Candidate> top = new ArrayList<>();
        completer.complete(null, parsed("/recovery ", ""), top);
        assertTrue(top.stream().anyMatch(c -> c.value().equals("inspect ")), top.toString());
        assertTrue(top.stream().anyMatch(c -> c.value().equals("undo ")), top.toString());
        assertTrue(top.stream().anyMatch(c -> c.value().equals("rescan")), top.toString());
        List<Candidate> inspect = new ArrayList<>();
        completer.complete(null, parsed("/recovery in", "in"), inspect);
        assertTrue(inspect.stream().anyMatch(c -> c.value().equals("inspect ")), inspect.toString());

        // 空参/额外参数/非法 ID/未知子命令都在本地给用法，不调用确认回调。
        AtomicBoolean confirmed = new AtomicBoolean(false);
        RecoveryCommandHandler.Confirmation mustNotRun = prompt -> {
            confirmed.set(true);
            return true;
        };
        String[] invalidPayloads = {
                "inspect", "inspect a b", "undo", "undo a b", "undo ../escape",
                "inspect a/b", "inspect a\\b", "undo ..", "rescan extra", "unknown", "undo ok --yes"
        };
        for (String payload : invalidPayloads) {
            RecoveryCommandHandler.Result result = RecoveryCommandHandler.handle(
                    null, payload, null, mustNotRun);
            assertTrue(result.output().contains("用法") || result.output().contains("不合法")
                            || result.output().contains("未知子命令"), payload + " -> " + result.output());
        }
        assertFalse(confirmed.get(), "非法参数不能进入确认或执行阶段");

        // 新增命令不暴露给模型工具。
        ToolRegistry registry = new ToolRegistry();
        assertFalse(registry.hasTool("/recovery"));
        assertFalse(registry.hasTool("recovery"));
        assertTrue(registry.getToolDefinitions().stream()
                .noneMatch(tool -> tool.name().toLowerCase().contains("recovery")));
    }

    // R06：列表、详情、取消、无终端、旧批准/auto 场景比较前后文件/记录/备份，零业务写入。
    @Test
    void r06ListInspectCancelNoTerminalAndOldApprovalPerformZeroBusinessWrites() throws Exception {
        Path project = project("r06");
        String opId = interruptedPending(project, "s-r06", "B-final\n", "A-partial\n");
        Path history = tempDir.resolve("history");
        SessionTreeTestSupport.Harness h = harness(project, "s-r06-2");
        WorkspaceRestoreService restore = service(h);
        java.util.Map<Path, String> before = treeFingerprint(project, tempDir.resolve("private"));
        byte[] historyBefore = Files.readAllBytes(history.resolve("raw").resolve("s-r06.jsonl"));
        boolean pendingBefore = Files.exists(pendingFile(project, opId));

        RecoveryCommandHandler.Result list = RecoveryCommandHandler.handle(h.agent, "", restore, null);
        assertTrue(list.output().contains(opId), list.output());
        assertTrue(list.output().contains("UNCOMMITTED"), list.output());
        assertTrue(list.output().contains("/recovery inspect " + opId), list.output());

        RecoveryCommandHandler.Result detail = RecoveryCommandHandler.handle(
                h.agent, "inspect " + opId, restore, null);
        assertTrue(detail.output().contains("b.txt"), detail.output());
        assertTrue(detail.output().contains("私有备份可用性"), detail.output());
        assertFalse(detail.output().contains("A-partial"), "详情不能打印文件正文");
        assertFalse(detail.output().contains("B-final"), "详情不能打印文件正文");

        // 无终端：确认回调为 null，不修改任何东西。
        RecoveryCommandHandler.Result noTerminal = RecoveryCommandHandler.handle(
                h.agent, "undo " + opId, restore, null);
        assertTrue(noTerminal.output().contains("需要本地交互终端明确确认"), noTerminal.output());

        // 取消/拒绝/空输入/旧批准：本地回调返回 false，不修改任何东西。
        RecoveryCommandHandler.Result cancelled = RecoveryCommandHandler.handle(
                h.agent, "undo " + opId, restore, prompt -> false);
        assertTrue(cancelled.output().contains("已取消"), cancelled.output());

        // 旧批准或 auto 自动确认不能通过命令参数绕过：--yes 已被拒绝，这里再确认 False 路径零写入。
        RecoveryCommandHandler.Result extraFlag = RecoveryCommandHandler.handle(
                h.agent, "undo " + opId + " --yes", restore, prompt -> true);
        assertTrue(extraFlag.output().contains("用法"), extraFlag.output());

        assertEquals(before, treeFingerprint(project, tempDir.resolve("private")),
                "只读与取消路径不得修改项目文件、待恢复记录或备份");
        assertTrue(pendingBefore && Files.exists(pendingFile(project, opId)));
        assertTrue(java.util.Arrays.equals(historyBefore,
                Files.readAllBytes(history.resolve("raw").resolve("s-r06.jsonl"))),
                "只读与取消路径不得写入会话日志");
        assertEquals("A-partial\n", Files.readString(project.resolve("b.txt")));
    }

    // R08：模拟写入后中断，新会话通过 /recovery undo 本地确认撤销；再次执行无新副作用。
    @Test
    void r08RestartInspectConfirmUndoRestoresBytesRemovesCreatedAndIsIdempotent() throws Exception {
        Path project = project("r08");
        String originalBytes = "B-原始字节\r\nline2\n";
        String appliedBytes = "A-partial-utf8-中文\n";
        String opId = interruptedPending(project, "s-r08", originalBytes, appliedBytes);
        // 追加一个 CREATE 变更（原文件不存在，本次写入新建），验证撤销时移除。
        byte[] createdBytes = "newly-created\n".getBytes(StandardCharsets.UTF_8);
        Files.write(project.resolve("created.txt"), createdBytes);
        Path pending = pendingFile(project, opId);
        ObjectNode node = (ObjectNode) JSON.readTree(Files.readString(pending, StandardCharsets.UTF_8));
        ArrayNode changes = (ArrayNode) node.get("changes");
        ObjectNode created = changes.get(0).deepCopy();
        created.put("path", "created.txt");
        created.put("action", "CREATE");
        created.put("beforeExists", false);
        created.put("beforeSha256", "");
        created.put("beforeMode", 0);
        created.put("afterExists", true);
        created.put("afterSha256", sha256(createdBytes));
        created.put("afterMode", 644);
        created.put("targetObjectId", "");
        changes.add(created);
        Files.writeString(pending, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node),
                StandardCharsets.UTF_8);

        SessionTreeTestSupport.Harness h = harness(project, "s-r08-2");
        WorkspaceRestoreService restore = service(h);
        RecoveryCommandHandler.Result inspect = RecoveryCommandHandler.handle(
                h.agent, "inspect " + opId, restore, null);
        assertTrue(inspect.output().contains("created.txt"), inspect.output());
        assertTrue(inspect.output().contains("仍等于本次写入结果（可撤销）"), inspect.output());

        AtomicReference<String> promptSeen = new AtomicReference<>();
        RecoveryCommandHandler.Result undo = RecoveryCommandHandler.handle(
                h.agent, "undo " + opId, restore, prompt -> {
                    promptSeen.set(prompt);
                    return true;
                });
        assertNotNull(promptSeen.get());
        assertTrue(promptSeen.get().contains("输入 yes"), promptSeen.get());
        assertTrue(undo.output().contains("✅"), undo.output());
        assertTrue(undo.taskAdmissionChanged());
        assertArrayEqualsBytes(originalBytes.getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(project.resolve("b.txt")));
        assertFalse(Files.exists(project.resolve("created.txt")));
        assertFalse(Files.exists(pending));
        assertFalse(Files.exists(java.nio.file.Path.of(
                node.path("privateBackupDir").asText())), "备份应随收尾清理");
        String bAfterUndo = Files.readString(project.resolve("b.txt"));
        byte[] bBytes = Files.readAllBytes(project.resolve("b.txt"));

        // 再次执行：记录已不存在，不调用本地确认，不修改文件。
        AtomicBoolean confirmedAgain = new AtomicBoolean(false);
        RecoveryCommandHandler.Result second = RecoveryCommandHandler.handle(
                h.agent, "undo " + opId, restore, prompt -> {
                    confirmedAgain.set(true);
                    return true;
                });
        assertFalse(confirmedAgain.get(), "记录已收尾时不应再次确认");
        assertEquals(bAfterUndo, Files.readString(project.resolve("b.txt")));
        assertTrue(java.util.Arrays.equals(bBytes, Files.readAllBytes(project.resolve("b.txt"))));
        assertFalse(Files.exists(project.resolve("created.txt")));

        // 新会话重复扫描得到 CLEAN，不再阻塞后台。
        SessionTreeTestSupport.Harness h2 = harness(project, "s-r08-3");
        WorkspaceRestoreService restore2 = service(h2);
        WorkspaceRestoreService.ScanResult rescan = restore2.scanPendingOnStartup(h2.agent);
        assertTrue(rescan.output().isEmpty(), rescan.output());
        assertTrue(com.simplecli.snapshot.WorkspaceActivityAccess.admissionDeniedReason(project) == null);
    }

    private static void assertArrayEqualsBytes(byte[] expected, byte[] actual) {
        assertTrue(java.util.Arrays.equals(expected, actual),
                "字节不一致: expected=" + java.util.Arrays.toString(expected)
                        + " actual=" + java.util.Arrays.toString(actual));
    }

    // R13：独立 HTTP/无界面入口按实际项目根识别磁盘未决记录；不同项目隔离且不写会话树。
    @Test
    void r13HeadlessGateChecksActualRootIsolatesProjectsAndSendsNoModelCall() throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home"));
        props.set("user.home", home.toString());
        props.set("simplecli.log.dir", Path.of("target", "workspace-recovery-hardening-test-logs")
                .toAbsolutePath().toString());
        props.set("simplecli.memory.auto.extract.enabled", "false");
        props.set("simplecli.command.sandbox", "off");
        props.set("simplecli.react.hard.max.iterations", "10");
        props.set("simplecli.react.token.budget", "1000000");
        props.set("simplecli.react.stagnation.window", "5");

        Path blocked = project("r13-blocked");
        String opId = interruptedPending(blocked, "s-r13", "B\n", "A\n");
        Path clean = project("r13-clean");
        Files.writeString(clean.resolve("README.md"), "readme\n", StandardCharsets.UTF_8);

        assertTrue(WorkspaceRecoveryGate.checkProjectRoot(blocked).contains(opId));
        assertTrue(WorkspaceRecoveryGate.checkProjectRoot(blocked).contains("/recovery"));
        assertEquals(null, WorkspaceRecoveryGate.checkProjectRoot(clean));

        // 损坏的未知文件也保守拒绝。
        Path corruptRoot = project("r13-corrupt");
        Path corruptPending = Files.createDirectories(corruptRoot.resolve(".simplecli/session-tree/pending"));
        Files.writeString(corruptPending.resolve("broken.json"), "{");
        assertTrue(WorkspaceRecoveryGate.checkProjectRoot(corruptRoot).contains("broken.json"));

        SessionTreeTestSupport.FakeLlm blockedLlm = new SessionTreeTestSupport.FakeLlm();
        java.util.Map<Path, String> blockedBefore =
                treeFingerprint(blocked, tempDir.resolve("private"));
        ExecutionOutcome denied = HeadlessTaskEntry.runHeadlessTask(
                "请读取 README.md 并总结内容", blockedLlm, blocked);
        assertEquals(ExecutionOutcome.Reason.EXECUTION_ERROR, denied.reason(), denied.displayContent());
        assertTrue(denied.displayContent().contains("/recovery"), denied.displayContent());
        assertTrue(blockedLlm.requests.isEmpty(), "拒绝运行不能发模型请求");
        assertTrue(Files.exists(pendingFile(blocked, opId)));
        assertEquals(blockedBefore, treeFingerprint(blocked, tempDir.resolve("private")),
                "拒绝运行不得写项目文件或会话树");

        // 不同项目不受阻塞；清空目录允许运行一次并真正进入模型。
        SessionTreeTestSupport.FakeLlm cleanLlm = new SessionTreeTestSupport.FakeLlm();
        cleanLlm.enqueue(List.of(SessionTreeTestSupport.answer("完成")));
        ExecutionOutcome allowed = HeadlessTaskEntry.runHeadlessTask(
                "请读取 README.md 并总结内容", cleanLlm, clean);
        assertEquals(ExecutionOutcome.Reason.COMPLETED, allowed.reason(), allowed.displayContent());
        assertEquals(1, cleanLlm.requests.size());
        assertEquals(null, WorkspaceRecoveryGate.checkProjectRoot(clean));

        // 目录类型不符（pending 是普通文件）也拒绝。
        Path wrongType = project("r13-wrong-type");
        Files.createDirectories(wrongType.resolve(".simplecli/session-tree"));
        Files.writeString(wrongType.resolve(".simplecli/session-tree/pending"), "not dir");
        assertTrue(WorkspaceRecoveryGate.checkProjectRoot(wrongType).contains("无法确认"));
    }

    // R15：原命令解析与完成回归；新增 /recovery 不影响 /switch、/restore、/snapshot。
    @Test
    void r15ExistingCommandParsingAndCompletionsUnchanged() {
        assertEquals(CliCommandParser.CommandType.TREE, CliCommandParser.parse("/tree").type());
        assertEquals(CliCommandParser.CommandType.SWITCH,
                CliCommandParser.parse("/switch node-1").type());
        assertEquals("node-1 --workspace",
                CliCommandParser.parse("/switch node-1 --workspace").payload());
        assertEquals(CliCommandParser.CommandType.RESTORE_SNAPSHOT,
                CliCommandParser.parse("/restore").type());
        assertEquals(CliCommandParser.CommandType.SNAPSHOT,
                CliCommandParser.parse("/snapshot clean").type());
        assertEquals("clean", CliCommandParser.parse("/snapshot clean").payload());

        SimpleCliCompleter completer = new SimpleCliCompleter(List::of);
        List<Candidate> tree = new ArrayList<>();
        completer.complete(null, parsed("/tree ", ""), tree);
        assertTrue(tree.stream().anyMatch(c -> c.displ().contains("/tree") || c.value().contains("tree")
                || c.descr() != null && c.descr().contains("节点")), tree.toString());
        List<Candidate> snapshots = new ArrayList<>();
        completer.complete(null, parsed("/snapshot c", "c"), snapshots);
        assertTrue(snapshots.stream().anyMatch(c -> c.value().startsWith("clean")), snapshots.toString());
        assertTrue(CliStatusDisplay.slashCommandHints().stream()
                .anyMatch(hint -> hint.insertText().startsWith("/switch ")));
    }
}
