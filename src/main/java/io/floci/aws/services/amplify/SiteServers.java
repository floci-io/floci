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
import io.floci.aws.services.amplify.RoleCredentials.Access;
import io.floci.aws.services.amplify.RoleCredentials.Role;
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
 * The Node.js containers that run the servers of server-side rendered sites, of both generations of Amplify. The first
 * visitor starts one, and it runs until it is stopped or another version takes its place.
 */
@ApplicationScoped
public class SiteServers implements ContainerTeardown, AccountPurgeable {

    static final String RUN_LABEL = FlociLabels.key("amplify.compute.run");

    private static final Logger LOG = Logger.getLogger(SiteServers.class);
    private static final String SERVICE = "amplify-compute";
    /** Where every server has to listen (Amplify Hosting User Guide, "The .amplify-hosting/compute directory"). */
    public static final int PORT = 3000;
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

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final AmplifySiteFiles files;
    private final RoleCredentials credentials;
    private final EmulatorConfig config;
    private final RunLabelledContainers runContainers;
    private final Map<String, Server> servers = new ConcurrentHashMap<>();

    @Inject
    public SiteServers(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                       ContainerLogStreamer logStreamer, AmplifySiteFiles files, RoleCredentials credentials,
                       EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.files = files;
        this.credentials = credentials;
        this.config = config;
        this.runContainers = new RunLabelledContainers(lifecycleManager, config, SERVICE, RUN_LABEL, LOG);
    }

    /**
     * What a server runs.
     *
     * @param key         what has one server at a time
     * @param version     which of the versions of {@code key} it is
     * @param order       a version does not take the place of one with a higher order
     * @param resource    names the server on its container
     * @param title       names the server in what is told of it
     * @param image       has {@code node}
     * @param role        what it calls AWS as, or null for the placeholder credentials of its account
     * @param environment {@code KEY=value} entries beside those to call AWS with
     * @param folder      the prefix of the server's files in {@code bucket}
     */
    public record Program(String key, String version, long order, String accountId, String region, String resource,
                          String title, String image, Role role, List<String> environment, String entrypoint,
                          String bucket, String folder, String logGroup, String logStream) {
    }

    /** The server of one version. It is known before it starts, so that visitors who come meanwhile wait for it. */
    public static class Server {
        private final Program program;
        // Of its session.
        private final String owner = "amplify-server:" + UUID.randomUUID();
        private final CompletableFuture<EndpointInfo> endpoint = new CompletableFuture<>();
        private final AtomicReference<String> containerId = new AtomicReference<>();
        private final AtomicReference<Closeable> log = new AtomicReference<>();
        private volatile boolean stopped;

        private Server(Program program) {
            this.program = program;
        }

        /** Where the server listens. Only for one that {@link SiteServers#serverOf} answered. */
        public EndpointInfo endpoint() {
            return endpoint.join();
        }
    }

    /**
     * The running server of {@code program}, or of a version of a higher order that took its place. Called as its
     * account, and blocks while the server starts.
     *
     * @param deployed whether the version is still there, asked once a delete of it would stop the server
     * @throws IOException when the server does not start, with the reason
     */
    public Server serverOf(Program program, BooleanSupplier deployed) throws IOException {
        Server fresh = new Server(program);
        AtomicReference<Server> replaced = new AtomicReference<>();
        Server server = servers.compute(program.key(), (key, current) -> {
            if (current != null && (current.program.version().equals(program.version())
                    || current.program.order() > program.order())) {
                return current;
            }
            replaced.set(current);
            return fresh;
        });
        if (replaced.get() != null) {
            stop(replaced.get());
        }
        if (server == fresh) {
            start(server, deployed);
        }
        try {
            server.endpoint.get();
            return server;
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("The wait for the server of " + program.title() + " was interrupted.", e);
        }
    }

    /**
     * Whether {@code server}, which failed a request, has ended by itself. It is then forgotten, so that the next
     * visitor starts another. Docker can be a moment late to tell, so it is asked for up to a second.
     */
    public boolean hasExited(Server server) {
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
        if (servers.remove(server.program.key(), server)) {
            LOG.warnv("The server of {0} has exited: {1}", server.program.title(), containerId == null ? ""
                    : lifecycleManager.lastLogLines(containerId, LOG_LINES, LOG_TIMEOUT));
            stop(server);
        }
        return true;
    }

    /** Stops the servers of the programs that are {@code wanted}. */
    public void stopWhere(Predicate<Program> wanted) {
        servers.values().stream().filter(server -> wanted.test(server.program)).toList().forEach(server -> {
            servers.remove(server.program.key(), server);
            stop(server);
        });
    }

    @Override
    public void purgeAccount(String accountId) {
        stopWhere(program -> program.accountId().equals(accountId));
    }

    @Override
    public void stopManagedContainers() {
        for (Server server : List.copyOf(servers.values())) {
            servers.remove(server.program.key(), server);
            server.stopped = true;
            remove(server);
        }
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
        } finally {
            credentials.takeBack(server.owner);
        }
    }

    // --------------------------------------------------------------- starting

    private void start(Server server, BooleanSupplier deployed) {
        try {
            if (!deployed.getAsBoolean()) {
                throw stopped(server);
            }
            server.endpoint.complete(run(server));
        } catch (IOException | RuntimeException e) {
            LOG.warnv(e, "The server of {0} did not start", server.program.title());
            servers.remove(server.program.key(), server);
            remove(server);
            server.endpoint.completeExceptionally(e);
        }
    }

    private EndpointInfo run(Server server) throws IOException {
        Program program = server.program;
        runContainers.removeLeftovers();
        ContainerSpec spec = container(server);
        String containerId = lifecycleManager.create(spec);
        server.containerId.set(containerId);
        RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/",
                "the server of " + program.title(), out -> tar(program, out));
        requireWanted(server);
        ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
        server.log.set(logStreamer.attachPolledForAccount(program.accountId(), containerId, program.logGroup(),
                program.logStream(), program.region(), "amplify:" + program.resource()));
        awaitListening(server, containerId);
        return info.getEndpoint(PORT);
    }

    /** The copy writes on a thread of its own, which serves no account yet. */
    private void tar(Program program, OutputStream out) throws IOException {
        try {
            RequestScopes.runAs(program.accountId(), program.region(), () -> {
                try {
                    files.tar(program.bucket(), program.folder(), FOLDER + "/", out);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    private ContainerSpec container(Server server) throws IOException {
        Program program = server.program;
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(SERVICE,
                program.resource(), program.accountId(), program.region()));
        labels.putAll(runContainers.labels());
        Optional<String> network = config.services().amplify().dockerNetwork();
        Access access = credentials.give(server.owner, program.role(), program.accountId(), program.region(),
                containerBuilder.resolveDockerNetwork(network));
        return containerBuilder.newContainer(program.image())
                .withEnv(access.environment())
                .withEnv(program.environment())
                .withLinkLocalIp(access.linkLocalAddress())
                .withEntrypoint(List.of("node"))
                .withCmd(List.of(program.entrypoint()))
                .withWorkingDir("/" + FOLDER)
                .withLoopbackPortBinding(PORT, 0)
                .withInit()
                .withDockerNetwork(network)
                .withEmbeddedDns()
                .withHostDockerInternalOnLinux()
                .withLogRotation()
                .withLabels(labels)
                .build();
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
        return new IOException(server.program.title() + " is no longer deployed.");
    }
}
