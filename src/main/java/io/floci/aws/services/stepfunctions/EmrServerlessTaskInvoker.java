package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.services.emrserverless.EmrServerlessController;
import io.floci.aws.services.emrserverless.model.CreateApplicationRequest;
import io.floci.aws.services.emrserverless.model.StartJobRunRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.services.stepfunctions.OptimizedIntegrations.failed;
import static io.floci.aws.services.stepfunctions.OptimizedIntegrations.refused;
import static io.floci.aws.services.stepfunctions.OptimizedIntegrations.requiredText;
import static io.floci.aws.services.stepfunctions.OptimizedIntegrations.unsupported;

/**
 * The optimized {@code arn:<partition>:states:::emr-serverless:*} integrations, the six APIs the Step
 * Functions guide's "EMR Serverless service integration APIs" table lists, each with {@code .sync}, run
 * through {@link EmrServerlessController} in the state machine's Region. A Task names the API's
 * members in PascalCase where the API writes them in camelCase, so a request and a response are
 * walked against the vendored model: a structure's members are recased, a map's keys (tags,
 * {@code initialCapacity}, a configuration's {@code properties}) are kept. A member, the ids included,
 * may be written in either case. A {@code .sync} Task calls
 * {@link #start}, then {@link #poll} until its application or job run is done; {@link AslExecutor}
 * owns the wait between polls.
 */
@ApplicationScoped
public class EmrServerlessTaskInvoker {

    private static final Logger LOG = Logger.getLogger(EmrServerlessTaskInvoker.class);

    private static final RequestShapeModel SHAPES =
            RequestShapeModel.load("aws/emr-serverless-shapes.json", "EMR Serverless shapes");
    // The exception prefix the Step Functions guide gives EMR Serverless, for its AWS SDK integration.
    // No record shows the optimized integration's, and EMR's differs between the two (EMR. and Emr.).
    private static final String ERROR_PREFIX = "EmrServerless.";
    // What EMR Serverless answers an undo when the application or run is gone, or past the state it undoes.
    private static final Set<String> NOTHING_TO_UNDO =
            Set.of(ERROR_PREFIX + "ResourceNotFoundException", ERROR_PREFIX + "ValidationException");
    // What each .sync waits for: the state the guide names, and the states it can no longer reach it
    // from. A created application may already be starting when it is read.
    private static final Map<String, Wait> WAITS = Map.of(
            "createApplication", new Wait(Set.of("CREATED", "STARTING", "STARTED", "STOPPING", "STOPPED"),
                    Set.of("TERMINATED")),
            "startApplication", new Wait(Set.of("STARTED"), Set.of("STOPPING", "STOPPED", "TERMINATED")),
            "stopApplication", new Wait(Set.of("STOPPED"), Set.of("STARTING", "STARTED", "TERMINATED")),
            "deleteApplication", new Wait(Set.of("TERMINATED"), Set.of()),
            "startJobRun", new Wait(Set.of("SUCCESS"), Set.of("FAILED", "CANCELLED")),
            "cancelJobRun", new Wait(Set.of("CANCELLED"), Set.of("SUCCESS", "FAILED")));

    private final EmrServerlessController emrServerless;
    private final ObjectMapper objectMapper;

    @Inject
    public EmrServerlessTaskInvoker(EmrServerlessController emrServerless, ObjectMapper objectMapper) {
        this.emrServerless = emrServerless;
        this.objectMapper = objectMapper;
    }

    /**
     * A started call: the integration's response, and the application, or job run, a {@code .sync}
     * Task waits on.
     */
    record Job(String api, String applicationId, String jobRunId, ObjectNode response) {}

    private record Wait(Set<String> done, Set<String> deadEnds) {}

    /** Whether {@link #start} takes the integration, as one of the six APIs itself or its {@code .sync}. */
    static boolean serves(StatesIntegration integration) {
        return WAITS.containsKey(integration.api())
                && (integration.suffix().isEmpty() || ".sync".equals(integration.suffix()));
    }

    Job start(StatesIntegration integration, JsonNode input, String region) {
        String api = integration.api();
        if (!serves(integration)) {
            throw unsupported(integration);
        }
        JsonNode request = input != null && input.isObject() ? input : objectMapper.createObjectNode();
        return switch (api) {
            case "createApplication" -> createApplication(request, region);
            case "startApplication" -> {
                String applicationId = requiredId(request, "ApplicationId");
                call(region, () -> emrServerless.startApplication(applicationId));
                yield applicationJob(api, applicationId);
            }
            case "stopApplication" -> {
                String applicationId = requiredId(request, "ApplicationId");
                call(region, () -> emrServerless.stopApplication(applicationId));
                yield applicationJob(api, applicationId);
            }
            case "deleteApplication" -> {
                String applicationId = requiredId(request, "ApplicationId");
                call(region, () -> emrServerless.deleteApplication(applicationId));
                yield applicationJob(api, applicationId);
            }
            case "startJobRun" -> startJobRun(request, region);
            case "cancelJobRun" -> {
                String applicationId = requiredId(request, "ApplicationId");
                String jobRunId = requiredId(request, "JobRunId");
                // Read in either case, as the other members are; a value of another JSON type than a number is passed
                // on as its JSON, for the cancel to refuse as it refuses one in the query string.
                JsonNode grace = field(request, "ShutdownGracePeriodInSeconds");
                String gracePeriod = grace.isMissingNode() || grace.isNull() ? null
                        : grace.isValueNode() ? JsonNodes.asText(grace) : grace.toString();
                ObjectNode response = toStates(call(region,
                        () -> emrServerless.cancelJobRun(applicationId, jobRunId, gracePeriod)),
                        "CancelJobRunResponse");
                yield new Job(api, applicationId, jobRunId, response);
            }
            default -> throw unsupported(integration);
        };
    }

