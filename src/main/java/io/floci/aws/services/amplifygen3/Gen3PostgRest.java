package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CompactJws;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.amplify.SiteServerProxy;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

/**
 * The PostgREST containers that answer the Data API, one next to the database of each branch that is asked. They keep
 * nothing, so one is only ever started anew.
 */
@ApplicationScoped
public class Gen3PostgRest {

    /** The role PostgREST connects with, which can do nothing but become the role of a request. */
    static final String LOGIN = "data_api";
    private static final int PORT = 3000;
    // Amplify User Guide, "Limits and errors".
    private static final int MAX_ROWS = 1000;
    private static final int SECRET_BYTES = 32;
    private static final int LOG_LINES = 20;
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration READY_POLL = Duration.ofMillis(100);
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration LOG_TIMEOUT = Duration.ofSeconds(5);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final SiteServerProxy proxy;
    private final EmulatorConfig config;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public Gen3PostgRest(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                         ContainerDetector containerDetector, SiteServerProxy proxy, EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.proxy = proxy;
        this.config = config;
    }

    /**
     * A PostgREST that runs.
     *
     * @param secret what the bearer tokens of its requests are signed with. PostgREST alone takes them, and only until
     *               it is started again.
     */
    record Api(EndpointInfo endpoint, String secret) {

        /** The bearer token that has a request run as the {@code role} of {@code claims}, and see these. */
        String token(JsonNode claims) {
            return CompactJws.signWithSecret("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8),
                    claims.toString().getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256");
        }
    }

    /**
     * Starts the PostgREST of a branch, and waits until it has read the schema.
     *
     * @param databaseHost where containers on the network reach the database of the branch
     */
    Api start(Gen3Branch branch, String databaseHost) throws IOException {
        byte[] bytes = new byte[SECRET_BYTES];
        random.nextBytes(bytes);
        String secret = HexFormat.of().formatHex(bytes);
        String name = containerName(branch.id());
        lifecycleManager.removeIfExistsStrict(name);
        ContainerBuilder.Builder spec = containerBuilder.newContainer(config.services().amplifygen3().dataApiImage())
                .withName(name)
                .withEnv(List.of("PGRST_DB_URI=postgres://" + LOGIN + "@" + databaseHost + ":5432/"
                                + Gen3Databases.DATABASE,
                        "PGRST_DB_SCHEMAS=public", "PGRST_DB_EXTRA_SEARCH_PATH=public,extensions",
                        "PGRST_DB_ANON_ROLE=anon", "PGRST_DB_MAX_ROWS=" + MAX_ROWS, "PGRST_JWT_SECRET=" + secret,
                        "PGRST_OPENAPI_MODE=disabled", "PGRST_SERVER_PORT=" + PORT))
                .withDockerNetwork(config.services().amplify().dockerNetwork())
                .withLogRotation()
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(AmplifyGen3Service.SERVICE, branch.id(),
                        branch.accountId(), branch.region()));
        if (containerDetector.isRunningInContainer()) {
            spec.withExposedPort(PORT);
        } else {
            spec.withLoopbackPortBinding(PORT, 0);
        }
        ContainerSpec built = spec.build();
        String containerId = lifecycleManager.create(built);
        try {
            Api api = new Api(lifecycleManager.startCreated(containerId, built).getEndpoint(PORT), secret);
            awaitReady(api, containerId);
            return api;
        } catch (IOException | RuntimeException e) {
            try {
                lifecycleManager.removeIfExistsStrict(name);
            } catch (RuntimeException removal) {
                e.addSuppressed(removal);
            }
            throw e;
        }
    }

    void stop(String branchId) {
        lifecycleManager.removeIfExistsStrict(containerName(branchId));
    }

    /** Whether it still runs, whatever it answers. */
    boolean answers(Api api) {
        try {
            status(api);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void awaitReady(Api api, String containerId) throws IOException {
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (true) {
            String problem;
            try {
                int status = status(api);
                // Its answer until it has connected and read the schema.
                if (status != 503) {
                    return;
                }
                problem = "status " + status;
            } catch (IOException e) {
                problem = e.getMessage();
            }
            if (System.nanoTime() > deadline) {
                throw new IOException("The Data API did not start within " + READY_TIMEOUT.toSeconds() + " seconds ("
                        + problem + "): " + lifecycleManager.lastLogLines(containerId, LOG_LINES, LOG_TIMEOUT));
            }
            try {
                Thread.sleep(READY_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("The start of the Data API was interrupted.", e);
            }
        }
    }

    private int status(Api api) throws IOException {
        try (Reply reply = proxy.send(api.endpoint(), new Call("GET", "localhost", "/", List.of(), null, -1,
                PROBE_TIMEOUT))) {
            return reply.status();
        }
    }

    private String containerName(String branchId) {
        return ContainerStorageHelper.dockerName(config, AmplifyGen3Service.SERVICE + "-" + branchId + "-data-api");
    }
}
