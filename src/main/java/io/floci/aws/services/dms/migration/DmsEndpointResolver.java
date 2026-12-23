package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.rds.RdsEndpointLocator;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.container.RdsBackendEndpointResolver;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.RedshiftJdbcTargets;
import io.floci.aws.services.redshift.RedshiftJdbcUrl;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.RoleSecretReader.RoleSecret;
import io.floci.aws.services.secretsmanager.RoleSecretReader.SecretReadException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves a replication task's endpoints to the local databases they name and the credentials DMS signs in with.
 * A source endpoint's {@code ServerName} and {@code Port} are matched to an RDS instance or Aurora cluster the way
 * {@link RdsEndpointLocator} matches them; a Redshift target's {@code ServerName} is either the AWS-shaped name of a
 * cluster or workgroup, or the address Floci advertises for one. The credentials are the endpoint's
 * {@code Username} and {@code Password}, or the secret its settings name in {@code SecretsManagerSecretId}, read as
 * {@code SecretsManagerAccessRoleArn}.
 */
@ApplicationScoped
public class DmsEndpointResolver {

    static final String DMS_PRINCIPAL = ServicePrincipals.of("dms");
    private static final int REDSHIFT_DEFAULT_PORT = 5439;

    /** The endpoint cannot be used; the message is what the task reports as its {@code LastFailureMessage}. */
    public static final class EndpointException extends RuntimeException {
        public EndpointException(String message) {
            super(message);
        }
    }

    /** A source database: the RDS runtime to connect to, its engine, and how to sign in. */
    public record SourceDatabase(String runtimeId, DatabaseEngine engine, String database, String username,
                                 String password) {
        @Override
        public String toString() {
            return "SourceDatabase[runtimeId=" + runtimeId + ", engine=" + engine + ", database=" + database
                    + ", username=" + username + "]";
        }
    }

    /** A Redshift target: the cluster or workgroup to connect to and how to sign in. */
    public record RedshiftTarget(RedshiftJdbcTargets.Backend backend, String database, String username,
                                 String password) {
        @Override
        public String toString() {
            return "RedshiftTarget[backend=" + backend + ", database=" + database + ", username=" + username + "]";
        }
    }

    /** What an endpoint and its secret say about where to connect and how to sign in. */
    record ConnectionDetails(String host, int port, String database, String username, String password) {
    }

    /** An RDS backend's network address and the gate lease keeping it awake; closing releases the lease. */
    public record SourceEndpoint(EndpointInfo endpoint, RdsBackendGate.Lease lease) implements AutoCloseable {
        @Override
        public void close() {
            if (lease != null) {
                lease.close();
            }
        }
    }

    private final RdsEndpointLocator rdsLocator;
    private final RdsBackendGate backendGate;
    private final RdsBackendEndpointResolver backendEndpointResolver;
    private final RdsBackendConnector backendConnector;
    private final RedshiftJdbcTargets redshiftTargets;
    private final RoleSecretReader secretReader;

    @Inject
    public DmsEndpointResolver(RdsEndpointLocator rdsLocator, RdsBackendGate backendGate,
                               RdsBackendEndpointResolver backendEndpointResolver,
                               RedshiftJdbcTargets redshiftTargets, RoleSecretReader secretReader) {
        this(rdsLocator, backendGate, backendEndpointResolver,
                new RdsBackendConnector(backendGate, backendEndpointResolver, DmsEndpointResolver::open),
                redshiftTargets, secretReader);
    }

    /**
     * Whether connections to {@code engine} require TLS so the endpoint's password travels encrypted rather than
     * through the unauthenticated RSA key exchange {@code caching_sha2_password} falls back to without it. MariaDB
     * signs in with {@code mysql_native_password}, which never sends the password.
     */
    static boolean requiresTls(DatabaseEngine engine) {
        return engine == DatabaseEngine.MYSQL;
    }

