package io.floci.aws.services.amplify;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerCommands;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RunLabelledContainers;
import io.floci.aws.core.common.docker.StreamingDocker;
import io.floci.aws.services.amplify.RoleCredentials.Access;
import io.floci.aws.services.amplify.RoleCredentials.Role;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * The containers the builds of both generations of Amplify run in: one for each build, which can be stopped from the
 * moment it is accepted, has a limited time, and is removed when the build ends.
 */
@ApplicationScoped
public class BuildContainers implements ContainerTeardown, AccountPurgeable {

    /** The label naming the Floci process that created a build container. */
    static final String RUN_LABEL = FlociLabels.key("amplify.run");
    public static final String FOLDER = "/floci-build";
    public static final String SOURCE = FOLDER + "/source";
    public static final String OUTPUT = FOLDER + "/output";

    private static final Logger LOG = Logger.getLogger(BuildContainers.class);
    private static final String SOURCE_ARCHIVE = "source.tar";
    // One more than a configuration may have, which tells one that is too large.
    private static final int MAX_READ_BYTES = 1024 * 1024 + 1;
    private static final long MAX_LOG_BYTES = 64L * 1024 * 1024;

    private final DockerClient dockerClient;
    /** Carries a build's output, a stream that stays open for as long as the build runs. */
    private final DockerClient streamingDockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final RoleCredentials credentials;
    private final EmulatorConfig config;
    private final RunLabelledContainers runContainers;
    private final Map<String, Build> running = new ConcurrentHashMap<>();

    @Inject
    public BuildContainers(DockerClient dockerClient, @StreamingDocker DockerClient streamingDockerClient,
                           ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                           RoleCredentials credentials, EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.streamingDockerClient = streamingDockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.credentials = credentials;
        this.config = config;
        this.runContainers = new RunLabelledContainers(lifecycleManager, config, "amplify", RUN_LABEL, LOG);
    }

    /** One build, accepted or in progress. {@code containerId} is null until its container runs. */
    public static final class Build {
        private final String accountId;
        // Of its session.
        private final String owner = "amplify-build:" + UUID.randomUUID();
        private final AtomicBoolean stop = new AtomicBoolean();
        private volatile String containerId;
        // Of the worker alone.
        private Duration timeout;
        private long deadline;

        private Build(String accountId) {
            this.accountId = accountId;
        }

        public String containerId() {
            return containerId;
        }

        public boolean stopped() {
            return stop.get();
        }
    }

    /** A build that took longer than it may. */
    public static final class TimedOutException extends IOException {
        private TimedOutException(String message) {
            super(message);
        }
    }

    /** Makes {@code id} a build that can be stopped, which {@link #start} may be long in starting. */
    public void accept(String id, String accountId) {
        running.put(id, new Build(accountId));
    }

    public void forget(String id) {
        running.remove(id);
    }

    /** The build that was accepted as {@code id}. */
    public Build of(String id) {
        return running.get(id);
    }

    /** Stops the build {@code id}, if it is accepted or running. */
    public void stop(String id) {
        Build build = running.get(id);
        if (build != null) {
            stop(build);
        }
    }

    public void stopAll() {
        running.values().forEach(this::stop);
    }

    @Override
    public void purgeAccount(String accountId) {
        running.values().stream().filter(build -> build.accountId.equals(accountId)).forEach(this::stop);
    }

    @Override
    public void stopManagedContainers() {
        for (Build build : List.copyOf(running.values())) {
            build.stop.set(true);
            remove(build);
        }
    }

    private void stop(Build build) {
        build.stop.set(true);
        // Callers hold a Region's lock, which a call to Docker must not keep.
        Thread.ofVirtual().start(() -> kill(build));
    }

    private void kill(Build build) {
        String containerId = build.containerId;
        if (containerId == null) {
            // The build reads its flag before each command, and removes its container on the way out.
            return;
        }
        try {
            dockerClient.killContainerCmd(containerId).exec();
        } catch (NotFoundException | NotModifiedException e) {
            LOG.debugv("The container of a stopped Amplify build is gone already: {0}", e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnv("Could not stop the container {0} of an Amplify build: {1}", containerId, e.getMessage());
        }
    }

    /** Removes the container of a build that ended, if it got one, and ends its session. */
    public void remove(Build build) {
        try {
            if (build.containerId != null) {
                lifecycleManager.stopAndRemove(build.containerId, null);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove the container {0} of an Amplify build: {1}", build.containerId,
                    e.getMessage());
        } finally {
            credentials.takeBack(build.owner);
        }
    }

    /**
     * Starts the container of {@code build}, whose time runs from here on: pulling the image is no part of it.
     *
     * @param role what the build calls AWS as, or null for one that is given no credentials
     */
    public void start(Build build, String image, String resource, String region, Role role, Duration timeout)
            throws IOException {
        if (build.stop.get()) {
            throw stoppedException();
        }
        runContainers.removeLeftovers();
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels("amplify",
                resource, build.accountId, region));
        labels.putAll(runContainers.labels());
        Optional<String> network = config.services().amplify().dockerNetwork();
        Access access = role == null ? new Access(List.of(), null) : credentials.give(build.owner, role,
                build.accountId, region, containerBuilder.resolveDockerNetwork(network));
        ContainerSpec container = containerBuilder.newContainer(image)
                .withEnv(access.environment())
                .withLinkLocalIp(access.linkLocalAddress())
                .withEntrypoint(List.of("sh", "-c"))
                .withCmd(List.of("tail -f /dev/null"))
                .withDockerNetwork(network)
                .withEmbeddedDns()
                .withHostDockerInternalOnLinux()
                .withLogRotation()
                .withLabels(labels)
                .build();
        build.containerId = lifecycleManager.createAndStart(container).containerId();
        build.timeout = timeout;
        build.deadline = System.nanoTime() + timeout.toNanos();
    }

