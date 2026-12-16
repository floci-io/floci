package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The universal targets {@code arn:aws:events:::aws-sdk:<service>:<apiAction>}: the checks AWS makes of the target
 * ARN, of {@code UniversalTargetParameters.Input} and of the action against its index of services and actions.
 */
final class UniversalTargets {

    static final String BLOCK = "UniversalTargetParameters";
    static final String SQS_SEND_MESSAGE_ARN = "aws-sdk:sqs:sendMessage";
    static final int MAX_INPUT_LENGTH = 262144;
    static final String INPUT_PATH = "invokeConfiguration.universalTargetParameters.input";

    private static final String PREFIX = "aws-sdk";
    private static final Pattern SERVICE = Pattern.compile("[a-z0-9-]+");
    private static final Pattern ACTION = Pattern.compile("[A-Za-z][A-Za-z0-9]*");
    private static final Map<String, Map<String, List<String>>> INDEX = VendoredResources.read(
            "aws/eventbridgev2-universal-targets.json", "EventBridge V2 universal target index",
            input -> index(JacksonConfig.jsonMapper().readTree(input).path("services")));
    private static final JsonMapper STRICT_JSON = JacksonConfig.jsonMapperBuilder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final Set<String> BLOCKED_READS = Set.of("dynamodb:query", "dynamodb:scan",
            "dynamodb:batchGetItem", "dynamodb:transactGetItems", "sqs:receiveMessage", "cloudtrail:lookupEvents",
            "cloudformation:validateTemplate", "servicecatalog:searchProducts", "bedrockruntime:invokeModel");

    /** The service and API action a universal target ARN names, as written. */
    record Action(String service, String name) {

        boolean isSqsSendMessage() {
            return "sqs".equals(service) && "sendMessage".equals(name);
        }
    }

    private UniversalTargets() {
    }

    /** Whether the ARN is an EventBridge ARN whose resource is {@code aws-sdk:...}. */
    static boolean isUniversal(AwsArnUtils.Arn target) {
        return "events".equals(target.service()) && target.resource().startsWith(PREFIX + ":");
    }

    /** Whether AWS reads the ARN as meant for a universal target: its resource starts with {@code aws-sdk}. */
    static boolean isCandidate(AwsArnUtils.Arn target) {
        return "events".equals(target.service()) && target.resource().startsWith(PREFIX);
    }

    /** The action {@code target} names, or the refusal AWS gives for the part of the ARN that is wrong. */
    static Action requireAction(AwsArnUtils.Arn target) {
        String resource = target.resource();
        if (!target.region().isEmpty() || !target.accountId().isEmpty() || !resource.startsWith(PREFIX + ":")) {
            throw unsupportedTarget();
        }
        String rest = resource.substring(PREFIX.length() + 1);
        int colon = rest.indexOf(':');
        if (colon < 0 || colon == rest.length() - 1) {
            throw unsupportedTarget();
        }
        String service = rest.substring(0, colon);
        String name = rest.substring(colon + 1);
        if (service.isEmpty()) {
            throw EventBridgeV2Service.invalidInput("InvokeConfiguration.TargetArn: TargetArn is not a valid ARN");
        }
        if (!SERVICE.matcher(service).matches()) {
            throw EventBridgeV2Service.invalidInput(
                    "USI TargetArn service component must be lowercase alphanumeric with hyphens, got: " + service);
        }
        if (!ACTION.matcher(name).matches()) {
            throw EventBridgeV2Service.invalidInput(
                    "USI TargetArn apiAction component must be alphanumeric camelCase, got: " + name);
        }
        return new Action(service, name);
    }