    /**
     * Opens a source connection. A MySQL connection requires TLS; see {@link #requiresTls(DatabaseEngine)}.
     */
    static Connection open(DatabaseEngine engine, EndpointInfo endpoint, String database, String username,
                           String password) throws SQLException {
        if (!requiresTls(engine)) {
            return RdsBackendConnector.open(engine, endpoint, database, username, password);
        }
        return JdbcConnections.open(
                RdsBackendConnector.mysqlJdbcUrlRequiringTls(endpoint.host(), endpoint.port(), database),
                RdsBackendConnector.connectionProperties(engine, username, password));
    }

    DmsEndpointResolver(RdsEndpointLocator rdsLocator, RdsBackendConnector backendConnector,
                        RedshiftJdbcTargets redshiftTargets, RoleSecretReader secretReader) {
        this(rdsLocator, null, null, backendConnector, redshiftTargets, secretReader);
    }

    DmsEndpointResolver(RdsEndpointLocator rdsLocator, RdsBackendGate backendGate,
                        RdsBackendEndpointResolver backendEndpointResolver, RdsBackendConnector backendConnector,
                        RedshiftJdbcTargets redshiftTargets, RoleSecretReader secretReader) {
        this.rdsLocator = rdsLocator;
        this.backendGate = backendGate;
        this.backendEndpointResolver = backendEndpointResolver;
        this.backendConnector = backendConnector;
        this.redshiftTargets = redshiftTargets;
        this.secretReader = secretReader;
    }

    /**
     * The RDS PostgreSQL instance or Aurora PostgreSQL cluster the run's source endpoint names, searched in the
     * task's Region and in the Region an AWS-shaped RDS host names.
     *
     * @throws EndpointException when the endpoint names no running PostgreSQL database, or lacks credentials
     */
    public SourceDatabase resolvePostgresSource(DmsMigrationRun run) {
        ConnectionDetails details = connectionDetails(run, run.sourceEndpoint(), run.sourcePassword(),
                "PostgreSQLSettings", DatabaseEngine.POSTGRES.defaultPort(), "source", true);
        return resolveRdsSource(run, details, Set.of(DatabaseEngine.POSTGRES), "PostgreSQL");
    }

    /**
     * The RDS MySQL or MariaDB instance or Aurora MySQL cluster the run's source endpoint names, searched as
     * {@link #resolvePostgresSource} searches. A MySQL source needs no {@code DatabaseName}: its table mappings name
     * the databases, as schemas, so the connection opens with no default database.
     *
     * @throws EndpointException when the endpoint names no running MySQL or MariaDB database, or lacks credentials
     */
    public SourceDatabase resolveMySqlSource(DmsMigrationRun run) {
        ConnectionDetails details = connectionDetails(run, run.sourceEndpoint(), run.sourcePassword(),
                "MySQLSettings", DatabaseEngine.MYSQL.defaultPort(), "source", false);
        return resolveRdsSource(run, new ConnectionDetails(details.host(), details.port(), "", details.username(),
                details.password()), Set.of(DatabaseEngine.MYSQL, DatabaseEngine.MARIADB), "MySQL or MariaDB");
    }

    private SourceDatabase resolveRdsSource(DmsMigrationRun run, ConnectionDetails details,
                                            Set<DatabaseEngine> engines, String engineLabel) {
        List<String> regions = new ArrayList<>(List.of(run.region()));
        String hostRegion = RdsEndpointLocator.regionOfHost(details.host());
        if (hostRegion != null && !regions.contains(hostRegion)) {
            regions.add(hostRegion);
        }
        for (String region : regions) {
            Optional<RdsEndpointLocator.Match> match;
            try {
                match = RequestScopes.callAsService(run.accountId(), region,
                        () -> rdsLocator.find(run.accountId(), region, details.host(), details.port()));
            } catch (AwsException e) {
                throw new EndpointException("Could not look up the source endpoint " + details.host() + ":"
                        + details.port() + ": " + e.getMessage());
            }
            if (match.isEmpty()) {
                continue;
            }
            DatabaseEngine engine = match.get().engine();
            if (!engines.contains(engine)) {
                throw new EndpointException("The source endpoint " + details.host() + ":" + details.port()
                        + " is a " + engine + " database, not " + engineLabel + ".");
            }
            String runtimeId = RequestScopes.callAsService(run.accountId(), region,
                    () -> rdsLocator.ensureRuntime(match.get(), region))
                    .orElseThrow(() -> new EndpointException("The source database at " + details.host() + ":"
                            + details.port() + " is not running."));
            return new SourceDatabase(runtimeId, engine, details.database(), details.username(),
                    details.password());
        }
        throw new EndpointException("The source endpoint " + details.host() + ":" + details.port()
                + " does not name an RDS instance or Aurora cluster.");
    }

