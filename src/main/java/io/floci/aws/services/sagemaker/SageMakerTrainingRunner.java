package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.command.LogContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

@ApplicationScoped
public class SageMakerTrainingRunner implements ContainerTeardown, Resettable {
    private static final Logger LOG = Logger.getLogger(SageMakerTrainingRunner.class);
    private static final String LOG_GROUP = "/aws/sagemaker/TrainingJobs";
    private static final String FAILURE_FILE = "/opt/ml/output/failure";
    private static final int FAILURE_REASON_MAX_CHARACTERS = 1024;
    // A UTF-8 character takes at most four bytes, so these always hold the characters a reason keeps.
    private static final int FAILURE_FILE_MAX_BYTES = 4 * FAILURE_REASON_MAX_CHARACTERS;
    // How long SageMaker lets a container it stops save its model after SIGTERM.
    private static final int STOP_TIMEOUT_SECONDS = 120;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final S3Service s3Service;
    private final ObjectMapper mapper;
    private final SageMakerGpuResolver gpuResolver;
    // Replaced by afterReset() after a state reset, whose container teardown shuts this pool down.
    private volatile ExecutorService executor = Executors.newCachedThreadPool();
    // The container of each running job, by the job's ARN.
    private final ConcurrentHashMap<String, String> containers = new ConcurrentHashMap<>();
    // ARNs of the jobs StopTrainingJob was called for. Their run stops the container and ends the job
    // as Stopped, whatever exit code the container leaves.
    private final Set<String> stopRequested = ConcurrentHashMap.newKeySet();

