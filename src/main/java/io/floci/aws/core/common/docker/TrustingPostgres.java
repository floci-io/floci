package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * PostgreSQL containers that trust their connections, for a service with a database behind each of its resources. The
 * port is published on the loopback address only, or, when Floci runs in Docker, reached on Floci's Docker network
 * without being published. The data is kept as RDS keeps an instance's (a Docker volume of its own, or a directory
 * under the host persistent path), so it survives a restart of Floci when Floci's storage does, and is removed with
 * the resource under the same policy.
 */
@ApplicationScoped
public class TrustingPostgres {

    private static final int PORT = 5432;
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(90);
    private static final int COPY_TIMEOUT_SECONDS = 600;
    /** Copies the database $3 of the host $1 as the superuser $2. The dump is a file, so that its failure is seen. */
    private static final String COPY = """
            trap 'rm -f /tmp/floci-copy.sql' EXIT
            pg_dump -h "$1" -U "$2" --create --clean --if-exists -f /tmp/floci-copy.sql "$3" &&
            psql -X -q -v ON_ERROR_STOP=1 -U "$2" -d postgres -f /tmp/floci-copy.sql
            """;
    private static final String DATA_PATH = "/var/lib/postgresql/data";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;

    @Inject
    public TrustingPostgres(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                            ContainerDetector containerDetector, EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
    }

    /**
     * The database of one resource.
     *
     * @param service   the service, which with {@code id} names the container and its data
     * @param superuser the role PostgreSQL is set up with
     * @param name      the database it is set up with
     */
    public record Database(String service, String id, String accountId, String region, String image,
                           Optional<String> dockerNetwork, String superuser, String name) {
    }

    /** Sets up a database that has just started and answers. */
    @FunctionalInterface
    public interface Setup {
        void run(EndpointInfo endpoint) throws SQLException;
    }

    /**
     * Starts the database on the data it has, waits until it answers and sets it up. One that never serves does not
     * keep running, and its data stays until {@link #stop}.
     */
    public EndpointInfo start(Database database, Setup setup) throws SQLException {
        String name = containerName(database.service(), database.id());
        Map<String, String> labels = ContainerStorageHelper.resourceIdentityLabels(
                database.service(), database.id(), database.accountId(), database.region());
        lifecycleManager.removeIfExistsStrict(name);
        ContainerBuilder.Builder spec = containerBuilder.newContainer(database.image())
                .withName(name)
                .withEnv(List.of("POSTGRES_USER=" + database.superuser(), "POSTGRES_DB=" + database.name(),
                        "POSTGRES_HOST_AUTH_METHOD=trust"))
                .withDockerNetwork(database.dockerNetwork())
                .withLogRotation()
                .withLabels(labels);
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            lifecycleManager.ensureVolume(name, labels);
            spec.withNamedVolume(name, DATA_PATH);
        } else {
            String hostPath = ContainerStorageHelper.hostResourcePath(config, database.service(), database.id())
                    .toString();
            ContainerStorageHelper.ensureHostDir(containerDetector, hostPath);
            spec.withBind(hostPath, DATA_PATH);
        }
        if (containerDetector.isRunningInContainer()) {
            spec.withExposedPort(PORT);
        } else {
            spec.withLoopbackPortBinding(PORT, 0);
        }
        ContainerSpec built = spec.build();
        String containerId = lifecycleManager.create(built);
        try {
            EndpointInfo endpoint = lifecycleManager.startCreated(containerId, built).getEndpoint(PORT);
            awaitReady(database, endpoint);
            setup.run(endpoint);
            return endpoint;
        } catch (SQLException | RuntimeException e) {
            try {
                lifecycleManager.removeIfExistsStrict(name);
            } catch (RuntimeException removal) {
                e.addSuppressed(removal);
            }
            throw e;
        }
    }

    /** Where other containers on the Docker network of a database that runs reach it, at PostgreSQL's port. */
    public String networkAddress(Database database) throws SQLException {
        String name = containerName(database.service(), database.id());
        Container container = lifecycleManager.findByName(name)
                .orElseThrow(() -> new SQLException("The container " + name + " does not run."));
        return lifecycleManager.resolveContainerNetworkIp(container.getId(),
                containerBuilder.resolveDockerNetwork(database.dockerNetwork()).orElse(null));
    }

    /**
     * Replaces the database {@code to} with a copy of {@code from}. Both must run on the same Docker network, with the
     * roles that own what is copied, and nothing may be connected to {@code to}.
     */
    public void copy(Database from, Database to) throws SQLException {
        String[] command = {"sh", "-c", COPY, "sh", networkAddress(from), from.superuser(), from.name()};
        String target = containerName(to.service(), to.id());
        ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), target, command,
                COPY_TIMEOUT_SECONDS);
        if (result.timedOut()) {
            throw new SQLException("The database was not copied within " + COPY_TIMEOUT_SECONDS + " seconds.");
        }
        if (result.exitCode() != 0) {
            throw new SQLException("The database could not be copied: " + result.stderr().trim());
        }
    }

    /**
     * Stops a database and, with {@code dropData}, removes its volume as Floci removes a deleted resource's: always
     * with in-memory storage, otherwise when {@code prune-volumes-on-delete} is on. A host directory is left in place,
     * as RDS leaves it. Throws when Docker cannot remove either, so a deletion is not taken for done.
     */
    public void stop(String service, String id, boolean dropData) {
        String name = containerName(service, id);
        lifecycleManager.removeIfExistsStrict(name);
        if (dropData && ContainerStorageHelper.isNamedVolumeMode(config)) {
            ContainerStorageHelper.removeNamedVolumeStrict(config, lifecycleManager, name);
        }
    }

    private String containerName(String service, String id) {
        return ContainerStorageHelper.dockerName(config, service + "-" + id);
    }

    /**
     * Waits up to 90 seconds, trying every 250 ms, until PostgreSQL lets the superuser in and answers {@code SELECT 1}.
     * Any failure is tried again, a refused login included: the container trusts its connections, so nothing about a
     * login is configured that waiting could not outlast.
     */
    private static void awaitReady(Database database, EndpointInfo endpoint) throws SQLException {
        String url = JdbcConnections.postgresUrl(endpoint.host(), endpoint.port(), database.name(), null);
        JdbcConnections.awaitConnection(() -> answering(JdbcConnections.open(url, database.superuser(), "")),
                READY_TIMEOUT, JdbcConnections.READY_INTERVAL, false, "The database").close();
    }

    /** {@code connection} once it answers {@code SELECT 1}; closed, and the failure thrown, if not. */
    private static Connection answering(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
            return connection;
        } catch (SQLException e) {
            try {
                connection.close();
            } catch (SQLException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }
}
