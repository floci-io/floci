package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sqs.SqsService.InvalidAttributeValueException;
import io.floci.aws.services.sqs.SqsService.InvalidParameterValueException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code RedriveAllowPolicy} of a dead-letter queue: which source queues may name it in their
 * {@code RedrivePolicy}. The refusals and their messages are the ones AWS was recorded answering, except two that
 * are inferred from them: {@code denyAll} with source queue ARNs is refused as {@code allowAll} with them is, and a
 * source queue ARN that is no string as an unsupported format.
 */
record SqsRedriveAllowPolicy(String permission, List<String> sourceQueueArns) {

    static final String ATTRIBUTE = "RedriveAllowPolicy";

    /** What a queue without a policy is held to. */
    static final String DEFAULT = "{\"redrivePermission\":\"allowAll\"}";

    private static final int MAX_SOURCE_QUEUES = 10;

    /** Reads a policy, refusing one AWS refuses. */
    static SqsRedriveAllowPolicy parse(String value) {
        JsonNode document;
        try {
            document = SqsService.STRICT_JSON_MAPPER.readTree(value);
        } catch (JacksonException ignored) {
            throw unsupportedFormat();
        }
        String permission = document.path("redrivePermission").asString("");
        if (!List.of("allowAll", "denyAll", "byQueue").contains(permission)) {
            throw unsupportedFormat();
        }
        List<String> sources = sourceQueueArns(document.path("sourceQueueArns"));
        if (!"byQueue".equals(permission)) {
            if (!sources.isEmpty()) {
                throw refused(value, "To specify one or more source queue ARNs, "
                        + "you must set redrivePermission to byQueue.");
            }
        } else if (sources.isEmpty()) {
            throw refused(value, "When you specify the byQueue permission type, "
                    + "you must also specify one or more sourceQueueArns values.");
        } else if (sources.size() > MAX_SOURCE_QUEUES) {
            throw refused(value, "The maximum number of source queue ARNs you can specify is "
                    + MAX_SOURCE_QUEUES + ".");
        }
        return new SqsRedriveAllowPolicy(permission, sources);
    }

    /**
     * Whether a queue holding {@code stored} takes messages from {@code sourceArn}, a queue of its account. A queue
     * without a policy takes them from every one, and so does one that an earlier version saved with a policy AWS
     * refuses.
     */
    static boolean allows(String stored, String sourceArn) {
        if (stored == null || stored.isEmpty()) {
            return true;
        }
        try {
            return parse(stored).allows(sourceArn);
        } catch (AwsException ignored) {
            return true;
        }
    }

    private boolean allows(String sourceArn) {
        return switch (permission) {
            case "denyAll" -> false;
            case "byQueue" -> sourceQueueArns.contains(sourceArn);
            default -> true;
        };
    }

    private static List<String> sourceQueueArns(JsonNode arns) {
        List<String> sources = new ArrayList<>();
        if (arns.isMissingNode()) {
            return sources;
        }
        if (!arns.isArray()) {
            throw unsupportedFormat();
        }
        for (JsonNode arn : arns) {
            if (!arn.isString()) {
                throw unsupportedFormat();
            }
            sources.add(arn.asString());
        }
        return sources;
    }

    /** AWS writes this message with a typographic apostrophe in "it's". */
    private static AwsException unsupportedFormat() {
        return new InvalidAttributeValueException(ATTRIBUTE,
                "Amazon SQS can't create the redrive allow policy, as it\u2019s in an unsupported format.");
    }

    private static AwsException refused(String value, String reason) {
        return new InvalidParameterValueException("Value " + value + " for parameter " + ATTRIBUTE
                + " is invalid. Reason: Amazon SQS can't create the redrive allow policy. " + reason);
    }
}
