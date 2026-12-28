package io.floci.aws.services.amplifyuibuilder;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerCommands;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RunLabelledContainers;
import io.floci.aws.core.common.docker.StreamingDocker;
import io.floci.aws.services.amplifyuibuilder.model.CodegenJob;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Renders an environment's components, forms and themes as React code with the generator AWS publishes
 * (github.com/aws-amplify/amplify-codegen-ui), in a Node container of its own for each job. The container installs the
 * generator from the npm registry.
 */
@ApplicationScoped
public class AmplifyUiCodeGenerator implements ContainerTeardown, AccountPurgeable {

    static final String GENERATOR = "@aws-amplify/codegen-ui-react@2.20.8";
    /** The label naming the Floci process that created a container. */
    static final String RUN_LABEL = FlociLabels.key("amplifyuibuilder.run");

    private static final Logger LOG = Logger.getLogger(AmplifyUiCodeGenerator.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Duration TIMEOUT = Duration.ofMinutes(10);
    /** How many containers render at once; the other jobs wait and stay in progress. */
    private static final int RENDERINGS_AT_ONCE = 4;
    private static final String STOPPED = "The code generation was stopped.";
    private static final String FOLDER = "/tmp";
    private static final String SCRIPT = "render.js";
    private static final String INPUT = "input.json";
    private static final String RESULT = "/tmp/floci-codegen/result.json";
    private static final List<String> COMMANDS = List.of(
            "mkdir /tmp/floci-codegen",
            "mv /tmp/" + SCRIPT + " /tmp/" + INPUT + " /tmp/floci-codegen/",
            "cd /tmp/floci-codegen",
            // The peers are React itself, which the generator only writes the imports of.
            "npm install --ignore-scripts --no-audit --no-fund --omit=peer " + GENERATOR,
            "node " + SCRIPT + " " + INPUT + " " + RESULT);

    private final DockerClient dockerClient;
    private final DockerClient streamingDockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final RunLabelledContainers runContainers;
    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private final Semaphore renderings = new Semaphore(RENDERINGS_AT_ONCE);

    @Inject
    public AmplifyUiCodeGenerator(DockerClient dockerClient, @StreamingDocker DockerClient streamingDockerClient,
                                  ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                  EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.streamingDockerClient = streamingDockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.runContainers = new RunLabelledContainers(lifecycleManager, config, AmplifyUiBuilderService.SERVICE,
                RUN_LABEL, LOG);
    }

    /** One rendering. {@code containerId} is null until its container runs. */
    static final class Running {
        private final String accountId;
        private final AtomicBoolean stop = new AtomicBoolean();
        private volatile String containerId;

        private Running(String accountId) {
            this.accountId = accountId;
        }
    }

    /**
     * What the generator made of {@code input}: {@code output}, a list of a {@code schemaName} and a {@code fileName}
     * with the file's {@code content} or the {@code error} it met, and {@code dependencies}.
     *
     * @throws IOException when nothing could be rendered, with the reason
     */
    JsonNode render(CodegenJob job, JsonNode input) throws IOException {
        Running rendering = new Running(job.accountId());
        running.put(job.id(), rendering);
        try {
            renderings.acquire();
        } catch (InterruptedException e) {
            running.remove(job.id());
            Thread.currentThread().interrupt();
            throw new IOException("The code generation was interrupted.", e);
        }
        try {
            // One that was stopped while it waited needs no container.
            if (rendering.stop.get()) {
                throw new IOException(STOPPED);
            }
            return renderInContainer(job, input, rendering);
        } finally {
            renderings.release();
            running.remove(job.id());
        }
    }

    JsonNode renderInContainer(CodegenJob job, JsonNode input, Running rendering) throws IOException {
        Path work = Files.createTempDirectory("floci-amplify-codegen-");
        Path script = work.resolve(SCRIPT);
        Path sent = work.resolve(INPUT);
        try {
            Files.write(script, script());
            Files.write(sent, MAPPER.writeValueAsBytes(input));
            runContainers.removeLeftovers();
            String containerId = lifecycleManager.createAndStart(container(job)).containerId();
            rendering.containerId = containerId;
            RetryingTarCopier.copyFile(dockerClient, containerId, FOLDER, SCRIPT, script, 0644);
            RetryingTarCopier.copyFile(dockerClient, containerId, FOLDER, INPUT, sent, 0644);
            ContainerCommands.Result result = ContainerCommands.run(dockerClient, streamingDockerClient, containerId,
                    FOLDER, List.of(), COMMANDS, TIMEOUT, rendering.stop, null);
            if (result.stopped()) {
                throw new IOException(STOPPED);
            }
            if (result.timedOut()) {
                throw new IOException("The code generation took longer than " + TIMEOUT.toMinutes() + " minutes.");
            }
            if (result.failed()) {
                throw new IOException(result.errorMessage());
            }
            return MAPPER.readTree(ContainerFiles.read(dockerClient, containerId, RESULT)
                    .orElseThrow(() -> new IOException("The generator wrote no result.")));
        } finally {
            remove(rendering);
            Files.deleteIfExists(script);
            Files.deleteIfExists(sent);
            Files.deleteIfExists(work);
        }
    }

    /** Whether the job renders, or waits for its turn to. */
    boolean isRunning(String jobId) {
        return running.containsKey(jobId);
    }

    void stopAll() {
        running.values().forEach(this::stop);
    }

    @Override
    public void purgeAccount(String accountId) {
        running.values().stream().filter(rendering -> rendering.accountId.equals(accountId)).forEach(this::stop);
    }

    @Override
    public void stopManagedContainers() {
        stopAll();
    }

    /** Removing the container is what ends the command that runs in it. */
    private void stop(Running rendering) {
        rendering.stop.set(true);
        remove(rendering);
    }

    private void remove(Running rendering) {
        String containerId = rendering.containerId;
        if (containerId == null) {
            return;
        }
        try {
            lifecycleManager.stopAndRemove(containerId, null);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the container {0} of an Amplify code generation", containerId);
        }
    }

    private ContainerSpec container(CodegenJob job) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                AmplifyUiBuilderService.SERVICE, job.id(), job.accountId(), job.region()));
        labels.putAll(runContainers.labels());
        return containerBuilder.newContainer(config.services().amplifyuibuilder().codegenImage())
                .withEntrypoint(List.of("sh", "-c"))
                .withCmd(List.of("tail -f /dev/null"))
                .withDockerNetwork(config.services().amplifyuibuilder().dockerNetwork())
                .withInit()
                .withLogRotation()
                .withLabels(labels)
                .build();
    }

    private static byte[] script() throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream("amplifyuibuilder/" + SCRIPT)) {
            if (in == null) {
                throw new IllegalStateException("amplifyuibuilder/" + SCRIPT + " is missing from the classpath");
            }
            return in.readAllBytes();
        }
    }
}
