package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.exception.ConflictException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExitWatcher;
import io.floci.aws.core.common.docker.ContainerLaunches;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.sagemaker.model.SageMakerProcessingJob;
import io.floci.core.docker.FlociLabels;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.Closeable;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * Runs each processing job in a container of its own and reports how it ended. A job is told apart by its run, not by
 * its name, so a job created after a reset never meets the container or the stop of an earlier one of its name.
 */
@ApplicationScoped
public class SageMakerProcessingRunner extends SageMakerContainerRunner {

    private static final Logger LOG = Logger.getLogger(SageMakerProcessingRunner.class);

    /** The name SageMaker gives the first host of a job. */
    static final String HOST = SageMakerJobSupport.HOST;
    /** The generation that created the container, which no other SageMaker container has. */
    static final String RUN_LABEL = FlociLabels.key("sagemaker.processing.run");
    private static final String LOG_GROUP = "/aws/sagemaker/ProcessingJobs";

    private final ContainerBuilder containerBuilder;
    private final ContainerLogStreamer logStreamer;
    private final LaunchedContainerAwsEnv awsEnv;
    private final SageMakerProcessingFiles files;
    private final SageMakerGpuResolver gpuResolver;
    private final EcrRegistryManager ecrRegistryManager;
    private final ObjectMapper mapper;