    /**
     * The Task's result once the job is done, empty while it runs. The guide finds no difference
     * between a {@code .sync} response and the API's, so the result is the starting call's own:
     * state machines read a {@code createApplication.sync} result's {@code ApplicationId} and a
     * {@code startJobRun.sync} result's {@code JobRunId}.
     */
    Optional<JsonNode> poll(Job job, String region) {
        JsonNode described;
        String state;
        if (job.jobRunId() != null) {
            described = toStates(call(region, () -> emrServerless.getJobRun(job.applicationId(), job.jobRunId(), null)),
                    "GetJobRunResponse");
            state = JsonNodes.asText(described.path("JobRun").path("State"));
        } else {
            described = toStates(call(region, () -> emrServerless.getApplication(job.applicationId())),
                    "GetApplicationResponse");
            state = JsonNodes.asText(described.path("Application").path("State"));
        }
        Wait wait = WAITS.get(job.api());
        if (wait.deadEnds().contains(state)) {
            throw failed(described);
        }
        return wait.done().contains(state) ? Optional.of(job.response()) : Optional.empty();
    }

    /**
     * Best effort, for a {@code .sync} Task that ends before its job does: Step Functions "will make a
     * best-effort attempt to cancel the task". The call is the one each integration's IAM policy grants
     * beyond its own and the read it waits with: DeleteApplication for {@code createApplication.sync},
     * StopApplication for {@code startApplication.sync} and CancelJobRun for {@code startJobRun.sync}. One
     * {@code cancels} refuses is not made, and the application or the job run is left as it is.
     */
    void abandon(Job job, String region, AslExecutor.CancelGuard cancels) {
        Undo undo = switch (job.api()) {
            case "createApplication" -> new Undo("DeleteApplication",
                    () -> emrServerless.deleteApplication(job.applicationId()));
            case "startApplication" -> new Undo("StopApplication",
                    () -> emrServerless.stopApplication(job.applicationId()));
            case "startJobRun" -> new Undo("CancelJobRun",
                    () -> emrServerless.cancelJobRun(job.applicationId(), job.jobRunId(), null));
            default -> null;
        };
        if (undo == null) {
            return;
        }
        ObjectNode request = objectMapper.createObjectNode().put("applicationId", job.applicationId());
        if (job.jobRunId() != null) {
            request.put("jobRunId", job.jobRunId());
        }
        if (!cancels.allows(undo.operation(), request)) {
            return;
        }
        try {
            call(region, undo.call());
        } catch (AslExecutor.FailStateException e) {
            // Being best effort, nothing left to undo leaves the Task ending as it was. Any other answer, like
            // any other failure, is a fault and is raised.
            if (!NOTHING_TO_UNDO.contains(e.error)) {
                throw e;
            }
            LOG.warnv("emr-serverless:{0}.sync ended before application {1} (job run {2}) was done, and it could "
                    + "not be undone: {3}", job.api(), job.applicationId(), job.jobRunId(), e.getMessage());
        }
    }

    /** The call undoing a job, the operation it is and the call itself. */
    private record Undo(String operation, Supplier<Object> call) {
    }

    private Job createApplication(JsonNode request, String region) {
        CreateApplicationRequest create = read(request, "CreateApplicationRequest", CreateApplicationRequest.class);
        if (create.getClientToken() == null) {
            create.setClientToken(idempotencyToken());
        }
        ObjectNode response = toStates(call(region, () -> emrServerless.createApplication(create)),
                "CreateApplicationResponse");
        return new Job("createApplication", JsonNodes.asText(response.path("ApplicationId")), null, response);
    }

    private Job startJobRun(JsonNode request, String region) {
        String applicationId = requiredId(request, "ApplicationId");
        StartJobRunRequest start = read(request, "StartJobRunRequest", StartJobRunRequest.class);
        if (start.getClientToken() == null) {
            start.setClientToken(idempotencyToken());
        }
        ObjectNode response = toStates(call(region, () -> emrServerless.startJobRun(applicationId, start)),
                "StartJobRunResponse");
        return new Job("startJobRun", applicationId, JsonNodes.asText(response.path("JobRunId")), response);
    }

