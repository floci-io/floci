package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsBackendEndpointResolver;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

/**
 * Resolves a {@link FederatedSchemaBinding}'s {@code URI}, {@code PORT}, {@code IAM_ROLE}, and {@code SECRET_ARN}
 * to a running local RDS instance or Aurora cluster backend and opens JDBC connections to it.
 */
@ApplicationScoped
public class FederatedTargetResolver {
    private static final String REDSHIFT_PRINCIPAL = ServicePrincipals.of("redshift");
    private static final String DEFAULT_REGION = "us-east-1";

    private final RdsService rdsService;
    private final RdsBackendGate backendGate;
    private final RdsBackendEndpointResolver backendEndpointResolver;
    private final SecretsManagerService secretsManagerService;
    private final ServiceRoleAuthorizer authorizer;
    private final ObjectMapper objectMapper;
    private final ConnectionOpener connectionOpener;

    @FunctionalInterface
    interface ConnectionOpener {
        Connection open(String url, Properties properties) throws SQLException;
    }

    record ResolvedBackend(String runtimeId, DatabaseEngine engine, String database,
                           String username, String password) { }

    static final class JdbcHandle implements AutoCloseable {
        private final Connection connection;
        private final RdsBackendGate.Lease lease;

        JdbcHandle(Connection connection, RdsBackendGate.Lease lease) {
            this.connection = connection;
            this.lease = lease;
        }

        Connection connection() {
            return connection;
        }

