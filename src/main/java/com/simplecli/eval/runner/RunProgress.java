package com.simplecli.eval.runner;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

final class RunProgress {
    private final ObjectMapper mapper;
    private final Path path;
    private final Batch batch;

    private RunProgress(ObjectMapper mapper, Path path, Batch batch) {
        this.mapper = mapper;
        this.path = path;
        this.batch = batch;
    }

    static RunProgress open(ObjectMapper mapper, Path out, Path csv, Path invalidCsv, Batch batch) throws IOException {
        Path path = out.resolveSibling(out.getFileName() + ".progress.json");
        if (Files.exists(out, LinkOption.NOFOLLOW_LINKS) || Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("--progress requires a new --out path: " + out);
        }
        if (out.equals(csv) || out.equals(invalidCsv) || path.equals(csv) || path.equals(invalidCsv)
                || invalidCsv.equals(csv)) {
            throw new IllegalArgumentException("Progress, summary, results CSV and invalid attempts CSV must be distinct");
        }
        Files.createDirectories(path.getParent());
        Files.createFile(path);
        RunProgress progress = new RunProgress(mapper, path, batch);
        progress.save(0, null, List.of());
        return progress;
    }

    void save(int invalidAttempts, PendingAttempt pendingAttempt, List<RunResult> completedRuns) throws IOException {
        writeAtomically(mapper, path, new Snapshot(1, batch, invalidAttempts, pendingAttempt, completedRuns));
    }

    void finish(Path out, RunSummary summary) throws IOException {
        writeAtomically(mapper, out, summary);
    }

    private static void writeAtomically(ObjectMapper mapper, Path destination, Object value) throws IOException {
        Path temporary = Files.createTempFile(destination.getParent(), ".eval-", ".tmp");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), value);
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    record Batch(String tasksFile, String jar, String agentCommit, String evalRulesCommit, String startedAt,
                 int plannedRuns) {
    }

    record PendingAttempt(String taskId, String mode, int run, int attempt) {
    }

    private record Snapshot(int schemaVersion, Batch batch, int invalidAttempts, PendingAttempt pendingAttempt,
                            List<RunResult> completedRuns) {
    }
}
