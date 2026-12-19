package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConverseToolValidatorTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String USER_HI = "{\"role\":\"user\",\"content\":[{\"text\":\"hi\"}]}";
    private static final String TOOL_SCHEMA = "\"inputSchema\":{\"json\":{\"type\":\"object\"}}";
    private static final String MALFORMED_REQUEST = "The provided request is not valid";

    @Test
    void emptyToolList_isRefused() {
        assertRefused("{\"tools\":[]}", "[" + USER_HI + "]",
                "The provided request is not valid");
    }

    @Test
    void duplicateToolName_isRefusedAtTheFirstDefinition() {
        String tools = "{\"tools\":["
                + tool("a") + "," + tool("a")
                + "]}";
        assertRefused(tools, "[" + USER_HI + "]",
                "The tool a is already defined at toolConfig.tools.1.");
    }

    @Test
    void toolNameOutsideThePattern_isRefused() {
        assertRefused("{\"tools\":[" + tool("bad name!") + "]}", "[" + USER_HI + "]",
                "1 validation error detected: Value 'bad name!' at 'toolConfig.tools.1.member.toolSpec.name'"
                        + " failed to satisfy constraint: Member must satisfy regular expression pattern:"
                        + " [a-zA-Z0-9_-]+");
    }

    @Test
    void toolNameOf65Characters_isRefused() {
        String name = "a".repeat(65);
        assertRefused("{\"tools\":[" + tool(name) + "]}", "[" + USER_HI + "]",
                "1 validation error detected: Value '" + name + "' at 'toolConfig.tools.1.member.toolSpec.name'"
                        + " failed to satisfy constraint: Member must have length less than or equal to 64");
    }

    @Test
    void toolNameOf64Characters_isAccepted() {
        String name = "a".repeat(64);
        assertAccepted("{\"tools\":[" + tool(name) + "]}", "[" + USER_HI + "]");
    }

    @Test
    void toolSpecNameAsObject_isRefusedAsMalformed() {
        String tools = "{\"tools\":[{\"toolSpec\":{\"name\":{},\"inputSchema\":{\"json\":{\"type\":\"object\"}}}}]}";
        assertRefused(tools, "[" + USER_HI + "]", MALFORMED_REQUEST);
    }

    @Test
    void toolUseIdAsArray_isRefusedAsMalformed() {
        String messages = "["
                + USER_HI + ","
                + "{\"role\":\"assistant\",\"content\":[{\"toolUse\":{\"toolUseId\":[\"tooluse_a1\"],"
                + "\"name\":\"get_weather\",\"input\":{}}}]},"
                + toolResults("tooluse_a1")
                + "]";
        assertRefused("{\"tools\":[" + tool("get_weather") + "]}", messages, MALFORMED_REQUEST);
    }

    @Test
    void toolChoiceToolWithoutName_isRefusedAsMalformed() {
        assertRefused("{\"tools\":[" + tool("get_weather") + "],\"toolChoice\":{\"tool\":{}}}",
                "[" + USER_HI + "]", MALFORMED_REQUEST);
    }

    @Test
    void toolChoiceToolNameAsArray_isRefusedAsMalformed() {
        assertRefused("{\"tools\":[" + tool("get_weather") + "],\"toolChoice\":{\"tool\":{\"name\":[\"get_weather\"]}}}",
                "[" + USER_HI + "]", MALFORMED_REQUEST);
    }

    @Test
    void toolChoiceNamingNoTool_isRefused() {
        assertRefused("{\"tools\":[" + tool("get_weather") + "],\"toolChoice\":{\"tool\":{\"name\":\"missing\"}}}",
                "[" + USER_HI + "]",
                "The tool missing at toolConfig.toolChoice.name is not defined in tools.");
    }

    @Test
    void toolChoiceAnyAndAuto_areAccepted() {
        String tools = "{\"tools\":[" + tool("get_weather") + "]";
        assertAccepted(tools + ",\"toolChoice\":{\"any\":{}}}", "[" + USER_HI + "]");
        assertAccepted(tools + ",\"toolChoice\":{\"auto\":{}}}", "[" + USER_HI + "]");
    }

    @Test
    void toolUseHistoryWithoutToolConfig_isRefused() {
        assertRefused(null, "["
                        + USER_HI + ","
                        + "{\"role\":\"assistant\",\"content\":[{\"toolUse\":{\"toolUseId\":\"tooluse_a1\","
                        + "\"name\":\"get_weather\",\"input\":{}}}]}"
                        + "]",
                "The toolConfig field must be defined when using toolUse and toolResult content blocks.");
    }

    @Test
    void toolResultWithIdNotInThePreviousTurn_isRefused() {
        String messages = "["
                + USER_HI + ","
                + assistantToolUses("tooluse_a1") + ","
                + toolResults("tooluse_zz")
                + "]";
        assertRefused("{\"tools\":[" + tool("get_weather") + "]}", messages,
                "Expected toolResult blocks at messages.2.content for the following Ids: tooluse_a1,"
                        + " but found: tooluse_zz");
    }

    @Test
    void twoToolUsesAndOneToolResult_isRefusedForTheMissingId() {
        String messages = "["
                + USER_HI + ","
                + assistantToolUses("tooluse_a1", "tooluse_a2") + ","
                + toolResults("tooluse_a1")
                + "]";
        assertRefused("{\"tools\":[" + tool("get_weather") + "]}", messages,
                "Expected toolResult blocks at messages.2.content for the following Ids: tooluse_a2");
    }

    @Test
    void matchingToolHistory_isAccepted() {
        String messages = "["
                + USER_HI + ","
                + assistantToolUses("tooluse_a1", "tooluse_a2") + ","
                + toolResults("tooluse_a2", "tooluse_a1") + ","
                + "{\"role\":\"assistant\",\"content\":[{\"text\":\"done\"}]}"
                + "]";
        assertAccepted("{\"tools\":[" + tool("get_weather") + "]}", messages);
    }

    @Test
    void cachePointEntryIsSkippedWhenCheckingTools() {
        assertAccepted("{\"tools\":[{\"cachePoint\":{\"type\":\"default\"}}," + tool("get_weather") + "]}",
                "[" + USER_HI + "]");
    }

    private static String tool(String name) {
        return "{\"toolSpec\":{\"name\":\"" + name + "\"," + TOOL_SCHEMA + "}}";
    }

    private static String assistantToolUses(String... ids) {
        StringBuilder content = new StringBuilder();
        for (String id : ids) {
            if (!content.isEmpty()) {
                content.append(',');
            }
            content.append("{\"toolUse\":{\"toolUseId\":\"").append(id)
                    .append("\",\"name\":\"get_weather\",\"input\":{}}}");
        }
        return "{\"role\":\"assistant\",\"content\":[" + content + "]}";
    }

    private static String toolResults(String... ids) {
        StringBuilder content = new StringBuilder();
        for (String id : ids) {
            if (!content.isEmpty()) {
                content.append(',');
            }
            content.append("{\"toolResult\":{\"toolUseId\":\"").append(id)
                    .append("\",\"content\":[{\"text\":\"ok\"}]}}");
        }
        return "{\"role\":\"user\",\"content\":[" + content + "]}";
    }

    private static void assertRefused(String toolConfig, String messages, String expectedMessage) {
        AwsException error = assertThrows(AwsException.class, () -> validate(toolConfig, messages));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(expectedMessage, error.getMessage());
    }

    private static void assertAccepted(String toolConfig, String messages) {
        assertDoesNotThrow(() -> validate(toolConfig, messages));
    }

    private static void validate(String toolConfig, String messages) throws Exception {
        String request = toolConfig == null
                ? "{\"messages\":" + messages + "}"
                : "{\"toolConfig\":" + toolConfig + ",\"messages\":" + messages + "}";
        ConverseToolValidator.validate(MAPPER.readTree(request));
    }
}