    @Inject
    public SageMakerTrainingRunner(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                   ContainerLogStreamer logStreamer, EmulatorConfig config,
                                   ContainerDetector containerDetector, S3Service s3Service, ObjectMapper mapper,
                                   SageMakerGpuResolver gpuResolver) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.config = config;
        this.containerDetector = containerDetector;
        this.s3Service = s3Service;
        this.mapper = mapper;
        this.gpuResolver = gpuResolver;
    }

    public void runAsync(TrainingJobResource job, SageMakerService service) {
        runAsync(job, service, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    void runAsync(TrainingJobResource job, SageMakerService service, long backoffMillis) {
        executor.submit(() -> run(job, service, backoffMillis));
    }

    private void run(TrainingJobResource job, SageMakerService service, long backoffMillis) {
        String containerId = null;
        Closeable logs = null;
        try {
            String image = SageMakerEndpointManager.string(job.algorithmSpecification.get("TrainingImage"));
            String name = containerName(config, job);
            lifecycleManager.removeIfExists(name);
            ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                    .withName(name)
                    .withEnv(environment(job))
                    .withDockerNetwork(config.services().sagemaker().dockerNetwork())
                    .withHostDockerInternalOnLinux()
                    .withEmbeddedDns()
                    .withLogRotation()
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                            "sagemaker", job.trainingJobName, job.accountId, job.region));
            SageMakerEndpointManager.applyEntrypoint(builder, job.algorithmSpecification, "train");
            // Throws when the requested instance type asks for hardware this host cannot
            // stand in for, so the job fails with a reason rather than quietly training
            // on CPU and producing an artifact that looks legitimate.
            gpuResolver.applyTo(builder, instanceType(job), instanceCount(job));
            ContainerSpec spec = builder.build();
            containerId = lifecycleManager.create(spec);
            containers.put(job.trainingJobArn, containerId);
            job.containerId = containerId;
            // Staging can take longer than training. Record the ID before the first upload.
            if (!service.updateTrainingJob(job)) {
                lifecycleManager.stopAndRemove(containerId, null);
                containers.remove(job.trainingJobArn, containerId);
                return;
            }
            if (finishIfStopped(containerId, job, service)) {
                return;
            }
            copyTrainingInput(containerId, job, backoffMillis);
            if (finishIfStopped(containerId, job, service)) {
                return;
            }
            lifecycleManager.startCreated(containerId, spec);
            boolean trainingStarted = updateState(job, service, () -> {
                if (stopRequested.contains(job.trainingJobArn)) {
                    return false;
                }
                long trainingStart = System.currentTimeMillis();
                job.trainingStartTime = trainingStart;
                job.recordSecondaryStatus("Training", trainingStart, null);
                return true;
            });
            if (!trainingStarted && finishIfStopped(containerId, job, service)) {
                return;
            }
            logs = logStreamer.attachForAccount(job.accountId, containerId, LOG_GROUP,
                    job.trainingJobName + "/algo-1", job.region, "sagemaker:" + job.trainingJobName);
            Integer exit = waitForExit(containerId, job);
            if (exit == null && !lifecycleManager.stop(containerId, STOP_TIMEOUT_SECONDS)) {
                throw new IllegalStateException("Could not stop the training container");
            }
            if (exit == null || exit == 0) {
                if (exit != null) {
                    updateState(job, service, () -> {
                        if (stopRequested.contains(job.trainingJobArn)) {
                            return false;
                        }
                        job.recordSecondaryStatus("Uploading", System.currentTimeMillis(), null);
                        return true;
                    });
                }
                job.modelArtifactsS3ModelArtifacts = uploadModelArtifacts(containerId, job);
                lifecycleManager.stopAndRemove(containerId, logs);
                if (exit == null) {
                    finish(job, service, "Stopped", "MaxRuntimeExceeded", null);
                } else {
                    finish(job, service, "Completed", "Completed", null);
                }
            } else {
                String failure = readFailure(containerId, exit);
                lifecycleManager.stopAndRemove(containerId, logs);
                finish(job, service, "Failed", "Failed", failure);
            }
        } catch (Exception e) {
            LOG.warnv("SageMaker training job {0} failed: {1}", job.trainingJobName, e.getMessage());
            if (containerId != null) {
                lifecycleManager.stopAndRemove(containerId, logs);
            }
            finish(job, service, "Failed", "Failed", e.getMessage());
            if (e instanceof InterruptedException) {
                // Interrupted by a teardown's shutdownNow(): keep the flag for the pool thread.
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean finishIfStopped(String containerId, TrainingJobResource job, SageMakerService service) {
        if (!stopRequested.contains(job.trainingJobArn)) {
            return false;
        }
        lifecycleManager.stopAndRemove(containerId, null);
        finish(job, service, "Stopped", "Stopped", null);
        return true;
    }

    /**
     * The job's container name. A job is identified by its account, Region and name, so jobs of the same name in
     * two accounts or Regions get containers of their own.
     */
    static String containerName(EmulatorConfig config, TrainingJobResource job) {
        return ContainerStorageHelper.resourceName(config, "sagemaker-training", null, job.trainingJobName,
                job.accountId, job.region);
    }

    /**
     * Records how a run ended. It holds the service's lock, as StopTrainingJob does, so a stop is
     * either seen here or finds the job already in its terminal state.
     */
    private void finish(TrainingJobResource job, SageMakerService service, String status, String secondaryStatus,
                        String failureReason) {
        containers.remove(job.trainingJobArn);
        updateState(job, service, () -> {
            boolean stopped = stopRequested.remove(job.trainingJobArn);
            String resolvedStatus = stopped ? "Stopped" : status;
            String resolvedSecondary = stopped ? "Stopped" : secondaryStatus;
            String resolvedReason = stopped ? null : failureReason;
            long end = System.currentTimeMillis();
            job.trainingJobStatus = resolvedStatus;
            job.failureReason = resolvedReason;
            job.trainingEndTime = end;
            job.recordSecondaryStatus(resolvedSecondary, end, resolvedReason);
            return true;
        });
    }

    /** Records a worker transition under the same lock as StopTrainingJob. */
    private static boolean updateState(TrainingJobResource job, SageMakerService service, BooleanSupplier change) {
        boolean changed;
        synchronized (service) {
            long admittedIn = service.eventAdmissionGeneration();
            String previousStatus = job.trainingJobStatus;
            String previousSecondaryStatus = job.secondaryStatus;
            changed = change.getAsBoolean();
            if (changed && service.updateTrainingJob(job)) {
                service.queueTrainingStateChange(job, previousStatus, previousSecondaryStatus, admittedIn);
            }
        }
        return changed;
    }

    /** Asks the job's run to stop its container, save the model and end the job. */
    public void stop(TrainingJobResource job) {
        stopRequested.add(job.trainingJobArn);
    }

    record InterruptedContainer(String accountId, String key, String id) {
    }

    // A single background task bounds Docker work and keeps startup independent of stop timeouts.
    void cleanupAfterRestart(List<InterruptedContainer> pending, SageMakerService service) {
        executor.execute(() -> {
            for (InterruptedContainer container : pending) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (lifecycleManager.stopAndConfirmRemoved(container.id(), null, 5, false)) {
                    service.confirmTrainingCleanup(container);
                }
            }
        });
    }

    @Override
    public synchronized void stopManagedContainers() {
        containers.forEach((arn, id) -> lifecycleManager.stopAndRemove(id, null));
        containers.clear();
        executor.shutdownNow();
    }

    @Override
    public synchronized void clear() {
        stopRequested.clear();
    }

    /**
     * Runs at the end of every state reset, never on shutdown. The teardown shut the worker
     * pool down, so without a new one every later CreateTrainingJob would be rejected until
     * the emulator restarted. This hook rather than {@code clear()} because the controller
     * runs it even when the storage wipe or another service's {@code clear()} threw, and a
     * failed reset must not leave the pool terminated for good.
     */
    @Override
    public synchronized void afterReset() {
        if (executor.isShutdown()) {
            executor = Executors.newCachedThreadPool();
        }
    }

    boolean acceptsWork() {
        return !executor.isShutdown();
    }

    /** The variables of the request, then the ones Floci sets, which keep their value when the request names one too. */
    private List<String> environment(TrainingJobResource job) {
        Map<String, String> env = new LinkedHashMap<>(job.environment);
        env.put("TRAINING_JOB_NAME", job.trainingJobName);
        env.put("TRAINING_JOB_ARN", job.trainingJobArn);
        env.put("SAGEMAKER_REGION", job.region);
        env.put("AWS_REGION", job.region);
        env.put("AWS_DEFAULT_REGION", job.region);
        env.put("AWS_ACCESS_KEY_ID", "test");
        env.put("AWS_SECRET_ACCESS_KEY", "test");
        env.put("AWS_SESSION_TOKEN", "test");
        String endpoint = "http://" + resolveEndpointHostname() + ":" + config.port();
        env.put("AWS_ENDPOINT_URL", endpoint);
        env.put("FLOCI_ENDPOINT", endpoint);
        return env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList();
    }

    private String resolveEndpointHostname() {
        return containerDetector.isRunningInContainer() ? config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX) : "host.docker.internal";
    }

    void copyTrainingInput(String containerId, TrainingJobResource job, long backoffMillis) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
            for (String path : List.of("opt/ml/model/", "opt/ml/output/")) {
                TarArchiveEntry directory = new TarArchiveEntry(path);
                directory.setMode(0755);
                tar.putArchiveEntry(directory);
                tar.closeArchiveEntry();
            }
            SageMakerEndpointManager.addFile(tar, "opt/ml/input/config/hyperparameters.json",
                    mapper.writeValueAsBytes(job.hyperParameters));
            SageMakerEndpointManager.addFile(tar, "opt/ml/input/config/resourceconfig.json",
                    "{\"current_host\":\"algo-1\",\"hosts\":[\"algo-1\"]}".getBytes(StandardCharsets.UTF_8));
            SageMakerEndpointManager.addFile(tar, "opt/ml/input/config/inputdataconfig.json",
                    mapper.writeValueAsBytes(inputDataConfig(job.inputDataConfig)));
            for (Map<String, Object> channel : job.inputDataConfig) {
                copyChannelObjects(tar, job, channel);
            }
        }
        byte[] tarData = out.toByteArray();
        RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/",
                "sagemaker-training-input", stream -> stream.write(tarData),
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    private Map<String, Object> inputDataConfig(List<Map<String, Object>> channels) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map<String, Object> c : channels) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("ContentType", c.getOrDefault("ContentType", "application/octet-stream"));
            value.put("TrainingInputMode", c.getOrDefault("TrainingInputMode", "File"));
            out.put(String.valueOf(c.get("ChannelName")), value);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private void copyChannelObjects(TarArchiveOutputStream tar, TrainingJobResource job,
                                    Map<String, Object> channel) throws Exception {
        String channelName = String.valueOf(channel.get("ChannelName"));
        Object dataSource = channel.get("DataSource");
        if (!(dataSource instanceof Map<?, ?> ds)) {
            return;
        }
        Object s3 = ds.get("S3DataSource");
        if (!(s3 instanceof Map<?, ?> s3ds)) {
            return;
        }
        String s3Uri = String.valueOf(s3ds.get("S3Uri"));
        S3Uri uri = S3Uri.parse(s3Uri);
        String prefix = uri.key().isBlank() ? "" : uri.key();
        Set<String> paths = new HashSet<>();
        // S3Service scans and sorts the entire prefix before applying the limit on each call.
        List<S3Object> objects = RequestScopes.callAsService(job.accountId, job.region,
                () -> s3Service.listObjects(uri.bucket(), prefix, null, Integer.MAX_VALUE));
        for (S3Object object : objects) {
            String relative = safeRelativePath(relativeToPrefix(prefix, object.getKey()));
            if (relative == null || relative.isBlank()) {
                continue;
            }
            if (!paths.add(relative)) {
                throw new IllegalArgumentException("Multiple S3 objects map to training input "
                        + channelName + "/" + relative);
            }
            S3Object full = RequestScopes.callAsService(job.accountId, job.region,
                    () -> s3Service.getObject(uri.bucket(), object.getKey()));
            SageMakerEndpointManager.addFile(tar, "opt/ml/input/data/" + channelName + "/" + relative, full.getData());
        }
    }

    /**
     * The part of an object key below the channel's S3 prefix, preserving any subdirectory
     * structure instead of flattening every object to its basename (which loses structure and
     * collides same-named objects in different "folders" under the prefix).
     */
    static String relativeToPrefix(String prefix, String key) {
        if (prefix.isBlank()) {
            return key;
        }
        String folder = prefix.endsWith("/") ? prefix : prefix + "/";
        if (key.startsWith(folder)) {
            return key.substring(folder.length());
        }
        // The prefix matched key without a folder boundary (e.g. prefix "input" matching
        // "input.csv" itself, or a same-named sibling key equal to the prefix): fall back to
        // the basename rather than a key that still carries the shared prefix.
        return key.equals(prefix) || key.startsWith(prefix)
                ? key.substring(key.lastIndexOf('/') + 1)
                : key;
    }

    /** Rejects an absolute path or one that escapes the channel directory via "..". */
    static String safeRelativePath(String relative) {
        Path normalized = Path.of(relative).normalize();
        if (normalized.isAbsolute() || normalized.startsWith("..") || normalized.toString().equals("..")) {
            return null;
        }
        return normalized.toString();
    }

    /** The container's exit code, or null when it still runs at the time limit or at a requested stop. */
    private Integer waitForExit(String containerId, TrainingJobResource job) throws InterruptedException {
        Duration timeout = timeout(job);
        long deadline = timeout.isZero() ? Long.MAX_VALUE : System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline && !stopRequested.contains(job.trainingJobArn)) {
            Integer exit = getExitCodeIfStopped(containerId);
            if (exit != null) {
                return exit;
            }
            Thread.sleep(500);
        }
        return getExitCodeIfStopped(containerId);
    }

    private Integer getExitCodeIfStopped(String containerId) {
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec();
            if (Boolean.TRUE.equals(inspect.getState().getRunning())) {
                return null;
            }
            Long exit = inspect.getState().getExitCodeLong();
            return exit == null ? 0 : exit.intValue();
        } catch (NotFoundException e) {
            return 1;
        }
    }

    private static String instanceType(TrainingJobResource job) {
        return SageMakerEndpointManager.string(job.resourceConfig.get("InstanceType"));
    }

    /** Absent or unparseable means one, matching how a single-instance job is described. */
    private static int instanceCount(TrainingJobResource job) {
        Object value = job.resourceConfig.get("InstanceCount");
        return value instanceof Number n ? n.intValue() : 1;
    }

    private Duration timeout(TrainingJobResource job) {
        Object value = job.stoppingCondition.get("MaxRuntimeInSeconds");
        if (value instanceof Number n) {
            return Duration.ofSeconds(n.longValue());
        }
        return Duration.ZERO;
    }

    private String uploadModelArtifacts(String containerId, TrainingJobResource job) throws Exception {
        byte[] data = modelTarGz(containerId);
        S3Uri out = S3Uri.parse(String.valueOf(job.outputDataConfig.get("S3OutputPath")));
        String prefix = out.key().isBlank() ? "" : (out.key().endsWith("/") ? out.key() : out.key() + "/");
        String key = prefix + job.trainingJobName + "/output/model.tar.gz";
        RequestScopes.callAsService(job.accountId, job.region,
                () -> s3Service.putObject(out.bucket(), key, data, "application/x-tar", Map.of()));
        return "s3://" + out.bucket() + "/" + key;
    }

    private byte[] modelTarGz(String containerId) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(out);
             TarArchiveOutputStream tarOut = new TarArchiveOutputStream(gz);
             InputStream dockerTar = lifecycleManager.getDockerClient().copyArchiveFromContainerCmd(containerId, "/opt/ml/model").exec();
             TarArchiveInputStream tarIn = new TarArchiveInputStream(dockerTar)) {
            TarArchiveEntry e;
            String prefix = null;
            while ((e = tarIn.getNextEntry()) != null) {
                if (!tarIn.canReadEntryData(e) || e.isDirectory()) continue;
                String name = e.getName();
                if (prefix == null) {
                    int slash = name.indexOf('/');
                    prefix = slash >= 0 ? name.substring(0, slash + 1) : "";
                }
                if (!prefix.isBlank() && name.startsWith(prefix)) {
                    name = name.substring(prefix.length());
                }
                if (!name.isBlank()) {
                    SageMakerEndpointManager.addFile(tarOut, name, tarIn.readAllBytes());
                }
            }
        }
        return out.toByteArray();
    }

    /** What the algorithm wrote to its failure file, or the end of its log where it left none. */
    String readFailure(String containerId, int exitCode) {
        String description = readFailureFile(containerId);
        return description.isBlank() ? readFailureLog(containerId, exitCode) : description;
    }

    /** The first 1024 characters of the failure file; blank where there is none or it cannot be read. */
    private String readFailureFile(String containerId) {
        try {
            String text = ContainerFiles.read(lifecycleManager.getDockerClient(), containerId, FAILURE_FILE,
                    FAILURE_FILE_MAX_BYTES).map(bytes -> new String(bytes, StandardCharsets.UTF_8)).orElse("");
            int characters = Math.min(FAILURE_REASON_MAX_CHARACTERS, text.codePointCount(0, text.length()));
            return text.substring(0, text.offsetByCodePoints(0, characters)).strip();
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the SageMaker training failure file of container {0}: {1}", containerId, e.getMessage());
            return "";
        }
    }

    private String readFailureLog(String containerId, int exitCode) {
        StringBuilder sb = new StringBuilder();
        try {
            lifecycleManager.getDockerClient().logContainerCmd(containerId)
                    .withStdErr(true).withTail(20)
                    .exec(new LogContainerResultCallback() {
                        @Override
                        public void onNext(Frame item) {
                            sb.append(new String(item.getPayload(), StandardCharsets.UTF_8));
                        }
                    }).awaitCompletion(Duration.ofSeconds(2).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            LOG.warnv("Interrupted while reading SageMaker training failure log for container {0}: {1}", containerId, e.getMessage());
            Thread.currentThread().interrupt();
            return "Container exited with code " + exitCode;
        } catch (Exception e) {
            LOG.warnv("Could not read SageMaker training failure log for container {0}: {1}", containerId, e.getMessage());
        }
        String detail = sb.toString().trim();
        return detail.isBlank() ? "Container exited with code " + exitCode : detail;
    }
}
