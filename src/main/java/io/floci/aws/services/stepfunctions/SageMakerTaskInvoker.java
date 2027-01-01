package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsSdkActions;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.Utf8;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.sagemaker.SageMakerJsonHandler;
import io.floci.aws.services.sagemaker.SageMakerModelErrorException;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.stepfunctions.OptimizedIntegrations.failed;
import static io.floci.aws.services.stepfunctions.OptimizedIntegrations.refused;
import static io.floci.aws.services.stepfunctions.OptimizedIntegrations.required;
import static io.floci.aws.services.stepfunctions.OptimizedIntegrations.unsupported;

/**
 * The optimized {@code arn:<partition>:states:::sagemaker:*} integrations of the APIs Floci's SageMaker has, and the
 * {@code aws-sdk:sagemakerruntime:invokeEndpoint} one, run in the state machine's Region. A
 * {@code createTrainingJob.sync} Task calls {@link #start}, then {@link #poll} until its job is done;
 * {@link AslExecutor} owns the wait between polls.
 */
@ApplicationScoped
public class SageMakerTaskInvoker {

    /** How an optimized integration names any error SageMaker's model does not list, a denied call included. */
    static final String BASE_ERROR = "SageMaker.AmazonSageMakerException";
    /** The same for the AWS SDK integration, whose exceptions are those of the SDK's second version. */
    static final String RUNTIME_BASE_ERROR = "SageMakerRuntime.SageMakerRuntimeException";

    private static final Logger LOG = Logger.getLogger(SageMakerTaskInvoker.class);

    private static final Map<String, String> MODELED_ERRORS = Map.of(
            "ConflictException", "SageMaker.ConflictException",
            "ResourceInUse", "SageMaker.ResourceInUseException",
            "ResourceLimitExceeded", "SageMaker.ResourceLimitExceededException",
            "ResourceNotFound", "SageMaker.ResourceNotFoundException");
    private static final String TRAINING_JOB = "createTrainingJob";
    private static final Set<String> APIS = Set.of(TRAINING_JOB, "createModel", "createEndpointConfig",
            "createEndpoint", "updateEndpoint");
    private static final Set<String> TIMES = Set.of("CreationTime", "LastModifiedTime", "TrainingStartTime",
            "TrainingEndTime", "StartTime", "EndTime");

    private final SageMakerJsonHandler sageMaker;
    private final SageMakerRuntimeInvoker runtime;
    private final RegionResolver regionResolver;
    private final ServiceRegistry registry;
    private final ObjectMapper objectMapper;

    @Inject
    public SageMakerTaskInvoker(SageMakerJsonHandler sageMaker, SageMakerRuntimeInvoker runtime,
                                RegionResolver regionResolver, ServiceRegistry registry, ObjectMapper objectMapper) {
        this.sageMaker = sageMaker;
        this.runtime = runtime;
        this.regionResolver = regionResolver;
        this.registry = registry;
        this.objectMapper = objectMapper;
    }

    /** A started call: its response, and the request naming the training job a {@code .sync} Task waits on. */
    record Job(ObjectNode named, ObjectNode response) {}

    /** Whether {@link #start} takes the integration, as a {@code .sync} of the API that waits or the API itself. */
    static boolean serves(StatesIntegration integration) {
        return integration.isOptimizedService("sagemaker") && APIS.contains(integration.api())
                && (integration.suffix().isEmpty()
                || ".sync".equals(integration.suffix()) && TRAINING_JOB.equals(integration.api()));
    }

    static boolean servesRuntime(StatesIntegration integration) {
        return integration.isSdk("sagemakerruntime", "invokeEndpoint");
    }

    Job start(StatesIntegration integration, JsonNode input, String region) {
        if (!serves(integration)) {
            throw unsupported(integration);
        }
        requireEnabled(BASE_ERROR);
        JsonNode request = input != null && input.isObject() ? input : objectMapper.createObjectNode();
        ObjectNode response = call(AslExecutor.capitalizeFirst(integration.api()), request, region);
        ObjectNode named = objectMapper.createObjectNode();
        if (TRAINING_JOB.equals(integration.api())) {
            named.set("TrainingJobName", request.get("TrainingJobName"));
        }
        return new Job(named, response);
    }

    /** The Task's result once the training job completed, its {@code DescribeTrainingJob} response; empty before. */
    Optional<JsonNode> poll(Job job, String region) {
        ObjectNode described = call("DescribeTrainingJob", job.named(), region);
        timesToMillis(described);
        return switch (JsonNodes.asText(described.path("TrainingJobStatus"))) {
            case "Completed" -> Optional.of(described);
            case "Failed", "Stopped" -> throw failed(described);
            default -> Optional.empty();
        };
    }