    /**
     * The Redshift cluster or Serverless workgroup the run's target endpoint names, which must be in the task's
     * account and Region, as AWS requires.
     *
     * @throws EndpointException when the endpoint names no such cluster or workgroup, or lacks credentials
     */
    public RedshiftTarget resolveRedshiftTarget(DmsMigrationRun run) {
        ConnectionDetails details = connectionDetails(run, run.targetEndpoint(), run.targetPassword(),
                "RedshiftSettings", REDSHIFT_DEFAULT_PORT, "target", true);
        RedshiftJdbcTargets.Backend backend;
        try {
            backend = awsShapedTarget(run, details)
                    .or(() -> redshiftTargets.resolveAdvertised(run.accountId(), run.region(), details.host(),
                            details.port(), details.database()))
                    .orElseThrow(() -> new EndpointException("The target endpoint " + details.host() + ":"
                            + details.port() + " does not name a Redshift cluster or workgroup in "
                            + run.region() + "."));
        } catch (AwsException | IllegalStateException e) {
            throw new EndpointException("Could not resolve the target endpoint " + details.host() + ":"
                    + details.port() + ": " + e.getMessage());
        }
        return new RedshiftTarget(backend, details.database(), details.username(), details.password());
    }

    /**
     * Opens a connection to the source, waiting for an auto-paused Aurora Serverless v2 cluster to resume; closing
     * the connection releases the backend.
     */
    public BackendConnection openSource(SourceDatabase source) throws SQLException, InterruptedException {
        return backendConnector.connect(source.runtimeId(), source.engine(), source.database(), source.username(),
                source.password(), true);
    }

    /**
     * Resolves the network address of {@code source} and acquires the gate lease keeping it awake, for a non-JDBC
     * client such as a MySQL binary log reader. Closing the returned endpoint releases the lease.
     */
    public SourceEndpoint openSourceEndpoint(SourceDatabase source) throws InterruptedException {
        if (backendGate == null || backendEndpointResolver == null) {
            throw new IllegalStateException("No RDS backend endpoint resolver is configured.");
        }
        RdsBackendGate.Lease lease = backendGate.enterRuntime(source.runtimeId(), true);
        try {
            EndpointInfo endpoint;
            try {
                endpoint = backendEndpointResolver.resolveBackendEndpoint(source.runtimeId(), source.engine());
            } catch (RuntimeException e) {
                throw new RdsBackendConnector.EndpointUnavailableException(source.runtimeId(), e);
            }
            return new SourceEndpoint(endpoint, lease);
        } catch (RuntimeException e) {
            lease.close();
            throw e;
        }
    }

    private Optional<RedshiftJdbcTargets.Backend> awsShapedTarget(DmsMigrationRun run, ConnectionDetails details) {
        RedshiftJdbcUrl url;
        try {
            url = RedshiftJdbcUrl.parse("jdbc:redshift://" + details.host() + ":" + details.port() + "/"
                    + details.database());
        } catch (IllegalArgumentException notAwsShaped) {
            return Optional.empty();
        }
        String hostRegion = redshiftHostRegion(details.host());
        if (hostRegion != null && !hostRegion.equals(run.region())) {
            throw new EndpointException("The target Redshift cluster " + details.host() + " is in " + hostRegion
                    + ", but it must be in the replication task's Region, " + run.region() + ".");
        }
        return Optional.of(redshiftTargets.resolveInRegion(run.accountId(), run.region(), url));
    }

