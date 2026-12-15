package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiMockConfigLoaderTest {

    private static final String CONFIG = """
            {
              "comprehend": {
                "I love this": { "DetectSentiment": { "Sentiment": "POSITIVE" } }
              }
            }
            """;

    @TempDir
    Path tempDir;

    private AiMockConfigLoader loader(String content) throws IOException {
        Path file = tempDir.resolve("ai-mock-config.json");
        Files.writeString(file, content);
        return new AiMockConfigLoader(Optional.of(file.toString()), JacksonConfig.jsonMapper());
    }

    @Test
    void resolvesMatchingEntry() throws IOException {
        AiMockConfigLoader loader = loader(CONFIG);
        Optional<JsonNode> result = loader.lookup("comprehend", "I love this", "DetectSentiment");
        assertTrue(result.isPresent());
        assertEquals("POSITIVE", result.get().path("Sentiment").asString());
    }

    @Test
    void fallsBackWhenServiceKeyUnmatched() throws IOException {
        AiMockConfigLoader loader = loader(CONFIG);
        assertTrue(loader.lookup("rekognition", "I love this", "DetectSentiment").isEmpty());
    }

    @Test
    void fallsBackWhenLookupKeyUnmatched() throws IOException {
        AiMockConfigLoader loader = loader(CONFIG);
        assertTrue(loader.lookup("comprehend", "I hate this", "DetectSentiment").isEmpty());
    }

    @Test
    void fallsBackWhenActionUnmatched() throws IOException {
        AiMockConfigLoader loader = loader(CONFIG);
        assertTrue(loader.lookup("comprehend", "I love this", "DetectKeyPhrases").isEmpty());
    }

    @Test
    void fallsBackWhenLookupKeyIsNull() throws IOException {
        // Bytes-backed images/documents have no natural lookup key.
        AiMockConfigLoader loader = loader(CONFIG);
        assertTrue(loader.lookup("comprehend", null, "DetectSentiment").isEmpty());
    }

    @Test
    void fallsBackWhenNoConfigConfigured() {
        AiMockConfigLoader loader = new AiMockConfigLoader(Optional.empty(), JacksonConfig.jsonMapper());
        assertTrue(loader.lookup("comprehend", "I love this", "DetectSentiment").isEmpty());
    }

    @Test
    void fallsBackWhenFileMissing() {
        AiMockConfigLoader loader = new AiMockConfigLoader(
                Optional.of(tempDir.resolve("absent.json").toString()), JacksonConfig.jsonMapper());
        assertTrue(loader.lookup("comprehend", "I love this", "DetectSentiment").isEmpty());
    }

    @Test
    void fallsBackWhenConfiguredPathIsUnparseable() {
        // An embedded NUL byte makes Path.of() throw InvalidPathException, an unchecked
        // exception that a plain "catch (IOException)" does not cover.
        AiMockConfigLoader loader = new AiMockConfigLoader(Optional.of("bad\0path.json"), JacksonConfig.jsonMapper());
        assertTrue(loader.lookup("comprehend", "I love this", "DetectSentiment").isEmpty());
    }

    @Test
    void fallsBackWhenFileIsNotAJsonObject() throws IOException {
        AiMockConfigLoader loader = loader("[1, 2, 3]");
        assertTrue(loader.lookup("comprehend", "I love this", "DetectSentiment").isEmpty());
    }

    @Test
    void fallsBackWhenFileIsMalformedJson() throws IOException {
        AiMockConfigLoader loader = loader("{not valid json");
        assertTrue(loader.lookup("comprehend", "I love this", "DetectSentiment").isEmpty());
    }

    @Test
    void treatsBlankConfiguredPathAsUnconfigured() {
        AiMockConfigLoader loader = new AiMockConfigLoader(Optional.of("  "), JacksonConfig.jsonMapper());
        assertTrue(loader.lookup("comprehend", "I love this", "DetectSentiment").isEmpty());
    }

    @Test
    void reloadsFileWhenModified() throws IOException {
        Path file = tempDir.resolve("ai-mock-config.json");
        Files.writeString(file, CONFIG);
        Files.setLastModifiedTime(file, FileTime.from(Instant.EPOCH));
        AiMockConfigLoader loader = new AiMockConfigLoader(Optional.of(file.toString()), JacksonConfig.jsonMapper());
        assertTrue(loader.lookup("comprehend", "I love this", "DetectSentiment").isPresent());
        assertFalse(loader.lookup("comprehend", "I hate this", "DetectSentiment").isPresent());

        Files.writeString(file, CONFIG.replace("I love this", "I hate this"));
        assertTrue(loader.lookup("comprehend", "I hate this", "DetectSentiment").isPresent());
        assertFalse(loader.lookup("comprehend", "I love this", "DetectSentiment").isPresent());
    }
}
