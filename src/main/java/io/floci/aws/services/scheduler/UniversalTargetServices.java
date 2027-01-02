package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AccessDeniedForms;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsSdkActions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** What a universal or templated target's service calls, and the error that service refuses a caller with. */
public final class UniversalTargetServices {

    private record Denial(String code, int status) {
    }

    private static final JsonNode DATA = VendoredResources.read(
            "aws/eventbridgev2-universal-targets.json", "EventBridge V2 universal target index",
            input -> JacksonConfig.jsonMapper().readTree(input));
    private static final Map<String, Denial> DENIALS = denials(DATA.path("accessDenied"));
    private static final Map<String, String> NAMESPACES = namespaces(DATA.path("namespaces"));
    private static final Map<String, List<String>> TEMPLATED = templated(DATA.path("templatedTargets"));
    private static final Map<String, Map<String, String>> TEMPLATED_PARAMETERS =
            templatedParameters(DATA.path("templatedParameters"));
    private static final String DEAD_LETTER = deadLetter(DATA.path("deadLetter"));

    private UniversalTargetServices() {
    }

    /** Whether Scheduler has a templated target for the ARNs of {@code targetService}, such as {@code states}. */
    static boolean hasTemplatedTarget(String targetService) {
        return TEMPLATED.containsKey(targetService);
    }

    /** The one {@code service:action} the templated target of an ARN's service calls, such as {@code ecs:runTask}. */
    static String templatedAction(String targetService) {
        List<String> actions = TEMPLATED.get(targetService);
        if (actions == null || actions.size() != 1) {
            throw new IllegalArgumentException("Not one templated target action for the service " + targetService);
        }
        return actions.get(0);
    }

    /**
     * The {@code service:action} of the templated target of an ARN's service, {@code targetService}, whose settings are
     * in the schedule's Target {@code parametersMember}, such as {@code EventBridgeParameters}: the Scheduler guide
     * lists that member under the target. It tells apart the templated targets of a service that has several,
     * {@code eventbridge:putEvents} for an EventBridge bus against {@code eventbridgev2:putEvents} for a custom one.
     */
    static String templatedAction(String targetService, String parametersMember) {
        String action = TEMPLATED_PARAMETERS.getOrDefault(targetService, Map.of()).get(parametersMember);
        if (action == null) {
            throw new IllegalArgumentException("No templated target action of the service " + targetService
                    + " with the parameters " + parametersMember);
        }
        return action;
    }

    /**
     * The parameters members the Scheduler guide lists under the templated targets of an ARN's service, for the
     * {@code events} namespace those of a V2 event bus or those of a classic one.
     */
    static Set<String> templatedParameters(String targetService, boolean eventBridgeV2) {
        return TEMPLATED_PARAMETERS.getOrDefault(targetService, Map.of()).entrySet().stream()
                .filter(target -> target.getValue().startsWith("eventbridgev2:") == eventBridgeV2)
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    /** The IAM action the schedule's execution role needs to send a dead-letter message, {@code sqs:SendMessage}. */
    static String deadLetterOperation() {
        int colon = DEAD_LETTER.indexOf(':');
        return AwsSdkActions.operation(DEAD_LETTER.substring(0, colon), DEAD_LETTER.substring(colon + 1));
    }

    /**
     * The error {@code service} refuses a caller with, its message writing the action as that service does, or the one
     * message the service answers every refusal with.
     */
    static AwsException accessDenied(String service, String message) {
        Denial denial = DENIALS.get(service);
        if (denial == null) {
            throw new IllegalArgumentException("No access denied error for the universal target service " + service);
        }
        String worded = AccessDeniedForms.fixedMessage(service)
                .orElseGet(() -> AwsSdkActions.accessDeniedMessage(service, message));
        return new AwsException(denial.code(), worded, denial.status());
    }

    /**
     * The code of the error the service whose ARNs and actions name {@code namespace} refuses a caller with: the one
     * every client of that namespace the index gives a refusal for shares, {@code AccessDeniedException} for
     * {@code kinesis}.
     *
     * @throws IllegalArgumentException where the index gives the namespace no such code, or several
     */
    public static String accessDeniedCode(String namespace) {
        Set<String> codes = NAMESPACES.entrySet().stream()
                .filter(client -> client.getValue().equals(namespace) && DENIALS.containsKey(client.getKey()))
                .map(client -> DENIALS.get(client.getKey()).code())
                .collect(Collectors.toSet());
        if (codes.size() != 1) {
            throw new IllegalArgumentException("The universal target index gives the namespace " + namespace
                    + " the access denied codes " + codes + ", not one");
        }
        return codes.iterator().next();
    }

    private static Map<String, String> namespaces(JsonNode node) {
        Map<String, String> namespaces = new HashMap<>();
        node.properties().forEach(client -> namespaces.put(client.getKey(), client.getValue().asString()));
        return namespaces;
    }

    private static Map<String, List<String>> templated(JsonNode node) {
        Map<String, List<String>> templated = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            List<String> actions = new ArrayList<>();
            for (JsonNode action : entry.getValue()) {
                actions.add(action.asString());
            }
            templated.put(entry.getKey(), actions);
        }
        return templated;
    }

    private static Map<String, Map<String, String>> templatedParameters(JsonNode node) {
        Map<String, Map<String, String>> parameters = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            Map<String, String> actions = new HashMap<>();
            for (Map.Entry<String, JsonNode> member : entry.getValue().properties()) {
                actions.put(member.getKey(), member.getValue().asString());
            }
            parameters.put(entry.getKey(), actions);
        }
        return parameters;
    }

    private static String deadLetter(JsonNode node) {
        String action = node.asString();
        if (action.indexOf(':') < 1) {
            throw new IllegalStateException("The universal target index gives no dead-letter action: " + action);
        }
        return action;
    }

    private static Map<String, Denial> denials(JsonNode node) {
        Map<String, Denial> denials = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            JsonNode denial = entry.getValue();
            denials.put(entry.getKey(), new Denial(denial.path("code").asString(), denial.path("status").asInt()));
        }
        return denials;
    }
}