    /** The Region an AWS-shaped Redshift cluster or Redshift Serverless workgroup host names, if any. */
    static String redshiftHostRegion(String host) {
        String region = AwsEndpoints.regionOfServiceHost(host, "redshift");
        return region != null ? region : AwsEndpoints.regionOfServiceHost(host, "redshift-serverless");
    }

    ConnectionDetails connectionDetails(DmsMigrationRun run, ObjectNode endpoint, String password,
                                        String settingsMember, int defaultPort, String role,
                                        boolean databaseRequired) {
        String endpointArn = JsonNodes.asText(endpoint.path("EndpointArn"), null);
        JsonNode settings = endpoint.path(settingsMember);
        String secretId = JsonNodes.asText(settings.path("SecretsManagerSecretId"), null);
        RoleSecret roleSecret = secretId == null ? null : readSecret(run, settings, secretId, settingsMember, role);
        JsonNode secret = roleSecret == null ? null : roleSecret.value();

        String username;
        String signInPassword;
        if (roleSecret != null) {
            DatabaseSecretCredentials credentials = secretCredentials(roleSecret, role);
            username = credentials.username();
            signInPassword = credentials.password();
        } else {
            username = JsonNodes.asText(endpoint.path("Username"), null);
            signInPassword = password;
            if (username == null || signInPassword == null) {
                throw new EndpointException("The " + role + " endpoint " + endpointArn
                        + " needs a Username and a Password, or " + settingsMember
                        + ".SecretsManagerSecretId.");
            }
        }

        String host = JsonNodes.asText(endpoint.path("ServerName"), null);
        if (host == null && secret != null) {
            host = JsonNodes.asText(secret.path("host"), null);
        }
        if (host == null || host.isBlank()) {
            throw new EndpointException("The " + role + " endpoint " + endpointArn + " has no ServerName.");
        }
        int port = endpoint.path("Port").asInt(0);
        if (port <= 0 && secret != null) {
            port = secret.path("port").asInt(0);
            if (port <= 0 && secret.path("port").isString()) {
                port = parsePort(secret.path("port").asString());
            }
        }
        if (port <= 0) {
            port = defaultPort;
        }
        String database = JsonNodes.asText(endpoint.path("DatabaseName"), null);
        if (databaseRequired && (database == null || database.isBlank())) {
            throw new EndpointException("The " + role + " endpoint " + endpointArn + " has no DatabaseName.");
        }
        return new ConnectionDetails(host, port, database, username, signInPassword);
    }

    /**
     * Reads the secret as the access role. A secret of another account is refused: its owner's resource policy is
     * not evaluated.
     */
    private RoleSecret readSecret(DmsMigrationRun run, JsonNode settings, String secretId, String settingsMember,
                                  String role) {
        String roleArn = JsonNodes.asText(settings.path("SecretsManagerAccessRoleArn"), null);
        if (roleArn == null) {
            throw new EndpointException("The " + role + " endpoint sets " + settingsMember
                    + ".SecretsManagerSecretId without SecretsManagerAccessRoleArn.");
        }
        AwsArnUtils.Arn named = AwsArnUtils.isArn(secretId) ? AwsArnUtils.parse(secretId) : null;
        if (named != null && named.accountId() != null && !named.accountId().isBlank()
                && !named.accountId().equals(run.accountId())) {
            throw new EndpointException("The " + role + " endpoint names the secret " + secretId + " of account "
                    + named.accountId() + "; only a secret of the task's account " + run.accountId()
                    + " can be read.");
        }
        try {
            return secretReader.read(roleArn, run.accountId(), DMS_PRINCIPAL, secretId, run.region());
        } catch (SecretReadException e) {
            throw new EndpointException("The " + role + " endpoint cannot read its secret " + secretId + ": "
                    + e.getMessage());
        }
    }

    private static DatabaseSecretCredentials secretCredentials(RoleSecret secret, String role) {
        try {
            return secret.credentials();
        } catch (SecretReadException e) {
            throw new EndpointException("The secret " + secret.arn() + " of the " + role
                    + " endpoint does not hold a username and a password.");
        }
    }

    private static int parsePort(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException notANumber) {
            // A port the secret cannot give falls back to the endpoint's default port.
            return 0;
        }
    }
}
