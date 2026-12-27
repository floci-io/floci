package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RunLabelledContainers;
import io.floci.aws.services.amplify.AmplifyDeployManifest.Compute;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * The servers of server-side rendered sites: for each branch one Node.js container, which runs the {@code compute}
 * folder of the job that deployed it. The first visitor starts it, and it runs until another job is deployed or its job
 * is deleted.
 */
@ApplicationScoped
class AmplifyCompute implements ContainerTeardown, AccountPurgeable {

    static final String RUN_LABEL = FlociLabels.key("amplify.compute.run");

    private static final Logger LOG = Logger.getLogger(AmplifyCompute.class);
    private static final String SERVICE = "amplify-compute";
    // User Guide, "The .amplify-hosting/compute directory": the server has to listen on this port.
    private static final int PORT = 3000;
    private static final String FOLDER = "app";
    private static final Duration LISTEN_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration LISTEN_POLL = Duration.ofMillis(200);
    private static final Duration EXIT_WAIT = Duration.ofSeconds(1);
    private static final int PROBE_TIMEOUT_SECONDS = 2;
    private static final String PROBE = "require('node:net').connect(" + PORT + ", '127.0.0.1')"
            + ".once('connect', () => process.exit(0)).once('error', () => process.exit(1))";
    private static final int LOG_LINES = 20;
    private static final Duration LOG_TIMEOUT = Duration.ofSeconds(2);
    private static final int STOP_SECONDS = 1;
    private static final DateTimeFormatter LOG_STREAM_DATE = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final LaunchedContainerAwsEnv awsEnv;
    private final AmplifySiteFiles files;
    private final EmulatorConfig config;
    private final RunLabelledContainers runContainers;
    private final Map<String, Server> servers = new ConcurrentHashMap<>();

    @Inject
    AmplifyCompute(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                   ContainerLogStreamer logStreamer, LaunchedContainerAwsEnv awsEnv, AmplifySiteFiles files,
                   EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.awsEnv = awsEnv;
        this.files = files;
        this.config = config;
        this.runContainers = new RunLabelledContainers(lifecycleManager, config, SERVICE, RUN_LABEL, LOG);
    }

    /** The server of one job. It is known before it starts, so that visitors who come meanwhile wait for it. */
    static class Server {
        private final Job job;
        private final CompletableFuture<EndpointInfo> endpoint = new CompletableFuture<>();
        private final AtomicReference<String> containerId = new AtomicReference<>();
        private final AtomicReference<Closeable> log = new AtomicReference<>();
        private volatile boolean stopped;

        private Server(Job job) {
            this.job = job;
        }

        /** Where the server listens. Only for one that {@link AmplifyCompute#serverOf} answered. */
        EndpointInfo endpoint() {
            return endpoint.join();
        }
    }

    /**
     * The running server of {@code job}, or of a job that was deployed to its branch since. Called as the job's
     * account, and blocks while the server starts.
     *
     * @param deployed whether the job is still there, asked once a delete of it would stop the server
     * @throws IOException when the server does not start, with the reason
     */
    Server serverOf(Job job, Compute compute, BooleanSupplier deployed) throws IOException {
        Server fresh = new Server(job);
        AtomicReference<Server> replaced = new AtomicReference<>();
        Server server = servers.compute(key(job), (key, current) -> {
            if (current != null && (current.job.filesId().equals(job.filesId())
                    || current.job.number() > job.number())) {
                return current;
            }
            replaced.set(current);
            return fresh;
        });
        if (replaced.get() != null) {
            stop(replaced.get());
        }
        if (server == fresh) {
            start(server, compute, deployed);
        }
        try {
            server.endpoint.get();
            return server;
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("The wait for the server of " + job.jobArn() + " was interrupted.", e);
        }
    }

