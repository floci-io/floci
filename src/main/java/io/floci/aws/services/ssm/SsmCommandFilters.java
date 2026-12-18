package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The {@code Filters} of ListCommands and ListCommandInvocations, a list of {@code CommandFilter}. */
final class SsmCommandFilters {

    record Filter(String key, String value) {
    }

    private static final String EXECUTION_STAGE = "ExecutionStage";
    private static final Set<String> KEYS =
            Set.of("InvokedAfter", "InvokedBefore", "Status", EXECUTION_STAGE, "DocumentName");
    private static final Set<String> EXECUTING = Set.of("Pending", "InProgress", "Delayed", "Cancelling");

    private SsmCommandFilters() {
    }

    /**
     * The request's {@code Filters}. ExecutionStage applies to ListCommands only: "The ExecutionStage
     * filter can't be used with the ListCommandInvocations operation, only with ListCommands."
     */
    static List<Filter> parse(JsonNode request, boolean executionStageAllowed) {
        JsonNode filtersNode = request.path("Filters");
        if (filtersNode.isMissingNode() || filtersNode.isNull()) {
            return List.of();
        }
        if (!filtersNode.isArray()) {
            throw SsmJsonDeserialization.serializationException(filtersNode, "a List");
        }
        List<Filter> filters = new ArrayList<>();
        for (JsonNode node : filtersNode) {
            String key = SsmJsonDeserialization.optionalString(node.path("key"));
            // Set.of rejects a null lookup, so an absent key is checked before the membership test.
            if (key == null || !KEYS.contains(key) || !executionStageAllowed && EXECUTION_STAGE.equals(key)) {
                throw new AwsException("InvalidFilterKey", "The specified key isn't valid.", 400);
            }
            filters.add(new Filter(key, SsmJsonDeserialization.optionalString(node.path("value"))));
        }
        return filters;
    }

    /** Whether a command or an invocation with these fields passes every filter. */
    static boolean matches(List<Filter> filters, String status, String statusDetails, String documentName,
                           Instant requested) {
        return filters.stream().allMatch(filter -> matches(filter, status, statusDetails, documentName, requested));
    }

    private static boolean matches(Filter filter, String status, String statusDetails, String documentName,
                                   Instant requested) {
        String value = filter.value();
        if (value == null) {
            return false;
        }
        return switch (filter.key()) {
            case "InvokedAfter" -> timestamp(value) instanceof Instant after
                    && requested != null && !requested.isBefore(after);
            case "InvokedBefore" -> timestamp(value) instanceof Instant before
                    && requested != null && requested.isBefore(before);
            case "Status" -> value.equals(status) || timedOutDetails(value) instanceof String details
                    && details.equals(statusDetails);
            case EXECUTION_STAGE -> switch (value) {
                case "Executing" -> status != null && EXECUTING.contains(status);
                case "Complete" -> status != null && !EXECUTING.contains(status);
                default -> false;
            };
            case "DocumentName" -> value.equals(documentName);
            default -> false;
        };
    }

    /** The StatusDetails a TimedOut command carries for the narrower DeliveryTimedOut and ExecutionTimedOut. */
    private static String timedOutDetails(String status) {
        return switch (status) {
            case "DeliveryTimedOut" -> "Delivery Timed Out";
            case "ExecutionTimedOut" -> "Execution Timed Out";
            default -> null;
        };
    }

    private static Instant timestamp(String value) {
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
            // AWS's answer to a malformed timestamp is undocumented; such a filter matches nothing.
            return null;
        }
    }
}