    private static Map<String, Map<String, List<String>>> index(JsonNode services) {
        Map<String, Map<String, List<String>>> index = new HashMap<>();
        for (Map.Entry<String, JsonNode> service : services.properties()) {
            Map<String, List<String>> actions = new HashMap<>();
            for (Map.Entry<String, JsonNode> action : service.getValue().properties()) {
                List<String> required = new ArrayList<>();
                action.getValue().forEach(member -> required.add(member.stringValue(null)));
                actions.put(action.getKey(), List.copyOf(required));
            }
            index.put(service.getKey(), actions);
        }
        return index;
    }

    private static RuntimeException unsupportedTarget() {
        return EventBridgeV2Service.invalidInput("InvokeConfiguration.TargetArn: TargetArn is not a supported "
                + "subscriber target");
    }

    /** The Smithy constraints of {@code Input}, which is sensitive and so left out of the message. */
    static void requireInputShape(String input) {
        SmithyValidationErrors.Violations sensitive = SmithyValidationErrors.Violations.WITHOUT_VALUES;
        String violation = input == null ? sensitive.notNull(INPUT_PATH)
                : sensitive.lengthOutOfRange(INPUT_PATH, input, 1, MAX_INPUT_LENGTH);
        if (violation != null) {
            throw SmithyValidationErrors.exception("InvalidInputException", violation);
        }
    }

    /** What AWS checks of the action and the {@code Input} once the block and the ARN are accepted. */
    static void requireInput(Action action, String input) {
        List<String> required = requiredMembers(action);
        if (EventExpressions.isExpression(input.strip())) {
            EventBridgeV2Service.requireExpression(input);
        } else {
            JsonNode json = readJson(input);
            if (json == null) {
                throw EventBridgeV2Service.invalidInput(
                        "UniversalTargetParameters.Input must be valid JSON when no JSONata expressions are present");
            }
            List<String> missing = missingMembers(required, json);
            if (!missing.isEmpty()) {
                throw EventBridgeV2Service.invalidInput(
                        "UniversalTargetParameters.Input is missing required field(s): " + String.join(", ", missing));
            }
        }
        requireAllowed(action);
    }

    private static List<String> requiredMembers(Action action) {
        List<String> required = INDEX.getOrDefault(action.service(), Map.of()).get(action.name());
        if (required == null) {
            throw EventBridgeV2Service.invalidInput("The api " + action.name() + " is not valid for the service "
                    + action.service());
        }
        return required;
    }

    /** The one JSON value {@code input} holds, or null when it holds none, more than one or a duplicate key. */
    static JsonNode readJson(String input) {
        try {
            JsonNode json = STRICT_JSON.readTree(input);
            return json.isMissingNode() ? null : json;
        } catch (JacksonException e) {
            return null;
        }
    }

    /**
     * The required members {@code json}'s top level lacks, in the order of a {@link HashSet} filled in alphabetical
     * order, which is how AWS lists them.
     */
    static List<String> missingMembers(List<String> required, JsonNode json) {
        Set<String> alphabetical = new TreeSet<>();
        for (String member : required) {
            if (!json.isObject() || !json.hasNonNull(member)) {
                alphabetical.add(member);
            }
        }
        Set<String> missing = new HashSet<>();
        alphabetical.forEach(missing::add);
        return new ArrayList<>(missing);
    }

    private static void requireAllowed(Action action) {
        String service = action.service();
        String name = action.name();
        if ("eventbridge".equals(service) && (name.equals("putEvents") || name.equals("putPartnerEvents"))) {
            throw EventBridgeV2Service.invalidInput("aws-sdk:eventbridge:" + name + " API is not supported");
        }
        if ("eventbridgev2".equals(service) && (name.equals("putEvents") || name.equals("putRawEvents"))) {
            throw EventBridgeV2Service.invalidInput("The api eventbridgev2:" + name
                    + " is not yet available as a USI target");
        }
        if (name.startsWith("get") || name.startsWith("list") || name.startsWith("describe")
                || BLOCKED_READS.contains(service + ":" + name)) {
            throw EventBridgeV2Service.invalidInput(name + " API is not supported");
        }
    }
}
