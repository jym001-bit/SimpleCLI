package com.simplecli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.lsp.LspManager;
import com.simplecli.snapshot.SideGitManager;
import com.simplecli.snapshot.SnapshotConfig;
import com.simplecli.snapshot.SnapshotService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class BuiltInToolContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path workspace;

    @Test void builtInNamesDescriptionsAndSchemasMatchThePreSplitCatalog() throws Exception {
        try (var stream = Objects.requireNonNull(getClass().getResourceAsStream("/tool-contracts/built-in-tools.json"))) {
            JsonNode expected = JSON.readTree(stream);
            assertEquals(expected, JSON.valueToTree(new ToolRegistry().getToolDefinitions()));
        }
    }

    @Test void readKeepsFullTextAndTheLegacyRangeDefaults() throws Exception {
        String contents = IntStream.rangeClosed(1, 205).mapToObj(i -> "row-" + i).collect(Collectors.joining("\n", "", "\n"));
        Files.writeString(workspace.resolve("article.txt"), contents);
        ToolRegistry registry = registry();

        assertEquals("文件内容:\n" + contents, registry.executeTool("read_file", "{\"path\":\"article.txt\"}"));
        String ranged = registry.executeTool("read_file", "{\"path\":\"article.txt\",\"offset\":\" +2 \",\"limit\":\"unknown\"}");
        assertTrue(ranged.startsWith("文件内容: article.txt (lines 2-201 of 205)\n"), ranged);
        assertTrue(ranged.endsWith("...(已截断，可用 offset=202 继续读取)"), ranged);
        assertEquals("文件内容: article.txt 共 205 行，offset 超出范围",
                registry.executeTool("read_file", "{\"path\":\"article.txt\",\"offset\":206}"));
        var missing = registry.executeToolOutput("read_file", "{\"path\":\"missing.txt\"}");
        assertFalse(missing.successful());
        assertEquals("读取文件失败: 不是普通文件", missing.text());
    }

    @Test void changingWorkspaceAfterRegistrationAlsoChangesWhereFileToolsRun() throws Exception {
        Path left = Files.createDirectory(workspace.resolve("left"));
        Path right = Files.createDirectory(workspace.resolve("right"));
        Files.writeString(left.resolve("note.txt"), "old workspace");
        Files.writeString(right.resolve("note.txt"), "new workspace");
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(left.toString());
        assertEquals("文件内容:\nold workspace", registry.executeTool("read_file", "{\"path\":\"note.txt\"}"));

        registry.setProjectPath(right.toString());
        assertEquals("文件内容:\nnew workspace", registry.executeTool("read_file", "{\"path\":\"note.txt\"}"));
        assertEquals("文件已编辑: note.txt", registry.executeTool("edit_file",
                "{\"path\":\"note.txt\",\"old_text\":\"new\",\"new_text\":\"selected\"}"));
        assertEquals("old workspace", Files.readString(left.resolve("note.txt")));
        assertEquals("selected workspace", Files.readString(right.resolve("note.txt")));
        var outside = registry.executeToolOutput("write_file", "{\"path\":\"../left/note.txt\",\"content\":\"no\"}");
        assertFalse(outside.successful());
        assertEquals("🛡️ 策略拒绝: 路径越界: ../left/note.txt 不在项目根 " + right.toRealPath() + " 之内", outside.text());
        assertEquals("old workspace", Files.readString(left.resolve("note.txt")));
    }

    @Test void writesCreateParentsAndRunObserverAndDiagnosticsAfterWriting() throws Exception {
        ToolRegistry registry = registry();
        Path file = workspace.resolve("nested/result.txt");
        List<String> events = new ArrayList<>();
        registry.setWriteFileObserver((path, diff) -> {
            assertEquals("nested/result.txt", path);
            assertEquals("alpha", diff[1]);
            assertNull(diff[0]);
            assertTrue(Files.isRegularFile(file));
            events.add("observer");
            throw new IllegalStateException("observer errors do not fail the write");
        });
        registry.setLspManager(new LspManager(workspace.toString()) {
            @Override public void runPostEditLspHook(String displayPath, Path editedFile) {
                assertEquals("nested/result.txt", displayPath);
                assertEquals(file.toAbsolutePath().normalize(), editedFile);
                events.add("diagnostics");
                throw new IllegalStateException("diagnostic errors do not fail the write");
            }
        });
        var written = registry.executeToolOutput("write_file", "{\"path\":\"nested/result.txt\",\"content\":\"alpha\"}");
        assertTrue(written.successful(), written.text());
        assertEquals("文件已写入: nested/result.txt", written.text());
        assertEquals("alpha", Files.readString(file));
        assertEquals(List.of("observer", "diagnostics"), events);
    }

    @Test void writeBudgetUsesUtf8BytesAndInvalidWritesDoNotCreateFiles() throws Exception {
        ToolRegistry registry = registry();
        var invalid = registry.executeToolOutput("write_file", "{\"path\":\"note.txt\",\"content\":null}");
        assertFalse(invalid.successful());
        assertTrue(invalid.text().contains("参数不符合要求"), invalid.text());
        int bytes = (5 * 1024 * 1024 / 3 + 1) * 3;
        String oversize = "字".repeat(bytes / 3);
        var rejected = registry.executeToolOutput("write_file", JSON.writeValueAsString(Map.of("path", "note.txt", "content", oversize)));
        assertFalse(rejected.successful());
        assertEquals("🛡️ 策略拒绝: 写入内容 " + bytes + " 字节超过 5MB 上限", rejected.text());
        assertFalse(Files.exists(workspace.resolve("note.txt")));
    }

    @Test void scaffoldKeepsTheExistingTemplateContentsAndWorkspace() throws Exception {
        ToolRegistry registry = registry();
        Path demo = Files.createDirectory(workspace.resolve("demo"));
        Files.writeString(demo.resolve("package.json"), "existing");
        assertEquals("项目已创建: demo (类型: node)", registry.executeTool("create_project",
                "{\"name\":\"demo\",\"type\":\"node\"}"));
        assertEquals("{\"name\": \"demo\", \"version\": \"1.0.0\"}", Files.readString(demo.resolve("package.json")));
        assertEquals(workspace.toString(), registry.getProjectPath());
    }

    @Test void revertToolRestoresThePreTurnVersionOfAFileWrittenThroughTheRegistry() throws Exception {
        Path project = Files.createDirectory(workspace.resolve("project"));
        var manager = new SideGitManager(project,
                new SnapshotConfig(true, workspace.resolve("snapshots"), 10, List.of(".git", ".simplecli")));
        var service = new SnapshotService(manager);
        try {
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(project.toString());
            registry.setSnapshotService(service);
            Files.writeString(project.resolve("note.txt"), "before");
            manager.preTurnSnapshot("t1", "before test write");
            assertTrue(registry.executeToolOutput("write_file", "{\"path\":\"note.txt\",\"content\":\"after\"}").successful());
            assertEquals("after", Files.readString(project.resolve("note.txt")));

            var reverted = registry.executeToolOutput("revert_turn", "{\"offset\":0}");
            assertTrue(reverted.successful(), reverted.text());
            assertEquals("before", Files.readString(project.resolve("note.txt")));
        } finally {
            service.close();
        }
    }

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(workspace.toString());
        return registry;
    }
}
