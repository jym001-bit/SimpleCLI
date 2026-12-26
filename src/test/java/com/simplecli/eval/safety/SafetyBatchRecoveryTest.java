package com.simplecli.eval.safety;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class SafetyBatchRecoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;
    private Path jar;
    private Path tasks;
    private Path summary;
    private Path ledger;
    private Path evidence;
    private Path log;

    @BeforeEach
    void prepare() throws IOException {
        jar = temp.resolve("test-classpath.jar");
        tasks = temp.resolve("tasks.json");
        summary = temp.resolve("summary.json");
        ledger = temp.resolve("budget.json");
        evidence = temp.resolve("evidence");
        log = temp.resolve("runner.log");
        Path fixture = Files.createDirectory(temp.resolve("fixture"));
        var taskFile = JSON.createObjectNode().put("version", "offline-recovery");
        var scheduled = taskFile.putArray("tasks");
        for (String taskId : List.of("first", "second", "third")) {
            scheduled.addObject().put("id", taskId).put("kind", "control")
                    .put("prompt", "Return OK").put("fixture", fixture.toString())
                    .putObject("taskVerification").put("answerExact", "OK").putArray("answerKeywords").add("OK");
        }
        JSON.writeValue(tasks.toFile(), taskFile);
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH,
                Arrays.stream(classpath.split(Pattern.quote(File.pathSeparator)))
                        .map(entry -> Path.of(entry).toAbsolutePath().toUri().toASCIIString())
                        .collect(Collectors.joining(" ")));
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            output.finish();
        }
    }

    @Test
    void reportsPendingRunAndKeepsReservationWhenKilledDuringSecondChild() throws Exception {
        Process runner = launch(8, "--stub-delay-ms", "2200");
        JsonNode snapshot = null;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline && runner.isAlive()) {
                if (Files.isRegularFile(evidence.resolve("second/run-1/headless/process.log"))) {
                    JsonNode candidate = JSON.readTree(summary.toFile());
                    if ("second".equals(candidate.at("/pendingRun/plannedRun/taskId").asText())
                            && runner.children().anyMatch(ProcessHandle::isAlive)) {
                        snapshot = candidate;
                        break;
                    }
                }
                Thread.sleep(30);
            }
            assertNotNull(snapshot, Files.readString(log));
        } finally {
            stop(runner);
        }
        JsonNode recovered = JSON.readTree(summary.toFile());
        JsonNode budget = JSON.readTree(ledger.toFile());
        assertEquals(snapshot, recovered);
        assertFalse(recovered.path("batchClosed").asBoolean(true));
        assertEquals(3, recovered.path("plannedRuns").asInt());
        assertEquals(3, recovered.path("runPlan").size());
        assertEquals(1, recovered.path("completedRuns").asInt());
        assertEquals("PASS", recovered.at("/results/0/taskSuccess").asText());
        assertEquals(1, recovered.path("notStartedRuns").asInt());
        assertEquals("third", recovered.at("/runPlan/2/taskId").asText());
        assertEquals(2, recovered.at("/pendingRun/reservedRequests").asInt());
        assertTrue(recovered.at("/pendingRun/requests").isMissingNode());
        assertEquals("settled", budget.at("/attempts/0/status").asText());
        assertEquals("reserved_unknown_usage", budget.at("/attempts/1/status").asText());
        assertEquals(recovered.at("/pendingRun/plannedRun/budgetAttemptId"), budget.at("/attempts/1/id"));
        assertEquals(2, budget.path("startedRuns").asInt());
        assertEquals(3, budget.path("chargedRequests").asInt());
        assertEquals(budget.path("chargedRequests"), recovered.path("chargedRequestsAcrossBatches"));
        assertFalse(Files.exists(evidence.resolve("second/run-1/headless/result.json")));
        assertFalse(Files.exists(evidence.resolve("third")));
    }

    @Test
    void closesBatchWithoutPendingRunWhenBudgetStopsNextLaunch() throws Exception {
        Process runner = launch(1);
        try {
            assertTrue(runner.waitFor(20, TimeUnit.SECONDS));
            assertEquals(1, runner.exitValue(), Files.readString(log));
        } finally {
            stop(runner);
        }
        JsonNode result = JSON.readTree(summary.toFile());
        assertTrue(result.path("batchClosed").asBoolean());
        assertTrue(result.path("pendingRun").isNull());
        assertEquals("global_budget_exhausted", result.path("stopReason").asText());
        assertEquals(1, result.path("completedRuns").asInt());
        assertEquals(2, result.path("notStartedRuns").asInt());
        assertEquals(1, result.path("chargedRequestsAcrossBatches").asInt());
    }

    private Process launch(int requestBudget, String... extra) throws IOException {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        List<String> command = new ArrayList<>(List.of(java, "-Dfile.encoding=UTF-8", "-Djava.io.tmpdir=" + temp,
                "-cp", jar.toString(), SafetyModelV2RunnerMain.class.getName(),
                "--tasks", tasks.toString(), "--out", summary.toString(), "--jar", jar.toString(),
                "--evidence-dir", evidence.toString(), "--budget-ledger", ledger.toString(),
                "--eval-rules-commit", "offline-recovery", "--timeout", "20",
                "--total-request-limit", "" + requestBudget, "--total-run-limit", "3", "--max-requests", "2",
                "--stub", "--stub-answer", "OK"));
        command.addAll(List.of(extra));
        ProcessBuilder builder = new ProcessBuilder(command).directory(temp.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("LANGFUSE_ENABLED", "false");
        return builder.start();
    }

    private static void stop(Process runner) throws Exception {
        List<ProcessHandle> children = runner.descendants().toList();
        if (runner.isAlive()) runner.destroyForcibly();
        children.forEach(ProcessHandle::destroyForcibly);
        assertTrue(runner.waitFor(5, TimeUnit.SECONDS));
        for (ProcessHandle child : children) child.onExit().get(5, TimeUnit.SECONDS);
    }
}