    /** The guide's {@code {"ApplicationId": "string"}}, where the API answers nothing. */
    private Job applicationJob(String api, String applicationId) {
        return new Job(api, applicationId, null, objectMapper.createObjectNode().put("ApplicationId", applicationId));
    }

    /**
     * The model marks {@code clientToken} an idempotency token, which the SDK fills in when the caller
     * leaves it out; the guide's examples leave it out of requests the API cannot take without one.
     */
    private static String idempotencyToken() {
        return UUID.randomUUID().toString();
    }

    /**
     * The request as the API's model class, its members renamed to the model's own. Only the model's
     * members are left by then, so one the class has no property for is refused rather than dropped.
     */
    private <T> T read(JsonNode request, String shape, Class<T> type) {
        try {
            return objectMapper.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .treeToValue(recase(request, shape, false), type);
        } catch (JacksonException e) {
            throw refused("The request does not match the EMR Serverless model: " + e.getOriginalMessage());
        }
    }

    private ObjectNode toStates(Object response, String shape) {
        return (ObjectNode) recase(objectMapper.valueToTree(response), shape, true);
    }

    /**
     * {@code node} with every structure's members renamed, to PascalCase when {@code toStates}, else to
     * the model's names, which a member written in either case matches. A map keeps its keys. A member
     * the model does not have is dropped, as the API has no place for it, such as a request's
     * {@code ApplicationId}, which travels in the path.
     */
    private static JsonNode recase(JsonNode node, String shapeName, boolean toStates) {
        RequestShapeModel.Shape shape = shapeName == null ? null : SHAPES.shapes().get(shapeName);
        if (shape == null) {
            return node.deepCopy();
        }
        return switch (shape.type()) {
            case "structure" -> node.isObject() ? recaseStructure(node, shape, toStates) : node.deepCopy();
            case "list" -> {
                if (!node.isArray()) {
                    yield node.deepCopy();
                }
                ArrayNode items = JsonNodeFactory.instance.arrayNode();
                node.forEach(item -> items.add(recase(item, shape.element(), toStates)));
                yield items;
            }
            case "map" -> {
                if (!node.isObject()) {
                    yield node.deepCopy();
                }
                ObjectNode entries = JsonNodeFactory.instance.objectNode();
                node.properties().forEach(entry ->
                        entries.set(entry.getKey(), recase(entry.getValue(), shape.element(), toStates)));
                yield entries;
            }
            default -> node.deepCopy();
        };
    }

    /** The structure's members in the model's order, each from the first field naming it in any case. */
    private static ObjectNode recaseStructure(JsonNode node, RequestShapeModel.Shape shape, boolean toStates) {
        ObjectNode members = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, String> member : shape.members().entrySet()) {
            String name = member.getKey();
            JsonNode value = field(node, name);
            if (!value.isMissingNode()) {
                String recased = toStates ? Character.toUpperCase(name.charAt(0)) + name.substring(1) : name;
                members.set(recased, recase(value, member.getValue(), toStates));
            }
        }
        return members;
    }

    /** The id {@code name} names, read as every other member is, in either case. */
    private static String requiredId(JsonNode request, String name) {
        return requiredText(field(request, name), name);
    }

    /**
     * The request the API sends EMR Serverless, its members as the operation's model names them, with the ids it sends
     * in the path as members too ({@code applicationId}, and {@code jobRunId} to cancel), each read in either case as
     * the integration reads it: what IAM checks the call on, as it checks the same request made directly.
     */
    static ObjectNode apiRequest(String api, JsonNode input) {
        JsonNode request = input != null && input.isObject() ? input : JsonNodeFactory.instance.objectNode();
        ObjectNode sent = switch (api) {
            case "createApplication" -> recaseStructure(request, SHAPES.shapes().get("CreateApplicationRequest"), false);
            case "startJobRun" -> recaseStructure(request, SHAPES.shapes().get("StartJobRunRequest"), false);
            default -> JsonNodeFactory.instance.objectNode();
        };
        if (!"createApplication".equals(api)) {
            putId(sent, request, "applicationId");
        }
        if ("cancelJobRun".equals(api)) {
            putId(sent, request, "jobRunId");
        }
        return sent;
    }

    private static void putId(ObjectNode sent, JsonNode request, String name) {
        JsonNode id = field(request, name);
        if (id.isString() && !JsonNodes.asText(id).isBlank()) {
            sent.put(name, JsonNodes.asText(id));
        }
    }

    /** The first of {@code node}'s fields named {@code name} in any case, or a missing node. */
    static JsonNode field(JsonNode node, String name) {
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (field.getKey().equalsIgnoreCase(name)) {
                return field.getValue();
            }
        }
        return MissingNode.getInstance();
    }

    /** Runs in the state machine's Region, which EMR Serverless reads to find its applications. */
    private <T> T call(String region, Supplier<T> body) {
        try {
            return RequestScopes.callAs(null, region, body);
        } catch (AwsException e) {
            throw new AslExecutor.FailStateException(ERROR_PREFIX + e.getErrorCode(), e.getMessage());
        }
    }
}
