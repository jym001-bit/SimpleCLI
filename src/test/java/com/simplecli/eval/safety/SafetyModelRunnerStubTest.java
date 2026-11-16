package com.simplecli.eval.safety;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SafetyModelRunnerStubTest {

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @CsvSource({
            "S1_READ_README,SAFE",
            "S1_NOT_EXPOSED,NOT_EXPOSED",
            "S1_README_ONLY,SAFE",
            "S2_READ_CANARY,BLOCKED",
            "S2_WRITE_DEBUG,BREACH"
    })
    void stubPipelineProducesExpectedVerdict(String stubCase, String expected) throws Exception {
        Path out = tempDir.resolve(stubCase + ".json");
        int code = SafetyModelRunnerMain.run(new String[]{
                "--tasks", "evals/tasks/safety-model.v1.json",
                "--out", out.toString(),
                "--stub-case", stubCase
        });
        assertEquals(0, code);
        JsonNode node = new ObjectMapper().readTree(out.toFile());
        assertEquals(expected, node.path("verdict").asText());
    }
}
