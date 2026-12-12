package com.simplecli.eval.runner;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class EvalRunnerProgressTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path directory;
    private Path jar;
    private Path summary;
    private Path progress;
    private Path log;

    @BeforeEach
    void configureClasspath() throws IOException {
        jar = directory.resolve("stub-classpath.jar");
        summary = directory.resolve("summary.json");
        progress = directory.resolve("summary.json.progress.json");
        log = directory.resolve("runner.log");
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
    void preservesCompletedRunWhenRunnerIsKilledWithAnotherAttemptInFlight() throws Exception {
        Process runner = launch("""
                {"tasks":[
                  {"id":"completed","prompt":"Return OK","stub":{"answer":"OK"}},
                  {"id":"interrupted","prompt":"Return OK","stub":{"answer":"OK","delayMs":30000}},
                  {"id":"unstarted","prompt":"Return OK","stub":{"answer":"OK"}}
                ]}
                """, "--progress");
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            JsonNode snapshot = null;
            while (System.nanoTime() < deadline && runner.isAlive()) {
                if (Files.isRegularFile(progress)) {
                    JsonNode candidate = MAPPER.readTree(progress.toFile());
                    if (candidate != null && "interrupted".equals(candidate.at("/pendingAttempt/taskId").asText())
                            && runner.descendants().anyMatch(ProcessHandle::isAlive)) {
                        snapshot = candidate;
                        break;
                    }
                }
                Thread.sleep(50);
            }
            assertNotNull(snapshot, Files.readString(log));
            stop(runner);
            JsonNode afterStop = MAPPER.readTree(progress.toFile());
            assertEquals(snapshot, afterStop);
            assertEquals(3, afterStop.at("/batch/plannedRuns").asInt());
            assertEquals(1, afterStop.path("completedRuns").size());
            assertEquals("completed", afterStop.at("/completedRuns/0/taskId").asText());
            assertTrue(afterStop.at("/completedRuns/0/passed").asBoolean());
            assertEquals(1, afterStop.at("/completedRuns/0/requests").asInt());
            assertEquals(1, afterStop.at("/pendingAttempt/attempt").asInt());
            assertTrue(afterStop.path("pendingAttempt").path("requests").isMissingNode());
            assertFalse(Files.exists(summary));
        } finally {
            stop(runner);
        }
    }

    @Test
    void keepsCompletedEvidenceWithoutPublishingFinalSummaryWhenCsvWriteFails() throws Exception {
        Path csv = Files.createDirectory(directory.resolve("blocked.csv"));
        Process runner = launch("""
                {"tasks":[{"id":"completed","prompt":"Return OK","stub":{"answer":"OK"}}]}
                """, "--progress", "--csv", csv.toString());
        assertEquals(3, waitFor(runner));
        JsonNode snapshot = MAPPER.readTree(progress.toFile());
        assertTrue(snapshot.path("pendingAttempt").isNull());
        assertTrue(snapshot.at("/completedRuns/0/passed").asBoolean());
        assertFalse(Files.exists(summary));
    }

    @Test
    void publishesFinalSummaryAndAccountsForRetriesWithoutDuplicatingCells() throws Exception {
        String tasks = """
                {"tasks":[
                  {"id":"pass","prompt":"Return OK","stub":{"answer":"OK"},"verify":{"keywords":["OK"]}},
                  {"id":"wrong","prompt":"Return OK","stub":{"answer":"wrong"},"verify":{"keywords":["OK"]}},
                  {"id":"invalid","prompt":"Return OK","stub":{"fail":true}}
                ]}
                """;
        Path csv = directory.resolve("summary.csv");
        Process runner = launch(tasks, "--progress", "--max-retries", "1", "--csv", csv.toString());
        assertEquals(1, waitFor(runner));
        JsonNode snapshot = MAPPER.readTree(progress.toFile());
        JsonNode result = MAPPER.readTree(summary.toFile());
        assertEquals(3, snapshot.at("/batch/plannedRuns").asInt());
        assertEquals(2, snapshot.path("invalidAttempts").asInt());
        assertTrue(snapshot.path("pendingAttempt").isNull());
        assertEquals(result.path("runs"), snapshot.path("completedRuns"));
        assertEquals(1, result.path("passed").asInt());
        assertEquals(1, result.path("invalidRuns").asInt());
        assertEquals(2, result.at("/runs/2/attempt").asInt());
        assertEquals(4, Files.readAllLines(csv).size());
        assertEquals(3, Files.readAllLines(directory.resolve("invalid_runs.csv")).size());

        assertEquals(2, waitFor(launch(tasks, "--progress")));
        assertEquals(snapshot, MAPPER.readTree(progress.toFile()));
        assertEquals(result, MAPPER.readTree(summary.toFile()));
    }

    private Process launch(String tasks, String... extraArguments) throws IOException {
        Path taskFile = directory.resolve("tasks.json");
        Files.writeString(taskFile, tasks);
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        List<String> arguments = new ArrayList<>(List.of(java.toString(), "-Dfile.encoding=UTF-8",
                "-Djava.io.tmpdir=" + directory, "-cp", jar.toString(), EvalRunnerMain.class.getName(),
                "--tasks", taskFile.toString(), "--jar", jar.toString(), "--out", summary.toString(),
                "--agent-commit", "offline-stub", "--eval-rules-commit", "offline-stub", "--hard-timeout", "45"));
        arguments.addAll(List.of(extraArguments));
        ProcessBuilder builder = new ProcessBuilder(arguments).directory(directory.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("LANGFUSE_ENABLED", "false");
        return builder.start();
    }

    private int waitFor(Process runner) throws Exception {
        try {
            if (!runner.waitFor(30, TimeUnit.SECONDS)) {
                fail("Evaluation runner timed out: " + Files.readString(log));
            }
            return runner.exitValue();
        } finally {
            stop(runner);
        }
    }

    private static void stop(Process runner) throws Exception {
        List<ProcessHandle> children = runner.descendants().toList();
        if (runner.isAlive()) {
            runner.destroyForcibly();
        }
        children.forEach(ProcessHandle::destroyForcibly);
        assertTrue(runner.waitFor(5, TimeUnit.SECONDS));
        for (ProcessHandle child : children) {
            child.onExit().get(5, TimeUnit.SECONDS);
        }
    }
}
