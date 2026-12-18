package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.lambda.LambdaController;
import io.floci.aws.services.secretsmanager.SecretsManagerJsonHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

import static io.floci.aws.services.stepfunctions.AslExecutor.FailStateException;

/** AWS SDK management tasks delegated to the same handlers as the public APIs. */
@ApplicationScoped
public class SdkManagementTaskInvoker {

    private static final Set<String> ECS_ACTIONS = Set.of("updateService", "listServices", "describeServices");
    private static final Set<String> LAMBDA_ACTIONS = Set.of("listEventSourceMappings", "updateEventSourceMapping");
    private static final Set<String> DICTIONARIES = Set.of("options", "Options", "dockerLabels", "DockerLabels",
            "VersionIdsToStages", "Endpoints");
    private static final Set<String> TIMESTAMPS = Set.of("CreatedAt", "UpdatedAt", "StartedAt", "FinishedAt",
            "CreatedDate", "LastChangedDate", "LastAccessedDate", "LastRotatedDate", "NextRotationDate", "DeletedDate",
            "LastModified", "StartingPositionTimestamp", "StabilityStatusAt");

    private final EcsJsonHandler ecs;
    private final LambdaController lambda;
    private final SecretsManagerJsonHandler secrets;
    private final ServiceRegistry registry;
    private final ObjectMapper mapper;

    @Inject
    public SdkManagementTaskInvoker(EcsJsonHandler ecs, LambdaController lambda, SecretsManagerJsonHandler secrets,
                                     ServiceRegistry registry, ObjectMapper mapper) {
        this.ecs = ecs;
        this.lambda = lambda;
        this.secrets = secrets;
        this.registry = registry;
        this.mapper = mapper;
    }

    static boolean supports(StatesIntegration integration) {
        return integration.sdk() && integration.suffix().isEmpty() && switch (integration.service()) {
            case "ecs" -> ECS_ACTIONS.contains(integration.api());
            case "lambda" -> LAMBDA_ACTIONS.contains(integration.api());
            case "secretsmanager" -> "describeSecret".equals(integration.api());
            default -> false;
        };
    }

    /** The secrets Secrets Manager finds, for the request of a {@code DescribeSecret} task. */
    StoredResourceArns secretsStoredResourceArns() {
        return secrets.storedResourceArns();
    }

    JsonNode invoke(StatesIntegration integration, JsonNode input, String region) throws Exception {
        String prefix = switch (integration.service()) {
            case "ecs" -> "Ecs";
            case "lambda" -> "Lambda";
            default -> "SecretsManager";
        };
        try {
            if (!registry.isServiceEnabled(integration.service())) {
                throw new AwsException("ServiceNotAvailableException", "Service is disabled: " + integration.service(), 400);
            }
            if (input == null || !input.isObject()) {
                throw new AwsException("InvalidParameterValueException", "The task input must be a JSON object.", 400);
            }
            return RequestScopes.callAsChecked(null, region, () -> {
                try (Response response = dispatch(integration, input, region)) {
                    JsonNode body = response.getEntity() instanceof JsonNode json ? json.deepCopy()
                            : response.getEntity() instanceof String json ? mapper.readTree(json)
                            : mapper.valueToTree(response.getEntity());
                    if (response.getStatus() >= 400) {
                        String code = JsonNodes.asText(body.path("__type"), "ServiceException");
                        code = code.substring(code.lastIndexOf('#') + 1);
                        throw new AwsException(code, JsonNodes.asText(body.path("message"), JsonNodes.asText(body.path("Message"), "Service request failed")), response.getStatus());
                    }
                    JsonNode result = "ecs".equals(integration.service())
                            ? AslExecutor.recaseKeys(mapper, body, true, DICTIONARIES) : body;
                    AslExecutor.renderSdkTimestamps(result, TIMESTAMPS, DICTIONARIES);
                    return result;
                }
            });
        } catch (AwsException error) {
            throw new FailStateException(AslExecutor.sdkExceptionName(prefix, error.getErrorCode()), error.getMessage());
        }
    }

    /**
     * The Lambda request a task's input sends, as the API models it: the mapping's {@code UUID}, the path label
     * {@code UpdateEventSourceMapping} takes, from the task's {@code Uuid}, the Step Functions SDK spelling, and the
     * rest of the input as its body, which holds no {@code UUID} of its own.
     */
    static ObjectNode lambdaRequest(JsonNode input) {
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        if (!input.isObject()) {
            return request;
        }
        input.properties().forEach(member -> {
            if (!"Uuid".equals(member.getKey()) && !"UUID".equals(member.getKey())) {
                request.set(member.getKey(), member.getValue());
            }
        });
        if (input.hasNonNull("Uuid")) {
            request.set("UUID", input.get("Uuid"));
        }
        return request;
    }

    private Response dispatch(StatesIntegration integration, JsonNode input, String region) {
        return switch (integration.service()) {
            case "ecs" -> ecs.handle(AslExecutor.capitalizeFirst(integration.api()),
                    AslExecutor.recaseKeys(mapper, input, false, DICTIONARIES), region);
            case "secretsmanager" -> secrets.handle("DescribeSecret", input, region);
            case "lambda" -> switch (integration.api()) {
                case "listEventSourceMappings" -> lambda.listEventSourceMappings(
                        JsonNodes.asText(input.path("FunctionName"), null),
                        JsonNodes.asText(input.path("EventSourceArn"), null),
                        pagingMember(input, "MaxItems"), pagingMember(input, "Marker"));
                case "updateEventSourceMapping" -> {
                    String uuid = JsonNodes.asText(lambdaRequest(input).path("UUID"), null);
                    if (uuid == null || uuid.isBlank()) {
                        throw new AwsException("InvalidParameterValueException", "Uuid is required.", 400);
                    }
                    ObjectNode request = (ObjectNode) input.deepCopy();
                    request.remove("Uuid");
                    yield lambda.updateEventSourceMapping(uuid, request.toString());
                }
                default -> throw new IllegalStateException("Unsupported Lambda management action");
            };
            default -> throw new IllegalStateException("Unsupported SDK management service");
        };
    }

    /**
     * A paging member as the REST query would carry it. An object or array keeps its JSON text, so
     * the listing refuses it as it refuses any other malformed value instead of reading it as absent.
     */
    private static String pagingMember(JsonNode input, String name) {
        JsonNode member = input.path(name);
        return member.isContainer() ? member.toString() : JsonNodes.asText(member, null);
    }
}
