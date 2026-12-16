package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockTokenCounterTest {

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @Test
    void converseInputScalesDeterministicallyWithPromptSystemAndTools() throws Exception {
        ObjectNode shortReq = (ObjectNode) objectMapper.readTree("""
                {
                  "input": {
                    "converse": {
                      "messages": [{"role": "user", "content": [{"text": "hello"}]}]
                    }
                  }
                }
                """);
        ObjectNode longReq = (ObjectNode) objectMapper.readTree("""
                {
                  "input": {
                    "converse": {
                      "messages": [{"role": "user", "content": [{"text": "hello world this is a significantly longer prompt for token counting"}]}],
                      "system": [{"text": "You are a concise assistant."}],
                      "toolConfig": {
                        "tools": [
                          {
                            "toolSpec": {
                              "name": "get_weather",
                              "description": "Look up current weather by city.",
                              "inputSchema": {"json": {"type": "object", "properties": {"city": {"type": "string"}}}}
                            }
                          }
                        ]
                      }
                    }
                  }
                }
                """);

        int shortCount = BedrockTokenCounter.countTokens(shortReq, objectMapper);
        int shortCountRepeat = BedrockTokenCounter.countTokens(shortReq, objectMapper);
        int longCount = BedrockTokenCounter.countTokens(longReq, objectMapper);

        assertTrue(shortCount > 0);
        assertEquals(shortCount, shortCountRepeat);
        assertTrue(longCount > shortCount);
    }

    @Test
    void invokeModelInputCountsJsonAndOpaquePayloads() throws Exception {
        String anthropicJson = "{\"anthropic_version\":\"bedrock-2023-05-31\",\"messages\":[{\"role\":\"user\",\"content\":\"Count these tokens please.\"}]}";
        String encodedJson = Base64.getEncoder().encodeToString(anthropicJson.getBytes(StandardCharsets.UTF_8));
        ObjectNode jsonReq = (ObjectNode) objectMapper.readTree(
                "{\"input\":{\"invokeModel\":{\"body\":\"" + encodedJson + "\"}}}");

        String rawText = "plain non-json payload with several words to count";
        String encodedRaw = Base64.getEncoder().encodeToString(rawText.getBytes(StandardCharsets.UTF_8));
        ObjectNode rawReq = (ObjectNode) objectMapper.readTree(
                "{\"input\":{\"invokeModel\":{\"body\":\"" + encodedRaw + "\"}}}");

        assertTrue(BedrockTokenCounter.countTokens(jsonReq, objectMapper) > 0);
        assertTrue(BedrockTokenCounter.countTokens(rawReq, objectMapper) > 0);
    }

    @Test
    void rejectsMissingEmptyOrConflictingInputs() throws Exception {
        String encoded = Base64.getEncoder().encodeToString("{\"prompt\":\"hi\"}".getBytes(StandardCharsets.UTF_8));
        for (String payload : new String[] {
                "{}",
                "{\"input\":{}}",
                "{\"input\":{\"converse\":{\"messages\":[]}}}",
                "{\"input\":{\"invokeModel\":{\"body\":\"\"}}}",
                "{\"input\":{\"invokeModel\":{\"body\":\"%%%not-base64%%%\"}}}",
                "{\"input\":{\"converse\":{\"messages\":[{\"role\":\"user\",\"content\":[{\"text\":\"hi\"}]}]},"
                        + "\"invokeModel\":{\"body\":\"" + encoded + "\"}}}"
        }) {
            ObjectNode req = (ObjectNode) objectMapper.readTree(payload);
            AwsException ex = assertThrows(AwsException.class,
                    () -> BedrockTokenCounter.countTokens(req, objectMapper));
            assertEquals("ValidationException", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }
    }
}
