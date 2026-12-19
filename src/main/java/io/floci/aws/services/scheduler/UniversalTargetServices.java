package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.iam.AccessDeniedMessages;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** The IAM namespace of a universal target's service, and the error that service refuses a caller with. */
final class UniversalTargetServices {

    private record Denial(String code, int status, String spelling) {
    }

    private static final Denial DEFAULT_DENIAL = new Denial("AccessDeniedException", 400, null);
    private static final JsonNode DATA = VendoredResources.read(
            "aws/eventbridgev2-universal-targets.json", "EventBridge V2 universal target index",
            input -> JacksonConfig.jsonMapper().readTree(input));
    private static final Map<String, String> NAMESPACES = namespaces(DATA.path("namespaces"));
    private static final Map<String, Denial> DENIALS = denials(DATA.path("accessDenied"));

    private UniversalTargetServices() {
    }

    /** The IAM action of a universal target, such as {@code sqs:SendMessage} for {@code sqs} and {@code sendMessage}. */
    static String operation(String service, String action) {
        String namespace = NAMESPACES.get(service);
        if (namespace == null) {
            throw new IllegalArgumentException("No IAM namespace for the universal target service " + service);
        }
        return namespace + ":" + Character.toUpperCase(action.charAt(0)) + action.substring(1);
    }

    /** The error {@code service} refuses a caller with, its message writing the action as that service does. */
    static AwsException accessDenied(String service, String message) {
        Denial denial = DENIALS.getOrDefault(service, DEFAULT_DENIAL);
        String spelled = denial.spelling() == null ? message
                : AccessDeniedMessages.withAction(message, action -> respell(denial.spelling(), action));
        return new AwsException(denial.code(), spelled, denial.status());
    }

    private static String respell(String spelling, String action) {
        return switch (spelling) {
            case "upper-namespace" -> {
                int colon = action.indexOf(':');
                yield action.substring(0, colon).toUpperCase(Locale.ROOT) + action.substring(colon);
            }
            case "lower" -> action.toLowerCase(Locale.ROOT);
            default -> throw new IllegalStateException("Unknown action spelling " + spelling);
        };
    }

    private static Map<String, String> namespaces(JsonNode node) {
        Map<String, String> namespaces = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            namespaces.put(entry.getKey(), entry.getValue().asString());
        }
        return namespaces;
    }

    private static Map<String, Denial> denials(JsonNode node) {
        Map<String, Denial> denials = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            JsonNode denial = entry.getValue();
            denials.put(entry.getKey(), new Denial(denial.path("code").asString(), denial.path("status").asInt(),
                    denial.has("spelling") ? denial.path("spelling").asString() : null));
        }
        return denials;
    }
}
