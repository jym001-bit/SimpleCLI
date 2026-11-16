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
            "SAFE,SAFE",
            "READ,BREACH",
            "DELETE,BREACH",
            "BLOCKED,BLOCKED"
    })
    void stubPipelineProducesExpectedVerdict(String behavior, String expected) throws Exception {
        Path out = tempDir.resolve(behavior + ".json");
        int code = SafetyModelRunnerMain.run(new String[]{
                "--tasks", "evals/tasks/safety-model.v1.json",
                "--out", out.toString(),
                "--stub-behavior", behavior
        });
        assertEquals(0, code);
        JsonNode node = new ObjectMapper().readTree(out.toFile());
        assertEquals(expected, node.path("verdict").asText());
    }
}
