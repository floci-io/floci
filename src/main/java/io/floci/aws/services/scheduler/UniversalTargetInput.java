package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsSdkActions;
import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;

/** What CreateSchedule and UpdateSchedule check of a universal target {@code aws-sdk:<service>:<action>}. */
final class UniversalTargetInput {

    private static final JsonMapper STRICT_JSON = JacksonConfig.jsonMapperBuilder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private UniversalTargetInput() {
    }

    static void requireValid(String targetArn, String input) {
        AwsArnUtils.Arn target = AwsArnUtils.parse(targetArn);
        String[] parts = target.resource().split(":", -1);
        if (!target.region().isEmpty() || !target.accountId().isEmpty() || parts.length != 3
                || !"aws-sdk".equals(parts[0]) || parts[2].isEmpty()) {
            throw validation("scheduler is not a supported service for a target.");
        }
        String service = parts[1];
        String action = parts[2];
        if (service.isEmpty()) {
            throw validation("Parameter " + targetArn
                    + " is not valid. Reason: Provided Arn is not in correct format.");
        }
        if (input == null) {
            throw invalidRequest("You must provide an input to set this target for your schedule.");
        }
        List<String> required = AwsSdkActions.requiredMembers(service, action);
        if (required == null) {
            throw invalidRequest("The api " + action + " is not valid for the service aws-sdk:" + service + ".");
        }
        JsonNode request = readJson(input);
        List<String> missing = required.stream().filter(member -> !request.hasNonNull(member)).toList();
        if (!missing.isEmpty()) {
            throw invalidRequest("Request payload is missing the following field(s): " + String.join(", ", missing)
                    + ".");
        }
        Optional<String> refused = AwsSdkActions.refusedByScheduler(service, action);
        if (refused.isPresent()) {
            throw invalidRequest(refused.get() + " API is not supported.");
        }
        if ("lambda".equals(service) && "invoke".equals(action)
                && !"Event".equals(request.path("InvocationType").stringValue(null))) {
            throw invalidRequest("Synchronous Lambda invocations are not yet supported. Please provide InvocationType "
                    + "parameter with value Event to invoke Lambda asynchronously.");
        }
    }

    private static JsonNode readJson(String input) {
        try {
            return STRICT_JSON.readTree(input);
        } catch (JacksonException e) {
            throw invalidRequest("The request json provided is invalid.");
        }
    }

    private static AwsException invalidRequest(String reason) {
        return validation("Invalid RequestJson provided. Reason " + reason);
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
