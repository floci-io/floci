package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExitWatcher;
import io.floci.aws.core.common.docker.ContainerLaunches;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.model.SageMakerTransformJob;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

import java.io.Closeable;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs each batch transform job in a container of its model, started as an endpoint's is. {@link SageMakerTransformRun}
 * sends it the input.
 */
@ApplicationScoped
public class SageMakerTransformRunner extends SageMakerContainerRunner {

    private static final Logger LOG = Logger.getLogger(SageMakerTransformRunner.class);

    static final String RUN_LABEL = FlociLabels.key("sagemaker.transform.run");
    private static final String LOG_GROUP = "/aws/sagemaker/TransformJobs";
    private static final Duration PING_POLL_INTERVAL = Duration.ofMillis(250);
    private static final Duration EXECUTION_PARAMETERS_TIMEOUT = Duration.ofSeconds(10);

    private final ContainerBuilder containerBuilder;
    private final ContainerLogStreamer logStreamer;
    private final EcrRegistryManager ecrRegistryManager;
    private final ContainerDetector containerDetector;
    private final S3Service s3Service;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;
    private final long modelCopyBackoffMillis;
    private final Duration pingTimeout;
    private final Duration pingPollInterval;

    @Inject
    public SageMakerTransformRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                    ContainerLogStreamer logStreamer, EcrRegistryManager ecrRegistryManager,
                                    ContainerDetector containerDetector, S3Service s3Service,
                                    EmulatorConfig config, ObjectMapper mapper) {
        this(containerBuilder, lifecycleManager, logStreamer, ecrRegistryManager, containerDetector, s3Service,
                config, mapper, RetryingTarCopier.DEFAULT_BACKOFF_MS, SageMakerModelContainers.PING_TIMEOUT,
                PING_POLL_INTERVAL, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    SageMakerTransformRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                             ContainerLogStreamer logStreamer, EcrRegistryManager ecrRegistryManager,
                             ContainerDetector containerDetector, S3Service s3Service,
                             EmulatorConfig config, ObjectMapper mapper, long modelCopyBackoffMillis,
                             Duration pingTimeout, Duration pingPollInterval, HttpClient httpClient) {
        super(lifecycleManager, config, RUN_LABEL, LOG);
        this.containerBuilder = containerBuilder;
        this.logStreamer = logStreamer;
        this.ecrRegistryManager = ecrRegistryManager;
        this.containerDetector = containerDetector;
        this.s3Service = s3Service;
        this.mapper = mapper;
        this.modelCopyBackoffMillis = modelCopyBackoffMillis;
        this.pingTimeout = pingTimeout;
        this.pingPollInterval = pingPollInterval;
        this.httpClient = httpClient;
    }

    /**
     * How a run ended.
     *
     * @param halted the run ended because it was told to, by a stop, a reset, a purge or a shutdown
     */
    record Outcome(boolean halted, String status, String failureReason) {
        static Outcome haltedRun() {
            return new Outcome(true, SageMakerJobSupport.STOPPED, null);
        }

        static Outcome completed() {
            return new Outcome(false, SageMakerJobSupport.COMPLETED, null);
        }

        static Outcome failed(String reason) {
            return new Outcome(false, SageMakerJobSupport.FAILED, reason);
        }
    }

    /**
     * Runs {@code job} on a worker. A stop that comes before the worker starts is not lost.
     *
     * @throws RejectedExecutionException when a teardown has the runner shut down, and the job has no run
     */
    void runAsync(SageMakerTransformJob job, Map<String, Object> primaryContainer, SageMakerTransformService service) {
        submitRun(launchId(job), launch -> service.jobEnded(job, run(job, primaryContainer, service, launch)));
    }

    /** Asks the run of {@code job} to stop. The run removes its container and reports the end. */
    void stop(SageMakerTransformJob job) {
        stopLaunch(launchId(job));
    }

    private Outcome run(SageMakerTransformJob job, Map<String, Object> primaryContainer,
                        SageMakerTransformService service, ContainerLaunches.Launch launch) {
        JsonNode definition = mapper.valueToTree(job.definition);
        Closeable logs = null;
        try {
            removeLeftovers();
            if (launch.stopRequested()) {
                return Outcome.haltedRun();
            }
            ContainerSpec spec = spec(job, primaryContainer, definition);
            String containerId = lifecycleManager.create(spec);
            launch.started(containerId);
            if (launch.stopRequested()) {
                return Outcome.haltedRun();
            }
            String modelDataUrl = SageMakerEndpointManager.string(primaryContainer.get("ModelDataUrl"));
            if (modelDataUrl != null && !modelDataUrl.isBlank()) {
                SageMakerModelContainers.copyModelData(s3Service, lifecycleManager, job.accountId, job.region,
                        containerId, modelDataUrl, modelCopyBackoffMillis);
            }
            if (launch.stopRequested()) {
                return Outcome.haltedRun();
            }
            logs = logStreamer.attachPolledForAccount(job.accountId, containerId, LOG_GROUP,
                    SageMakerJobSupport.logStreamName(job.transformJobName, job.creationTime),
                    job.region, SageMakerJobSupport.SERVICE + ":" + job.transformJobName);
            ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
            EndpointInfo endpoint = info.getEndpoint(SageMakerModelContainers.PORT);
            if (!service.jobStarted(job)) {
                return Outcome.haltedRun();
            }
            CompletableFuture<Integer> exited = new CompletableFuture<>();
            ContainerExitWatcher.watch(lifecycleManager.getDockerClient(), lifecycleManager.getStreamingDockerClient(),
                    containerId, exited::complete, exited::completeExceptionally);
            List<String> failures = transform(job, definition, endpoint,
                    CompletableFuture.anyOf(launch.stopRequest(), exited));
            if (launch.stopRequested()) {
                return Outcome.haltedRun();
            }
            if (exited.isDone()) {
                return Outcome.failed(exitReason(containerId, exited));
            }
            return failures.isEmpty() ? Outcome.completed()
                    : Outcome.failed(failureReason(failures));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.haltedRun();
        } catch (Exception e) {
            if (launch.stopRequested()) {
                return Outcome.haltedRun();
            }
            LOG.warnv(e, "SageMaker transform job {0} could not run", job.transformJobName);
            return Outcome.failed(SageMakerJobSupport.reason("", String.valueOf(e.getMessage())));
        } finally {
            finishLaunch(launchId(job), launch, logs);
        }
    }

    /** Names the objects that failed, and says how many they are when the reason has no room for all of them. */
    private static String failureReason(List<String> failures) {
        String all = String.join("; ", failures);
        return all.length() <= SageMakerJobSupport.MAX_REASON_LENGTH ? all : SageMakerJobSupport.startOf(
                failures.size() + " objects failed, all of them are in the log of Floci: " + all);
    }

    /** Returns the objects that failed. Returns early, with a result that says nothing, once {@code ended} completes. */
    private List<String> transform(SageMakerTransformJob job, JsonNode definition, EndpointInfo endpoint,
                                   CompletableFuture<?> ended) throws Exception {
        SageMakerModelContainers.waitForPing(httpClient, endpoint.host(), endpoint.port(), pingTimeout,
                pingPollInterval, ended, LOG, "transform job " + job.transformJobName);
        String container = "http://" + endpoint.host() + ":" + endpoint.port();
        SageMakerTransformSettings settings = SageMakerTransformSettings.of(
                definition, executionParameters(URI.create(container + "/execution-parameters"), ended));
        return new SageMakerTransformRun(job,
                S3Uri.parse(definition.at("/TransformInput/DataSource/S3DataSource/S3Uri").asString()),
                S3Uri.parse(definition.at("/TransformOutput/S3OutputPath").asString()),
                settings, URI.create(container + "/invocations"), ended, s3Service, httpClient).transform();
    }

    /** What the container wants for the parameters the request leaves out; a missing node when it does not say. */
    private JsonNode executionParameters(URI uri, CompletableFuture<?> ended) throws InterruptedException {
        CompletableFuture<HttpResponse<byte[]>> answer = httpClient.sendAsync(
                HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        try {
            CompletableFuture.anyOf(answer, ended).get(EXECUTION_PARAMETERS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (answer.isDone() && answer.join().statusCode() == 200) {
                return mapper.readTree(answer.join().body());
            }
        } catch (TimeoutException | ExecutionException | JacksonException e) {
            LOG.debugv("No execution parameters from {0}: {1}", uri, e.getMessage());
        } finally {
            answer.cancel(true);
        }
        return MissingNode.getInstance();
    }

    private String exitReason(String containerId, CompletableFuture<Integer> exited) {
        try {
            return SageMakerJobSupport.exitedReason(lifecycleManager, containerId, exited.join());
        } catch (CompletionException e) {
            return SageMakerJobSupport.reason("The container of the transform job was lost: ",
                    SageMakerTransformRun.messageOf(e.getCause()));
        }
    }

    private ContainerSpec spec(SageMakerTransformJob job, Map<String, Object> primaryContainer, JsonNode definition) {
        String image = ecrRegistryManager.rewriteImageUri(
                SageMakerEndpointManager.string(primaryContainer.get("Image")));
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                SageMakerJobSupport.SERVICE, job.transformJobName, job.accountId, job.region));
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        labels.put(RUN_LABEL, generation());
        List<String> env = SageMakerModelContainers.servingEnvironment(
                config, containerDetector, job.region,
                SageMakerEndpointManager.map(primaryContainer.get("Environment")),
                jobAndBatchEnvironment(definition));
        return SageMakerModelContainers.servingContainer(
                containerBuilder, config, image,
                ContainerStorageHelper.dockerName(config,
                        "sagemaker-transform-" + job.transformJobName + "-" + job.runId),
                env, primaryContainer, labels).build();
    }

    /** The last three are only passed when the request sets them, as the container contract says. */
    private static Map<String, String> jobAndBatchEnvironment(JsonNode definition) {
        Map<String, String> env = new LinkedHashMap<>(JsonNodes.asTextMap(definition.path("Environment")));
        env.put("SAGEMAKER_BATCH", "true");
        if (definition.has("MaxPayloadInMB")) {
            env.put("SAGEMAKER_MAX_PAYLOAD_IN_MB", Integer.toString(definition.path("MaxPayloadInMB").asInt()));
        }
        if (definition.has("BatchStrategy")) {
            env.put("SAGEMAKER_BATCH_STRATEGY", SageMakerTransformSettings.strategy(definition).name());
        }
        if (definition.has("MaxConcurrentTransforms")) {
            env.put("SAGEMAKER_MAX_CONCURRENT_TRANSFORMS",
                    Integer.toString(definition.path("MaxConcurrentTransforms").asInt()));
        }
        return env;
    }

    private static String launchId(SageMakerTransformJob job) {
        return job.accountId + "/" + job.runId;
    }
}