    /**
     * Best effort, for a {@code .sync} Task that ends before its job does. A stop {@code cancels} refuses is not made,
     * and the job runs on. A job that is gone leaves the Task ending as it was; any other failure is a
     * fault and is raised.
     */
    void abandon(Job job, String region, AslExecutor.CancelGuard cancels) {
        String action = IamAuthorizedActions.stepFunctionsCancels(AwsSdkActions.operation("sagemaker", TRAINING_JOB))
                .getFirst();
        String stop = action.substring(action.indexOf(':') + 1);
        if (!cancels.allows(stop, job.named())) {
            return;
        }
        try {
            handle(stop, job.named(), region);
        } catch (AwsException e) {
            if (!"ValidationException".equals(e.getErrorCode()) && !"ResourceNotFound".equals(e.getErrorCode())) {
                throw failure(e);
            }
            LOG.warnv("sagemaker:createTrainingJob.sync ended before its job {0} did, and the job could not be "
                    + "stopped: {1}", JsonNodes.asText(job.named().path("TrainingJobName")), e.getMessage());
        }
    }

    /**
     * InvokeEndpoint: a {@code Body} that is a string is sent as it is and any other as its JSON text; the answer's is
     * a string, so an answer that is not UTF-8 text fails the Task.
     */
    JsonNode invokeEndpoint(JsonNode input, String region) {
        requireEnabled(RUNTIME_BASE_ERROR);
        String endpointName = required(input, "EndpointName");
        if (!input.hasNonNull("Body")) {
            throw refused("The field Body is required.");
        }
        JsonNode body = input.get("Body");
        String sent = body.isString() ? body.stringValue() : body.toString();
        Invocation invocation = new Invocation(text(input, "ContentType"), text(input, "Accept"),
                text(input, "TargetModel"), sent.getBytes(StandardCharsets.UTF_8));
        try {
            Reply reply = RequestScopes.callAs(null, region, () -> runtime.invoke(regionResolver.getAccountId(),
                    region, endpointName, invocation)).orModelError();
            String answer = Utf8.decodeStrictly(reply.body()).orElseThrow(() -> new AslExecutor.FailStateException(
                    "States.TaskFailed", "The response Body of endpoint " + endpointName + " is not UTF-8 text."));
            ObjectNode result = objectMapper.createObjectNode().put("Body", answer);
            if (reply.contentType() != null) {
                result.put("ContentType", reply.contentType());
            }
            if (reply.variant() != null) {
                result.put("InvokedProductionVariant", reply.variant());
            }
            return result;
        } catch (SageMakerModelErrorException e) {
            throw new AslExecutor.FailStateException("SageMakerRuntime.ModelErrorException", e.getMessage());
        } catch (AwsException e) {
            throw new AslExecutor.FailStateException(
                    AslExecutor.sdkExceptionName("SageMakerRuntime", e.getErrorCode()), e.getMessage());
        }
    }

    /** As the filter in front of the HTTP endpoints, which a task does not pass, refuses a disabled service. */
    private void requireEnabled(String error) {
        if (!registry.isServiceEnabled("sagemaker")) {
            throw new AslExecutor.FailStateException(error, "Service sagemaker is not enabled.");
        }
    }

    private static String text(JsonNode input, String member) {
        return JsonNodes.asText(input.path(member), null);
    }

    /**
     * The times of a description in epoch milliseconds, as a {@code .sync} output carries them, where the API answers
     * epoch seconds.
     */
    private static void timesToMillis(JsonNode node) {
        if (node instanceof ArrayNode items) {
            items.forEach(SageMakerTaskInvoker::timesToMillis);
        } else if (node instanceof ObjectNode members) {
            for (String name : Set.copyOf(members.propertyNames())) {
                JsonNode value = members.get(name);
                if (value.isNumber() && TIMES.contains(name)) {
                    members.put(name, EpochSeconds.toMillis(value.doubleValue()));
                } else {
                    timesToMillis(value);
                }
            }
        }
    }

    private ObjectNode call(String action, JsonNode request, String region) {
        try {
            return handle(action, request, region);
        } catch (AwsException e) {
            throw failure(e);
        }
    }

    private static AslExecutor.FailStateException failure(AwsException e) {
        return new AslExecutor.FailStateException(MODELED_ERRORS.getOrDefault(e.getErrorCode(), BASE_ERROR),
                e.getMessage());
    }

    private ObjectNode handle(String action, JsonNode request, String region) {
        return RequestScopes.callAs(null, region,
                () -> (ObjectNode) sageMaker.handle(action, request, region).getEntity());
    }
}
