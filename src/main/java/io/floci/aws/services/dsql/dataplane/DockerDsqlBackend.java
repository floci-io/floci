package io.floci.aws.services.dsql.dataplane;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.TrustingPostgres;
import io.floci.aws.services.dsql.model.DsqlCluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/**
 * The PostgreSQL 16 container behind each cluster, set up as DSQL's database is. The database trusts its
 * connections, as ElastiCache's backends do behind their proxy. Clients reach it through Floci's
 * endpoint, which authenticates every one with its IAM token.
 */
@ApplicationScoped
public class DockerDsqlBackend implements DsqlBackend {

    private static final Logger LOG = Logger.getLogger(DockerDsqlBackend.class);
    private static final String SERVICE = "dsql";
    private static final String DATABASE = "postgres";
    private static final String SUPERUSER = "dbowner";

    private final TrustingPostgres postgres;
    private final EmulatorConfig config;

    @Inject
    public DockerDsqlBackend(TrustingPostgres postgres, EmulatorConfig config) {
        this.postgres = postgres;
        this.config = config;
    }

    /** Starts the cluster's database, waits until it answers, and sets it up as DSQL's database is. */
    @Override
    public DsqlDatabases.Backend start(DsqlCluster cluster) throws SQLException {
        EndpointInfo endpoint = postgres.start(new TrustingPostgres.Database(SERVICE, cluster.getIdentifier(),
                cluster.getAccountId(), cluster.getRegion(), config.services().dsql().image(),
                config.services().dsql().dockerNetwork(), SUPERUSER, DATABASE), started -> bootstrap(backend(started)));
        LOG.infov("DSQL cluster {0} serves from {1}", cluster.getIdentifier(), endpoint);
        return backend(endpoint);
    }

    private static DsqlDatabases.Backend backend(EndpointInfo endpoint) {
        return new DsqlDatabases.Backend(endpoint.host(), endpoint.port(), DATABASE, SUPERUSER, null,
                RoleNames.IDENTITY, BackendCredentials.TRUST);
    }

    @Override
    public void stop(DsqlCluster cluster, boolean dropData) {
        postgres.stop(SERVICE, cluster.getIdentifier(), dropData);
    }

    @Override
    public List<String> rolesToDrop(DsqlCluster cluster) {
        return List.of();
    }

    private static void bootstrap(DsqlDatabases.Backend backend) throws SQLException {
        String script = DsqlBootstrap.render(DATABASE, SUPERUSER, DsqlEndpoint.ADMIN, "", "", false);
        try (Connection connection = DsqlDatabases.superuser(backend);
             Statement statement = connection.createStatement()) {
            statement.execute(script);
        }
    }
}