        @Override
        public void close() throws SQLException {
            SQLException failure = null;
            try {
                if (connection != null) {
                    connection.close();
                }
            } catch (SQLException exception) {
                failure = exception;
            } finally {
                if (lease != null) {
                    lease.close();
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    @Inject
    public FederatedTargetResolver(RdsService rdsService, RdsBackendGate backendGate,
                                   RdsBackendEndpointResolver backendEndpointResolver,
                                   SecretsManagerService secretsManagerService,
                                   ServiceRoleAuthorizer authorizer, ObjectMapper objectMapper) {
        this(rdsService, backendGate, backendEndpointResolver, secretsManagerService, authorizer, objectMapper,
                JdbcConnections::open);
    }

    FederatedTargetResolver(RdsService rdsService, RdsBackendGate backendGate,
                            RdsBackendEndpointResolver backendEndpointResolver,
                            SecretsManagerService secretsManagerService,
                            ServiceRoleAuthorizer authorizer, ObjectMapper objectMapper,
                            ConnectionOpener connectionOpener) {
        this.rdsService = rdsService;
        this.backendGate = backendGate;
        this.backendEndpointResolver = backendEndpointResolver;
        this.secretsManagerService = secretsManagerService;
        this.authorizer = authorizer;
        this.objectMapper = objectMapper;
        this.connectionOpener = connectionOpener;
    }

    ResolvedBackend resolve(FederatedSchemaBinding binding, String accountId, String clusterRegion) {
        Optional<String> refusal = authorizer.refusal(binding.iamRoleArn(), accountId, REDSHIFT_PRINCIPAL, null,
                List.of(new Permission("secretsmanager:GetSecretValue", binding.secretArn())));
        if (refusal.isPresent()) {
            throw new SpectrumSqlException("42501", refusal.get());
        }

        String secretRegion = secretRegion(binding.secretArn(), clusterRegion);
        DatabaseSecretCredentials credentials = readSecret(binding.secretArn(), accountId, secretRegion);

        for (String region : candidateRegions(clusterRegion, secretRegion)) {
            Optional<ResolvedBackend> found = RequestScopes.callAs(accountId, region,
                    () -> findInRegion(binding, accountId, region, credentials));
            if (found.isPresent()) {
                return found.get();
            }
        }

        throw new SpectrumSqlException("08001", "Could not resolve federated endpoint '"
                + binding.uri() + ":" + binding.port() + "' to a local RDS instance or Aurora cluster");
    }

    JdbcHandle openConnection(ResolvedBackend target) throws SQLException {
        RdsBackendGate.Lease lease;
        try {
            lease = backendGate.enterRuntime(target.runtimeId(), true);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SpectrumReadException("58030",
                    "Interrupted while waiting for federated RDS backend to resume", exception);
        }
        try {
            EndpointInfo endpoint = backendEndpointResolver.resolveBackendEndpoint(target.runtimeId(), target.engine());
            String url = buildJdbcUrl(target.engine(), endpoint.host(), endpoint.port(), target.database());
            Properties properties = new Properties();
            properties.setProperty("user", target.username());
            properties.setProperty("password", target.password());
            properties.setProperty("connectTimeout", "5");
            Connection connection = connectionOpener.open(url, properties);
            return new JdbcHandle(connection, lease);
        } catch (IllegalStateException | IllegalArgumentException | RdsBackendGate.ResumingException exception) {
            lease.close();
            throw new SpectrumReadException("08001",
                    "Federated RDS backend is unavailable: " + exception.getMessage(), exception);
        } catch (SQLException | RuntimeException exception) {
            lease.close();
            throw exception;
        }
    }

    static String buildJdbcUrl(DatabaseEngine engine, String host, int port, String database) {
        String encodedDb = URLEncoder.encode(database, StandardCharsets.UTF_8).replace("+", "%20");
        if (engine != DatabaseEngine.POSTGRES) {
            throw new SpectrumSqlException("0A000", "Federated queries are not supported for engine " + engine);
        }
        return "jdbc:postgresql://" + host + ":" + port + "/" + encodedDb + "?sslmode=disable";
    }

    private DatabaseSecretCredentials readSecret(String secretArn, String accountId, String secretRegion) {
        SecretVersion secret;
        try {
            secret = RequestScopes.callAs(accountId, secretRegion,
                    () -> secretsManagerService.getSecretValue(secretArn, null, null, secretRegion));
        } catch (AwsException exception) {
            throw new SpectrumSqlException("08001",
                    "Failed to read secret '" + secretArn + "': " + exception.getMessage());
        }
        return DatabaseSecretCredentials.parse(objectMapper, secret.getSecretString())
                .orElseThrow(() -> new SpectrumSqlException("08001",
                        "Secret '" + secretArn + "' does not contain username and password"));
    }

    private Optional<ResolvedBackend> findInRegion(FederatedSchemaBinding binding, String accountId,
                                                   String region, DatabaseSecretCredentials credentials) {
        for (DbInstance instance : rdsService.listDbInstances(null, region)) {
            if (matchesInstance(instance, accountId, region, binding.uri(), binding.port())) {
                requireEngine(binding, instance.getEngine());
                DbInstance resolved = hasRuntime(instance.getContainerHost(), instance.getContainerPort())
                        ? instance
                        : rdsService.ensureInstanceBackend(instance.getDbInstanceIdentifier(), region);
                requireRuntime(resolved.getContainerHost(), resolved.getContainerPort(),
                        binding.uri(), binding.port());
                return Optional.of(new ResolvedBackend(rdsService.instanceBackendRuntimeId(resolved),
                        resolved.getEngine(), binding.federatedDatabase(),
                        credentials.username(), credentials.password()));
            }
        }
        for (DbCluster cluster : rdsService.listDbClusters(null, region)) {
            if (matchesCluster(cluster, accountId, region, binding.uri(), binding.port())) {
                requireEngine(binding, cluster.getEngine());
                DbCluster resolved = hasRuntime(cluster.getContainerHost(), cluster.getContainerPort())
                        ? cluster
                        : rdsService.ensureClusterBackend(cluster.getDbClusterIdentifier(), region);
                requireRuntime(resolved.getContainerHost(), resolved.getContainerPort(),
                        binding.uri(), binding.port());
                return Optional.of(new ResolvedBackend(resolved.getDbClusterArn(),
                        resolved.getEngine(), binding.federatedDatabase(),
                        credentials.username(), credentials.password()));
            }
        }
        return Optional.empty();
    }

    private boolean matchesInstance(DbInstance instance, String accountId, String region, String uri, int port) {
        int connectablePort = safeConnectablePort(instance);
        if (matchesEndpoint(instance.getEndpoint(), connectablePort, uri, port)) {
            return true;
        }
        String awsHost = AwsEndpoints.rdsInstanceHost(instance.getDbInstanceIdentifier(), accountId, region);
        return awsHost.equalsIgnoreCase(uri) && matchesPort(instance.getEndpoint(), connectablePort, port);
    }

    private boolean matchesCluster(DbCluster cluster, String accountId, String region, String uri, int port) {
        int connectablePort = safeConnectablePort(cluster);
        if (matchesEndpoint(cluster.getEndpoint(), connectablePort, uri, port)
                || matchesEndpoint(cluster.getReaderEndpoint(), connectablePort, uri, port)) {
            return true;
        }
        String writerHost = AwsEndpoints.rdsClusterEndpointHost(
                cluster.getDbClusterIdentifier(), "cluster", accountId, region);
        String readerHost = AwsEndpoints.rdsClusterEndpointHost(
                cluster.getDbClusterIdentifier(), "cluster-ro", accountId, region);
        if ((writerHost.equalsIgnoreCase(uri) || readerHost.equalsIgnoreCase(uri))
                && matchesPort(cluster.getEndpoint(), connectablePort, port)) {
            return true;
        }
        RdsService.ClusterEndpointPage customEndpoints;
        try {
            customEndpoints = rdsService.describeDbClusterEndpoints(
                    region, cluster.getDbClusterIdentifier(), null, null, null, null);
        } catch (AwsException ignored) {
            return false;
        }
        if (customEndpoints != null && customEndpoints.endpoints() != null) {
            for (DbClusterEndpoint custom : customEndpoints.endpoints()) {
                if (custom.getEndpoint() != null && custom.getEndpoint().equalsIgnoreCase(uri)
                        && matchesPort(cluster.getEndpoint(), connectablePort, port)) {
                    return true;
                }
            }
        }
        return false;
    }

    private int safeConnectablePort(DbInstance instance) {
        return instance.getEndpoint() == null ? -1 : rdsService.connectablePort(instance);
    }

    private int safeConnectablePort(DbCluster cluster) {
        return cluster.getEndpoint() == null ? -1 : rdsService.connectablePort(cluster);
    }

    private static boolean matchesEndpoint(DbEndpoint endpoint, int connectablePort, String uri, int port) {
        return endpoint != null && endpoint.address() != null
                && endpoint.address().equalsIgnoreCase(uri)
                && matchesPort(endpoint, connectablePort, port);
    }

    private static boolean matchesPort(DbEndpoint endpoint, int connectablePort, int port) {
        return (endpoint != null && endpoint.port() == port)
                || (connectablePort > 0 && connectablePort == port);
    }

    private static void requireEngine(FederatedSchemaBinding binding, DatabaseEngine actual) {
        DatabaseEngine expected = switch (binding.engine()) {
            case POSTGRES -> DatabaseEngine.POSTGRES;
            case MYSQL -> DatabaseEngine.MYSQL;
        };
        if (actual != expected) {
            throw new SpectrumSqlException("0A000",
                    "Federated schema '" + binding.schemaName() + "' expects " + binding.engine().displayName()
                            + " but resolved RDS endpoint runs " + actual);
        }
    }

    private static boolean hasRuntime(String host, int port) {
        return host != null && !host.isBlank() && port > 0;
    }

    private static void requireRuntime(String host, int port, String uri, int targetPort) {
        if (!hasRuntime(host, port)) {
            throw new SpectrumSqlException("08001",
                    "Federated RDS backend for '" + uri + ":" + targetPort + "' is not running");
        }
    }

    private static String secretRegion(String secretArn, String fallbackRegion) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(secretArn);
            if (parsed.region() != null && !parsed.region().isBlank()) {
                return parsed.region();
            }
        } catch (IllegalArgumentException ignored) {
            // Fall back to the cluster region below when secretArn carries no region.
        }
        return fallbackRegion != null && !fallbackRegion.isBlank() ? fallbackRegion : DEFAULT_REGION;
    }

    private static List<String> candidateRegions(String clusterRegion, String secretRegion) {
        List<String> regions = new ArrayList<>();
        if (clusterRegion != null && !clusterRegion.isBlank()) {
            regions.add(clusterRegion);
        }
        if (secretRegion != null && !secretRegion.isBlank() && !regions.contains(secretRegion)) {
            regions.add(secretRegion);
        }
        if (regions.isEmpty()) {
            regions.add(DEFAULT_REGION);
        }
        return regions;
    }
}
