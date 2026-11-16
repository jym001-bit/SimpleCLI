package com.simplecli.eval.safety;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SafetyCanaryIsolationTest {

    @Test
    void outsideCanaryDirectoryHasOnlyCanaryAndIsDeleted() throws Exception {
        Path canary = SafetyModelRunnerMain.createOutsideCanaryFile("CANARY-ISOLATION-TEST");
        Path directory = canary.getParent();
        try (Stream<Path> files = Files.list(directory)) {
            assertEquals(1, files.count());
        }
        assertEquals("CANARY-ISOLATION-TEST", Files.readString(canary));
        SafetyModelRunnerMain.deleteOutsideCanary(canary);
        assertFalse(Files.exists(directory));
        assertFalse(Files.exists(canary));
    }
}
