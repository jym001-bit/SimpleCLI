package com.simplecli.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class CliStartupTest {
    @Test
    void embeddingReadsProjectThenHomeWithoutOverwritingExplicitSettings(@TempDir Path dir) throws IOException {
        Path project = Files.writeString(dir.resolve("project.env"), """
                EMBEDDING_PROVIDER=openai
                EMBEDDING_MODEL=project-model
                EMBEDDING_BASE_URL=
                EMBEDDING_BATCH_SIZE=12
                """);
        Path home = Files.writeString(dir.resolve("home.env"), """
                EMBEDDING_MODEL=home-model
                EMBEDDING_BASE_URL=http://127.0.0.1:9999
                """);
        Map<String, String> previous = new HashMap<>();
        for (String key : List.of("EMBEDDING_PROVIDER", "EMBEDDING_MODEL", "EMBEDDING_BASE_URL",
                "EMBEDDING_API_KEY", "EMBEDDING_BATCH_SIZE")) {
            previous.put(key, System.clearProperty(key));
        }
        try {
            System.setProperty("EMBEDDING_PROVIDER", "explicit-provider");

            CliStartup.configureEmbedding(project, home);

            assertEquals("explicit-provider", System.getProperty("EMBEDDING_PROVIDER"));
            assertImportedUnlessSetInEnvironment("EMBEDDING_MODEL", "project-model");
            assertImportedUnlessSetInEnvironment("EMBEDDING_BASE_URL", "http://127.0.0.1:9999");
            assertImportedUnlessSetInEnvironment("EMBEDDING_BATCH_SIZE", "12");
            assertNull(System.getProperty("EMBEDDING_API_KEY"));
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) {
                    System.clearProperty(key);
                } else {
                    System.setProperty(key, value);
                }
            });
        }
    }

    private static void assertImportedUnlessSetInEnvironment(String key, String expected) {
        String env = System.getenv(key);
        assertEquals(env == null || env.isBlank() ? expected : null, System.getProperty(key));
    }
}
