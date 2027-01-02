package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SdkModels;
import io.floci.aws.services.iam.IamAuthorizedActions;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Checks the mocked result of a task {@code TestState} runs against the response the API it calls has in its model,
 * which {@link SdkModels} holds. A field the model does not have is not looked at.
 */
final class MockedResults {

    static final String STRICT = "STRICT";
    static final String NONE = "NONE";

    // The optimized integrations named otherwise than the AWS SDK names the service.
    private static final Map<String, String> SDK_SERVICES = Map.of(
            "states", "sfn",
            "events", "eventbridge",
            "elasticmapreduce", "emr",
            "emr-containers", "emrcontainers",
            "emr-serverless", "emrserverless",
            "bedrock", "bedrockruntime");

    private MockedResults() {
    }

    /** Refuses {@code result} when it is not of the response's shape, or in STRICT mode lacks a required field. */
    static void check(String resource, JsonNode result, String mode) {
        if (NONE.equals(mode)) {
            return;
        }
        Optional<String> called = StatesIntegration.parse(resource).flatMap(MockedResults::answeringApi);
        if (called.isEmpty()) {
            return;
        }
        String[] api = called.get().split(":");
        SdkModels.service(api[0]).ifPresent(model -> {
            String shapeName = SdkModels.outputName(model, api[1]);
            if (shapeName != null) {
                checkStructure(model, shapeName, result, STRICT.equals(mode));
            }
        });
    }

    /** The {@code service:action} whose response the task returns, or empty when AWS does not check its mock. */
    private static Optional<String> answeringApi(StatesIntegration integration) {
        if (integration.suffix().equals(StatesIntegration.WAIT_FOR_TASK_TOKEN)) {
            // The result is what the worker that holds the token sends.
            return Optional.empty();
        }
        String call = integration.service() + ":" + integration.api();
        if (integration.sdk()) {
            return Optional.of(call);
        }
        if (integration.isOptimizedService("http") || integration.isOptimizedService("apigateway")
                || integration.isAnySuffix("eks", "call") || integration.isAnySuffix("eks", "runJob")) {
            return Optional.empty();
        }
        if (!integration.suffix().isEmpty()) {
            return pollingApi(integration);
        }
        return Optional.of(sdkCall(integration.service(), integration.api()));
    }

    /**
     * The API a {@code .sync} task reads its job with, whose response is what it returns: the one the guide's policy
     * for the task allows, or of several the one that gets what the task started. Empty where the guide gives none.
     */
    private static Optional<String> pollingApi(StatesIntegration integration) {
        List<String> calls = IamAuthorizedActions.stepFunctionsCalls(integration.service(), integration.api());
        String started = calls.isEmpty()
                ? integration.service() + ":" + AslExecutor.capitalizeFirst(integration.api()) : calls.getLast();
        List<String> polls = IamAuthorizedActions.stepFunctionsPolls(started);
        String subject = started.substring(started.indexOf(':') + 1).replaceFirst("^[A-Z][a-z]+", "");
        return polls.stream()
                .filter(poll -> polls.size() == 1 || poll.equals(integration.service() + ":Get" + subject))
                .findFirst()
                .map(poll -> sdkCall(integration.service(),
                        ApiShapeConverter.lowerFirst(poll.substring(poll.indexOf(':') + 1))));
    }

    private static String sdkCall(String service, String api) {
        return SDK_SERVICES.getOrDefault(service, service) + ":" + api;
    }

    private static void checkStructure(JsonNode model, String shapeName, JsonNode value, boolean strict) {
        JsonNode shape = model.path("shapes").path(shapeName);
        JsonNode members = shape.path("members");
        if (strict) {
            for (JsonNode required : shape.path("required")) {
                String name = JsonNodes.asText(required);
                String field = fieldName(name, members.path(name));
                if (!value.hasNonNull(field)) {
                    throw refused("Field '" + field + "' is required");
                }
            }
        }
        for (Map.Entry<String, JsonNode> member : members.properties()) {
            String field = fieldName(member.getKey(), member.getValue());
            if (value.hasNonNull(field)) {
                checkValue(model, JsonNodes.asText(member.getValue().path("shape")), value.get(field), field, strict);
            }
        }
    }

    private static void checkValue(JsonNode model, String shapeName, JsonNode value, String field, boolean strict) {
        JsonNode shape = model.path("shapes").path(shapeName);
        if (shape.path("document").asBoolean(false)) {
            return;
        }
        switch (JsonNodes.asText(shape.path("type"), shapeName)) {
            case "structure" -> {
                require(value.isObject(), field, "an object");
                checkStructure(model, shapeName, value, strict);
            }
            case "map" -> {
                require(value.isObject(), field, "an object");
                checkEach(model, shape.path("value"), value, field, strict);
            }
            case "list" -> {
                require(value.isArray(), field, "an array");
                checkEach(model, shape.path("member"), value, field, strict);
            }
            case "string", "blob" -> require(value.isString(), field, "a string");
            case "boolean" -> require(value.isBoolean(), field, "a boolean");
            case "integer", "long", "float", "double" -> require(value.isNumber(), field, "a number");
            // A timestamp is text in some responses and a number in others.
            default -> require(value.isString() || value.isNumber(), field, "a timestamp");
        }
    }

    private static void checkEach(JsonNode model, JsonNode shapeName, JsonNode values, String field, boolean strict) {
        for (JsonNode value : values) {
            if (!value.isNull()) {
                checkValue(model, JsonNodes.asText(shapeName), value, field, strict);
            }
        }
    }

    /** The name Step Functions gives a field, which is the AWS SDK for Java's. */
    private static String fieldName(String name, JsonNode member) {
        return JsonNodes.asText(member.path("sdkName"), name);
    }

    private static void require(boolean fits, String field, String expected) {
        if (!fits) {
            throw refused("Field '" + field + "' must be " + expected);
        }
    }

    private static AwsException refused(String problem) {
        return new AwsException("ValidationException", "Mock result schema validation error: " + problem, 400);
    }
}