    /**
     * Whether {@code server}, which failed a request, has ended by itself. It is then forgotten, so that the next
     * visitor starts another. Docker can be a moment late to tell, so it is asked for up to a second.
     */
    boolean hasExited(Server server) {
        String containerId = server.containerId.get();
        long deadline = System.nanoTime() + EXIT_WAIT.toNanos();
        while (containerId != null
                && lifecycleManager.probeContainer(containerId) != ContainerLiveness.NOT_RUNNING) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            try {
                Thread.sleep(LISTEN_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        if (servers.remove(key(server.job), server)) {
            LOG.warnv("The server of {0} has exited: {1}", server.job.jobArn(), containerId == null ? ""
                    : lifecycleManager.lastLogLines(containerId, LOG_LINES, LOG_TIMEOUT));
            stop(server);
        }
        return true;
    }

    /** Stops the server of the job whose files are {@code filesId}, if it has one. */
    void stop(String filesId) {
        stopWhere(server -> server.job.filesId().equals(filesId));
    }

    /** Stops the server of the branch of {@code job} when it is another job's. */
    void stopReplacedBy(Job job) {
        stopWhere(server -> key(server.job).equals(key(job)) && !server.job.filesId().equals(job.filesId()));
    }

    void stopAll() {
        stopWhere(server -> true);
    }

    @Override
    public void purgeAccount(String accountId) {
        stopWhere(server -> server.job.accountId().equals(accountId));
    }

    @Override
    public void stopManagedContainers() {
        for (Server server : List.copyOf(servers.values())) {
            servers.remove(key(server.job), server);
            server.stopped = true;
            remove(server);
        }
    }

    private void stopWhere(Predicate<Server> wanted) {
        servers.values().stream().filter(wanted).toList().forEach(server -> {
            servers.remove(key(server.job), server);
            stop(server);
        });
    }

    private void stop(Server server) {
        server.stopped = true;
        // Callers hold a Region's lock, which a call to Docker must not keep.
        Thread.ofVirtual().start(() -> remove(server));
    }

    /** Removes the container once. A server that is still starting has none yet, and removes its own. */
    private void remove(Server server) {
        String containerId = server.containerId.getAndSet(null);
        Closeable log = server.log.getAndSet(null);
        try {
            if (containerId != null) {
                lifecycleManager.stopAndRemove(containerId, log, STOP_SECONDS);
            } else if (log != null) {
                lifecycleManager.closeLogStreamAfterContainerStop(log);
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the container {0} of an Amplify server", containerId);
        }
    }

    private static String key(Job job) {
        return String.join("|", job.accountId(), job.region(), job.appId(), job.branchName());
    }

    // --------------------------------------------------------------- starting

    private void start(Server server, Compute compute, BooleanSupplier deployed) {
        try {
            if (!deployed.getAsBoolean()) {
                throw stopped(server);
            }
            server.endpoint.complete(run(server, compute));
        } catch (IOException | RuntimeException e) {
            LOG.warnv(e, "The server of {0} did not start", server.job.jobArn());
            servers.remove(key(server.job), server);
            remove(server);
            server.endpoint.completeExceptionally(e);
        }
    }

    private EndpointInfo run(Server server, Compute compute) throws IOException {
        Job job = server.job;
        runContainers.removeLeftovers();
        ContainerSpec spec = container(job, compute);
        String containerId = lifecycleManager.create(spec);
        server.containerId.set(containerId);
        RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/",
                "the server of " + job.jobArn(), out -> tar(job, out));
        requireWanted(server);
        ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
        server.log.set(logStreamer.attachPolledForAccount(job.accountId(), containerId, "/aws/amplify/" + job.appId(),
                job.branchName() + "/" + LocalDate.now(ZoneOffset.UTC).format(LOG_STREAM_DATE) + "/"
                        + UUID.randomUUID().toString().replace("-", ""),
                job.region(), "amplify:" + job.appId() + "/" + job.branchName()));
        awaitListening(server, containerId);
        return info.getEndpoint(PORT);
    }

    /** The copy writes on a thread of its own, which serves no account yet. */
    private void tar(Job job, OutputStream out) throws IOException {
        try {
            RequestScopes.runAs(job.accountId(), job.region(), () -> {
                try {
                    files.tar(AmplifyJobStore.bucket(job),
                            AmplifyJobStore.siteFolder(job) + AmplifyDeployManifest.COMPUTE_FOLDER, FOLDER + "/", out);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private ContainerSpec container(Job job, Compute compute) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(SERVICE,
                job.appId() + "/" + job.branchName() + "/" + job.number(), job.accountId(), job.region()));
        labels.putAll(runContainers.labels());
        // The app's own variables are for its builds: a server gets none of them (User Guide, "Making environment
        // variables accessible to server-side runtimes").
        return containerBuilder.newContainer(image(compute.runtime()))
                .withEnv(awsEnv.sdkBaselineEnv(job.region(), Optional.empty(), Optional.empty(), job.accountId()))
                .withEntrypoint(List.of("node"))
                .withCmd(List.of(compute.entrypoint()))
                .withWorkingDir("/" + FOLDER)
                .withLoopbackPortBinding(PORT, 0)
                .withInit()
                .withDockerNetwork(config.services().amplify().dockerNetwork())
                .withEmbeddedDns()
                .withHostDockerInternalOnLinux()
                .withLogRotation()
                .withLabels(labels)
                .build();
    }

    /** The image of a runtime such as {@code nodejs22.x}: the full one, as native modules are built in the same. */
    static String image(String runtime) {
        return "node:" + runtime.substring("nodejs".length(), runtime.indexOf('.'));
    }

    private void awaitListening(Server server, String containerId) throws IOException {
        long deadline = System.nanoTime() + LISTEN_TIMEOUT.toNanos();
        while (true) {
            RuntimeException failure = null;
            try {
                if (isListening(containerId)) {
                    break;
                }
            } catch (RuntimeException e) {
                // Docker refuses to ask in a container that has exited, which is told below.
                failure = e;
            }
            requireWanted(server);
            if (lifecycleManager.probeContainer(containerId) == ContainerLiveness.NOT_RUNNING) {
                throw new IOException("It exited before it listened on port " + PORT + ": "
                        + lifecycleManager.lastLogLines(containerId, LOG_LINES, LOG_TIMEOUT));
            }
            if (System.nanoTime() > deadline) {
                throw new IOException("Nothing listened on port " + PORT + " within " + LISTEN_TIMEOUT.toSeconds()
                        + " seconds" + (failure == null ? "." : ", or Docker could not tell: " + failure.getMessage()),
                        failure);
            }
            try {
                Thread.sleep(LISTEN_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("The start of the server was interrupted.", e);
            }
        }
        requireWanted(server);
    }

    /** Asks from inside, since a port Docker publishes can accept a connection before anything listens behind it. */
    private boolean isListening(String containerId) {
        ContainerExec.Result result = ContainerExec.runMerged(lifecycleManager.getDockerClient(), containerId,
                new String[] {"node", "-e", PROBE}, PROBE_TIMEOUT_SECONDS);
        return !result.timedOut() && result.exitCode() == 0;
    }

    private static void requireWanted(Server server) throws IOException {
        if (server.stopped) {
            throw stopped(server);
        }
    }

    private static IOException stopped(Server server) {
        return new IOException("The job " + server.job.number() + " is no longer deployed.");
    }
}