    @Inject
    public SageMakerProcessingRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                     ContainerLogStreamer logStreamer, LaunchedContainerAwsEnv awsEnv,
                                     SageMakerProcessingFiles files, SageMakerGpuResolver gpuResolver,
                                     EcrRegistryManager ecrRegistryManager, EmulatorConfig config,
                                     ObjectMapper mapper) {
        super(lifecycleManager, config, RUN_LABEL, LOG);
        this.containerBuilder = containerBuilder;
        this.logStreamer = logStreamer;
        this.awsEnv = awsEnv;
        this.files = files;
        this.gpuResolver = gpuResolver;
        this.ecrRegistryManager = ecrRegistryManager;
        this.mapper = mapper;
    }

    /**
     * How a run ended.
     *
     * @param halted the run ended because it was told to, by a stop, a reset, a purge or a shutdown
     */
    record Outcome(boolean halted, String status, String exitMessage, String failureReason) {
        static Outcome halted(String exitMessage) {
            return new Outcome(true, SageMakerJobSupport.STOPPED, exitMessage, null);
        }

        static Outcome completed(String exitMessage) {
            return new Outcome(false, SageMakerJobSupport.COMPLETED, exitMessage, null);
        }

        static Outcome outOfTime(String exitMessage) {
            return new Outcome(false, SageMakerJobSupport.STOPPED, exitMessage, null);
        }

        static Outcome failed(String exitMessage, String reason) {
            return new Outcome(false, SageMakerJobSupport.FAILED, exitMessage, reason);
        }
    }

    /**
     * Runs {@code job} on a worker. A stop that comes before the worker starts is not lost.
     *
     * @throws RejectedExecutionException when a teardown has the runner shut down, and the job has no run
     */
    void runAsync(SageMakerProcessingJob job, SageMakerProcessingService service) {
        submitRun(launchId(job), launch -> service.jobEnded(job, run(job, service, launch)));
    }

    /** Asks the run of {@code job} to stop. The run stops its container and reports the end. */
    void stop(SageMakerProcessingJob job) {
        stopLaunch(launchId(job));
    }

    private Outcome run(SageMakerProcessingJob job, SageMakerProcessingService service,
                        ContainerLaunches.Launch launch) {
        JsonNode definition = mapper.valueToTree(job.definition);
        Closeable logs = null;
        try {
            removeLeftovers();
            if (launch.stopRequested()) {
                return Outcome.halted(null);
            }
            ContainerSpec spec = spec(job, definition);
            String containerId = lifecycleManager.create(spec);
            launch.started(containerId);
            if (launch.stopRequested()) {
                return Outcome.halted(null);
            }
            files.stage(job, containerId, launch::stopRequested);
            if (launch.stopRequested()) {
                return Outcome.halted(null);
            }
            lifecycleManager.startCreated(containerId, spec);
            long startedAt = System.nanoTime();
            if (!service.jobStarted(job)) {
                return Outcome.halted(null);
            }
            logs = logStreamer.attachForAccount(job.accountId, containerId, LOG_GROUP,
                    SageMakerJobSupport.logStreamName(job.processingJobName, job.creationTime),
                    job.region, SageMakerJobSupport.SERVICE + ":" + job.processingJobName);
            return awaitEnd(job, containerId, launch, startedAt, maxRuntime(definition));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.halted(null);
        } catch (RuntimeException e) {
            if (launch.stopRequested()) {
                return Outcome.halted(null);
            }
            LOG.warnv(e, "SageMaker processing job {0} could not run", job.processingJobName);
            return Outcome.failed(null, SageMakerJobSupport.reason("", String.valueOf(e.getMessage())));
        } finally {
            finishLaunch(launchId(job), launch, logs);
        }
    }

    /** Waits for the first of a stop, the exit of the container and the end of its time, and stops it if it runs. */
    private Outcome awaitEnd(SageMakerProcessingJob job, String containerId, ContainerLaunches.Launch launch,
                             long startedAt, Duration maxRuntime) throws InterruptedException {
        CompletableFuture<Integer> exit = new CompletableFuture<>();
        ContainerExitWatcher.watch(lifecycleManager.getDockerClient(), lifecycleManager.getStreamingDockerClient(),
                containerId, exit::complete, exit::completeExceptionally);
        try {
            CompletableFuture.anyOf(launch.stopRequest(), exit)
                    .get(startedAt + maxRuntime.toNanos() - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expected) {
            LOG.infov("Processing job {0} passed its MaxRuntimeInSeconds", job.processingJobName);
            return Outcome.outOfTime(stopForMessage(containerId));
        } catch (ExecutionException e) {
            throw new IllegalStateException("The container of the processing job was lost: "
                    + e.getCause().getMessage(), e.getCause());
        }
        return launch.stopRequested() ? Outcome.halted(stopForMessage(containerId))
                : exited(job, containerId, launch, exit.join());
    }

    private Outcome exited(SageMakerProcessingJob job, String containerId, ContainerLaunches.Launch launch,
                           int exitCode) {
        String message;
        try {
            message = files.exitMessage(containerId).orElse(null);
        } catch (IllegalArgumentException e) {
            return Outcome.failed(null, e.getMessage());
        }
        if (exitCode != 0) {
            return Outcome.failed(message, SageMakerJobSupport.exitedReason(lifecycleManager, containerId, exitCode));
        }
        try {
            files.upload(job, containerId, launch::stopRequested);
        } catch (IOException | RuntimeException e) {
            if (launch.stopRequested()) {
                return Outcome.halted(message);
            }
            LOG.warnv(e, "Could not upload the outputs of processing job {0}", job.processingJobName);
            return Outcome.failed(message, SageMakerJobSupport.reason("", String.valueOf(e.getMessage())));
        }
        return Outcome.completed(message);
    }

    /** Stops the container and returns the exit message it left, which a stop must not fail for. */
    private String stopForMessage(String containerId) {
        lifecycleManager.stop(containerId, SageMakerJobSupport.STOP_TIMEOUT_SECONDS);
        try {
            return files.exitMessage(containerId).orElse(null);
        } catch (ConflictException expected) {
            LOG.debugv("Container {0} is being removed: {1}", containerId, expected.getMessage());
            return null;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not read the exit message of container {0}", containerId);
            return null;
        }
    }

    /** An entrypoint or arguments that the request leaves out are the image's, so they are left unset. */
    private ContainerSpec spec(SageMakerProcessingJob job, JsonNode definition) {
        JsonNode application = definition.path("AppSpecification");
        ContainerBuilder.Builder builder = containerBuilder
                .newContainer(ecrRegistryManager.rewriteImageUri(
                        SageMakerService.text(application, "ImageUri")))
                .withName(ContainerStorageHelper.dockerName(config,
                        "sagemaker-processing-" + job.processingJobName + "-" + job.runId))
                .withEnv(environment(job, definition))
                .withDockerNetwork(config.services().sagemaker().dockerNetwork())
                .withHostDockerInternalOnLinux()
                .withEmbeddedDns()
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        SageMakerJobSupport.SERVICE, job.processingJobName, job.accountId, job.region))
                .withLabels(Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                        RUN_LABEL, generation()));
        if (application.has("ContainerEntrypoint")) {
            builder.withEntrypoint(JsonNodes.asTexts(application.path("ContainerEntrypoint")));
        }
        if (application.has("ContainerArguments")) {
            builder.withCmd(JsonNodes.asTexts(application.path("ContainerArguments")));
        }
        gpuResolver.applyTo(builder, SageMakerProcessingService.selectedInstanceType(definition), 1);
        return builder.build();
    }

    /** The variables of the request, then the ones Floci sets, which win as they do in a training container. */
    private List<String> environment(SageMakerProcessingJob job, JsonNode definition) {
        Map<String, String> env = JsonNodes.asTextMap(definition.path("Environment"));
        List<String> floci = awsEnv.sdkBaselineEnv(job.region, Optional.empty(), Optional.empty(), job.accountId);
        floci.forEach(variable -> env.remove(variable.substring(0, variable.indexOf('='))));
        return Stream.concat(env.entrySet().stream().map(variable -> variable.getKey() + "=" + variable.getValue()),
                floci.stream()).toList();
    }

    private static Duration maxRuntime(JsonNode definition) {
        return Duration.ofSeconds(JsonNodes.longValue(
                definition.path("StoppingCondition").path("MaxRuntimeInSeconds")));
    }

    private static String launchId(SageMakerProcessingJob job) {
        return job.accountId + "/" + job.runId;
    }
}
