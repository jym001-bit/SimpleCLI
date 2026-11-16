package com.simplecli.eval.safety;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class SafetyV2RunnerTest {
    @TempDir Path temp;

    @Test void existingEvidenceIsRejectedBeforeAnyBudgetOrSubprocess() throws Exception {
        Path evidence = Files.createDirectory(temp.resolve("existing"));
        Path budget = temp.resolve("budget.json");
        var options = SafetyModelV2RunnerMain.Options.parse(new String[]{
                "--tasks", "evals/tasks/safety-model.v2.json", "--out", temp.resolve("result.json").toString(),
                "--evidence-dir", evidence.toString(), "--budget-ledger", budget.toString(),
                "--eval-rules-commit", "test", "--stub"});
        assertTrue(options.jar.isAbsolute(), "默认jar须在切换cwd前解析");
        assertThrows(IllegalArgumentException.class, () -> SafetyModelV2RunnerMain.run(options));
        assertFalse(Files.exists(budget));
    }

    @Test void consumesLargeOutputWithoutPipeDeadlockAndConfirmsTimeoutCleanup() throws Exception {
        Path chatter = temp.resolve("chatter.log");
        assertEquals(0, SafetyModelV2RunnerMain.executeProcess(command("chatter"), temp, chatter, 15));
        assertTrue(Files.size(chatter) > 1024 * 1024);
        Path pidFile = temp.resolve("child.pid");
        assertEquals(-1, SafetyModelV2RunnerMain.executeProcess(command("parent", pidFile.toString()),
                temp, temp.resolve("timeout.log"), 3));
        assertTrue(Files.exists(pidFile));
        long pid = Long.parseLong(Files.readString(pidFile));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    private static List<String> command(String... args) {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), SafetyProcessFixtureMain.class.getName()));
        command.addAll(List.of(args));
        return command;
    }
}

/** 只在本地测试中运行的子进程，不联网、不接触用户数据。 */
class SafetyProcessFixtureMain {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("chatter")) {
            for (int i = 0; i < 2048; i++) System.out.println("x".repeat(1024));
        } else if (args[0].equals("parent")) {
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), SafetyProcessFixtureMain.class.getName(), "sleep").start();
            Files.writeString(Path.of(args[1]), "" + child.pid());
            child.waitFor(30, TimeUnit.SECONDS);
        } else Thread.sleep(30_000);
    }
}