    /** Runs {@code script} in {@code folder} with what is left of the build's time. */
    public void run(Build build, String folder, Map<String, String> variables, String script, Log log)
            throws IOException {
        Duration left = Duration.ofNanos(build.deadline - System.nanoTime());
        if (!left.isPositive()) {
            throw timedOut(build, log);
        }
        List<String> env = variables.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .toList();
        ContainerCommands.Result result = ContainerCommands.run(dockerClient, streamingDockerClient,
                build.containerId, folder, env, List.of(script), left, build.stop, log);
        if (result.stopped()) {
            throw stoppedException();
        }
        if (result.timedOut()) {
            throw timedOut(build, log);
        }
        if (result.failed()) {
            log.line("The build failed: " + result.errorMessage());
            throw new IOException(result.errorMessage());
        }
    }

    private static IOException stoppedException() {
        return new IOException("The build was stopped.");
    }

    private static IOException timedOut(Build build, Log log) {
        String reason = "The build timed out after " + build.timeout.toMinutes() + " minutes.";
        log.line(reason);
        return new TimedOutException(reason);
    }

    /** Copies the files of {@code source} to the folder of the source, by way of an archive in {@code work}. */
    public void copySource(Build build, Path source, Path work, Log log) throws IOException {
        Path archive = work.resolve(SOURCE_ARCHIVE);
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(Files.newOutputStream(archive))) {
            for (Path file : AmplifySiteFiles.filesOf(source)) {
                tar.putArchiveEntry(new TarArchiveEntry(file.toFile(), AmplifySiteFiles.nameOf(source, file)));
                Files.copy(file, tar);
                tar.closeArchiveEntry();
            }
        }
        run(build, "/", Map.of(), "mkdir -p " + SOURCE, log);
        RetryingTarCopier.copyFile(dockerClient, build.containerId, FOLDER, SOURCE_ARCHIVE, archive, 0644);
        run(build, SOURCE, Map.of(), "tar -xf ../" + SOURCE_ARCHIVE + " && rm ../" + SOURCE_ARCHIVE, log);
        Files.delete(archive);
    }

    /** Runs {@code content} as a script that ends at the first command that fails, in the folder of the source. */
    public void runScript(Build build, String name, String content, Map<String, String> variables, Path work,
                           Log output) throws IOException {
        Path script = Files.writeString(work.resolve(name), content);
        RetryingTarCopier.copyFile(dockerClient, build.containerId, FOLDER, name, script, 0644);
        run(build, SOURCE, variables, "exec bash -e " + FOLDER + "/" + name, output);
    }

    public Optional<String> read(String containerId, String path) {
        return ContainerFiles.read(dockerClient, containerId, path, MAX_READ_BYTES)
                .map(content -> new String(content, StandardCharsets.UTF_8));
    }

    /** Copies the files of {@code folder} that are {@code wanted} out of the container. */
    public void copyOutput(String containerId, String folder, Path target, Predicate<Path> wanted,
                            boolean discardPaths) throws IOException {
        try (InputStream archive = dockerClient.copyArchiveFromContainerCmd(containerId, folder).exec();
             TarArchiveInputStream entries = new TarArchiveInputStream(archive)) {
            extract(entries, target, wanted, discardPaths);
        }
    }

    /**
     * Writes the files of {@code entries}, whose names start with the copied folder's own, to {@code site}. With
     * {@code discardPaths} all go to its root, where of two with one name the later stays.
     */
    static void extract(TarArchiveInputStream entries, Path site, Predicate<Path> wanted, boolean discardPaths)
            throws IOException {
        long left = AmplifySiteFiles.MAX_BYTES;
        for (TarArchiveEntry entry = entries.getNextEntry(); entry != null; entry = entries.getNextEntry()) {
            Path name = Path.of(entry.getName());
            if (!entry.isFile() || name.getNameCount() < 2) {
                continue;
            }
            Path relative = name.subpath(1, name.getNameCount());
            Path file = AmplifySiteFiles.inside(site,
                    (discardPaths ? relative.getFileName() : relative).toString());
            if (!wanted.test(relative)) {
                continue;
            }
            left -= entry.getSize();
            if (left < 0) {
                throw new IOException("The files of the build are larger than Amplify allows.");
            }
            Files.createDirectories(file.getParent());
            Files.copy(entries, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** A build's log file. It stops growing at a size no reader needs more than, so a build cannot fill the disk. */
    public static final class Log extends ResultCallback.Adapter<Frame> {
        private final OutputStream out;
        private long left = MAX_LOG_BYTES;

        public Log(Path file) throws IOException {
            out = Files.newOutputStream(file);
        }

        public void line(String text) {
            write((text + "\n").getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public void onNext(Frame frame) {
            write(frame.getPayload());
        }

        private synchronized void write(byte[] bytes) {
            int count = (int) Math.min(left, bytes.length);
            left -= count;
            try {
                out.write(bytes, 0, count);
            } catch (IOException e) {
                left = 0;
                LOG.warnv("Could not write the log of an Amplify build: {0}", e.getMessage());
            }
        }

        @Override
        public synchronized void close() throws IOException {
            left = 0;
            out.close();
        }
    }
}
