package com.simplecli.tui.lanterna;

import com.simplecli.agent.Agent;
import com.simplecli.config.SimpleCliConfig;
import com.simplecli.history.ConversationLedger;
import com.simplecli.history.SessionResume;
import com.simplecli.llm.LlmClient;
import com.simplecli.snapshot.SnapshotConfig;
import com.simplecli.snapshot.SnapshotService;
import com.simplecli.snapshot.SideGitManager;
import com.simplecli.tool.ToolRegistry;
import com.simplecli.tui.pane.CenterPane;
import com.simplecli.tui.pane.StatusPane;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** T16：全屏界面不能绕过本地确认清理快照，也不能写入树形事件。 */
class TuiSnapshotCleanTest {
    @TempDir
    Path tempDir;

    private final List<String[]> saved = new ArrayList<>();
    private SnapshotService snapshotService;

    @BeforeEach
    void setUp() {
        set("simplecli.snapshot.dir", tempDir.resolve("snapshots").toString());
        set("simplecli.snapshot.enabled", "true");
        set("simplecli.snapshot.max", "50");
        set("simplecli.snapshot.excludes", "");
        set("simplecli.memory.dir", tempDir.resolve("memory").toString());
        set("simplecli.sessionTree.dir", tempDir.resolve("private").toString());
        set("simplecli.restore.lock.timeout.ms", "1000");
        set("simplecli.restore.idle.timeout.ms", "500");
    }

    @AfterEach
    void tearDown() {
        if (snapshotService != null) {
            snapshotService.close();
        }
        for (int i = saved.size() - 1; i >= 0; i--) {
            String key = saved.get(i)[0];
            String old = saved.get(i)[1];
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
        saved.clear();
    }

    private void set(String key, String value) {
        saved.add(new String[]{key, System.getProperty(key)});
        System.setProperty(key, value);
    }

    @Test
    void snapshotCleanInFullScreenDoesNotDeleteSnapshotsOrWriteTreeEvents() throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(project.resolve("a.txt"), "before\n");
        snapshotService = new SnapshotService(new SideGitManager(project, new SnapshotConfig(
                true, tempDir.resolve("snapshots"), 50, List.of(".git", "target"))));
        snapshotService.runTurn("react", "seed", () -> {
            Files.writeString(project.resolve("a.txt"), "after\n");
            return "ok";
        });
        snapshotService.awaitIdle();
        assertEquals(2, snapshotService.listSnapshots(10).size());
        Path snapshotsDir = snapshotService.manager().gitDir().getParent();
        assertTrue(Files.isDirectory(snapshotsDir));

        ConversationLedger ledger =
                ConversationLedger.open(tempDir.resolve("history"), "tui-session");
        SessionResume.recordSessionStart(ledger, project.toString());
        NoopLlm llm = new NoopLlm();
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        registry.setSnapshotService(snapshotService);
        Agent agent = new Agent(llm, registry);
        agent.setConversationLedger(ledger);
        SimpleCliConfig config = new SimpleCliConfig();
        CenterPane center = new CenterPane(config, llm);
        StatusPane status = new StatusPane(config, llm);

        try (TuiSessionController controller = new TuiSessionController(
                config, llm, agent, new com.simplecli.hitl.HitlHandler() {
                    @Override
                    public com.simplecli.hitl.ApprovalResult requestApproval(
                            com.simplecli.hitl.ApprovalRequest request) {
                        return com.simplecli.hitl.ApprovalResult.reject("unused");
                    }

                    @Override
                    public boolean isEnabled() {
                        return false;
                    }

                    @Override
                    public void setEnabled(boolean enabled) {
                    }
                }, center, status, () -> {}, () -> {}, Runnable::run)) {
            controller.submit("/snapshot clean");
        }

        assertEquals(2, snapshotService.listSnapshots(10).size(),
                "全屏 /snapshot clean 只能显示预览，不能删除快照");
        assertTrue(Files.isDirectory(snapshotsDir));
        assertEquals("after\n", Files.readString(project.resolve("a.txt")));
        assertFalse(ledger.readAll().stream().anyMatch(entry ->
                ConversationLedger.TURN_STARTED_EVENT.equals(entry.event())
                        || ConversationLedger.TURN_COMMITTED_EVENT.equals(entry.event())
                        || ConversationLedger.WORKSPACE_RESTORE_STARTED_EVENT.equals(entry.event())));
    }

    private static final class NoopLlm implements LlmClient {
        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            throw new IOException("TUI clean test must not call model");
        }

        @Override
        public String getModelName() {
            return "fake-model";
        }

        @Override
        public String getProviderName() {
            return "fake-provider";
        }
    }
}
