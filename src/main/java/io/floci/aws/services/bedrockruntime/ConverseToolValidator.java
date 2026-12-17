package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Refuses a Converse or ConverseStream request whose {@code toolConfig} or tool history Bedrock
 * would reject with {@code 400 ValidationException} before any model runs. Tool indexes in the
 * messages count from 1 and message indexes from 0, as Bedrock reports them.
 */
final class ConverseToolValidator {

    private static final String VALIDATION_EXCEPTION = "ValidationException";
    private static final String MALFORMED_REQUEST = "The provided request is not valid";
    private static final String TOOL_NAME_REGEX = "[a-zA-Z0-9_-]+";
    private static final Pattern TOOL_NAME_PATTERN = Pattern.compile(TOOL_NAME_REGEX);
    private static final int TOOL_NAME_MAX_LENGTH = 64;

    private ConverseToolValidator() {
    }

    static void validate(JsonNode request) {
        JsonNode messages = request.path("messages");
        JsonNode toolConfig = request.path("toolConfig");
        if (!toolConfig.isObject()) {
            if (messages.isArray() && containsToolBlocks(messages)) {
                throw invalid("The toolConfig field must be defined when using toolUse and toolResult content blocks.");
            }
            return;
        }
        Map<String, Integer> toolPositions = validateTools(toolConfig.path("tools"));
        validateToolChoice(toolConfig.path("toolChoice"), toolPositions);
        validateHistory(messages);
    }

    private static Map<String, Integer> validateTools(JsonNode tools) {
        if (!tools.isArray() || tools.isEmpty()) {
            throw invalid(MALFORMED_REQUEST);
        }
        Map<String, Integer> positionByName = new LinkedHashMap<>();
        for (int i = 0; i < tools.size(); i++) {
            int position = i + 1;
            JsonNode toolSpec = tools.get(i).path("toolSpec");
            if (!toolSpec.isObject()) {
                continue;
            }
            String name = stringOrEmpty(toolSpec.path("name"));
            validateToolName(name, position);
            Integer firstPosition = positionByName.putIfAbsent(name, position);
            if (firstPosition != null) {
                throw invalid("The tool " + name + " is already defined at toolConfig.tools." + firstPosition + ".");
            }
        }
        return positionByName;
    }

    private static void validateToolName(String name, int position) {
        String path = "toolConfig.tools." + position + ".member.toolSpec.name";
        String violation = SmithyValidationErrors.lengthOutOfRange(path, name, 1, TOOL_NAME_MAX_LENGTH);
        if (violation == null && !TOOL_NAME_PATTERN.matcher(name).matches()) {
            violation = SmithyValidationErrors.pattern(path, name, TOOL_NAME_REGEX);
        }
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
    }

    private static void validateToolChoice(JsonNode toolChoice, Map<String, Integer> positionByName) {
        if (!toolChoice.has("tool")) {
            return;
        }
        JsonNode nameNode = toolChoice.path("tool").path("name");
        if (!nameNode.isString()) {
            throw invalid(MALFORMED_REQUEST);
        }
        String name = nameNode.asString();
        if (!positionByName.containsKey(name)) {
            throw invalid("The tool " + name + " at toolConfig.toolChoice.name is not defined in tools.");
        }
    }

    private static void validateHistory(JsonNode messages) {
        if (!messages.isArray()) {
            return;
        }
        for (int index = 0; index < messages.size(); index++) {
            Set<String> expected = index == 0
                    ? Set.of()
                    : toolIds(messages.get(index - 1), "toolUse");
            Set<String> found = toolIds(messages.get(index), "toolResult");
            Set<String> missing = new LinkedHashSet<>(expected);
            missing.removeAll(found);
            Set<String> extra = new LinkedHashSet<>(found);
            extra.removeAll(expected);
            if (!missing.isEmpty()) {
                throw invalid(toolResultMismatchMessage(index, missing, extra));
            }
        }
    }

    private static String toolResultMismatchMessage(int index, Set<String> missing, Set<String> extra) {
        StringBuilder message = new StringBuilder("Expected toolResult blocks at messages.")
                .append(index)
                .append(".content for the following Ids: ")
                .append(String.join(", ", missing));
        if (!extra.isEmpty()) {
            message.append(", but found: ").append(String.join(", ", extra));
        }
        return message.toString();
    }

    private static boolean containsToolBlocks(JsonNode messages) {
        for (JsonNode message : messages) {
            for (JsonNode block : contentBlocks(message)) {
                if (block.has("toolUse") || block.has("toolResult")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<String> toolIds(JsonNode message, String blockType) {
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode block : contentBlocks(message)) {
            JsonNode payload = block.path(blockType);
            if (payload.isObject()) {
                ids.add(stringOrEmpty(payload.path("toolUseId")));
            }
        }
        return ids;
    }

    private static String stringOrEmpty(JsonNode node) {
        if (node.isMissingNode()) {
            return "";
        }
        if (!node.isString()) {
            throw invalid(MALFORMED_REQUEST);
        }
        return node.asString();
    }

    private static List<JsonNode> contentBlocks(JsonNode message) {
        JsonNode content = message.path("content");
        List<JsonNode> blocks = new ArrayList<>();
        if (content.isArray()) {
            for (JsonNode block : content) {
                blocks.add(block);
            }
        }
        return blocks;
    }

    private static AwsException invalid(String message) {
        return new AwsException(VALIDATION_EXCEPTION, message, 400);
    }
}
