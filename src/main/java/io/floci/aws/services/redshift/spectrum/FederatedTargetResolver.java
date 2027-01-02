package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.rds.RdsEndpointLocator;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.container.RdsBackendEndpointResolver;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.RoleSecretReader.SecretReadException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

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

    /** The namespace of Amazon Redshift, the service reading a federated query's secret as its role. */
    private static final String SERVICE = "redshift";

    private final RdsEndpointLocator endpointLocator;
    private final RoleSecretReader secretReader;
    private final String defaultRegion;
    private final ConnectionOpener connectionOpener;
    private final RdsBackendConnector backendConnector;

    @FunctionalInterface
    interface ConnectionOpener {
        Connection open(String url, Properties properties) throws SQLException;
    }

    record ResolvedBackend(String runtimeId, DatabaseEngine engine, String database,
                           String username, String password) { }

    @Inject
    public FederatedTargetResolver(RdsEndpointLocator endpointLocator, RdsBackendGate backendGate,
                                   RdsBackendEndpointResolver backendEndpointResolver,
                                   RoleSecretReader secretReader, RegionResolver regionResolver) {
        this(endpointLocator, backendGate, backendEndpointResolver, secretReader, regionResolver.getDefaultRegion(),
                JdbcConnections::open);
    }

    FederatedTargetResolver(RdsEndpointLocator endpointLocator, RdsBackendGate backendGate,
                            RdsBackendEndpointResolver backendEndpointResolver,
                            RoleSecretReader secretReader, String defaultRegion,
                            ConnectionOpener connectionOpener) {
        this.endpointLocator = endpointLocator;
        this.secretReader = secretReader;
        this.defaultRegion = defaultRegion;
        this.connectionOpener = connectionOpener;
        this.backendConnector = new RdsBackendConnector(backendGate, backendEndpointResolver,
                this::openWithReadTimeout);
    }

    ResolvedBackend resolve(FederatedSchemaBinding binding, RedshiftRoleCaller caller, String clusterRegion) {
        String accountId = caller.accountId();
        String fallbackRegion = clusterRegion != null && !clusterRegion.isBlank() ? clusterRegion : defaultRegion;
        String secretRegion = AwsArnUtils.regionOrDefault(binding.secretArn(), fallbackRegion);
        DatabaseSecretCredentials credentials = readSecret(binding, caller, fallbackRegion);
        String endpointRegion = RdsEndpointLocator.regionOfHost(binding.uri());

        for (String region : candidateRegions(clusterRegion, endpointRegion, secretRegion, defaultRegion)) {
            Optional<ResolvedBackend> found = RequestScopes.callAs(accountId, region,
                    () -> findInRegion(binding, accountId, region, credentials));
            if (found.isPresent()) {
                return found.get();
            }
        }

        throw new SpectrumSqlException("08001", "Could not resolve federated endpoint '"
                + binding.uri() + ":" + binding.port() + "' to a local RDS instance or Aurora cluster");
    }

    BackendConnection openConnection(ResolvedBackend target) throws SQLException {
        if (target.engine() != DatabaseEngine.POSTGRES && target.engine() != DatabaseEngine.MYSQL) {
            throw new SpectrumSqlException("0A000", "Federated queries are not supported for engine " + target.engine());
        }
        try {
            return backendConnector.connect(target.runtimeId(), target.engine(), target.database(),
                    target.username(), target.password(), true);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SpectrumReadException("58030",
                    "Interrupted while waiting for federated RDS backend to resume", exception);
        } catch (RdsBackendConnector.EndpointUnavailableException exception) {
            throw new SpectrumReadException("08001", "Federated RDS backend is unavailable: "
                    + exception.getCause().getMessage(), exception);
        } catch (IllegalStateException | IllegalArgumentException | RdsBackendGate.ResumingException exception) {
            throw new SpectrumReadException("08001",
                    "Federated RDS backend is unavailable: " + exception.getMessage(), exception);
        }
    }

    private Connection openWithReadTimeout(DatabaseEngine engine, EndpointInfo endpoint, String database,
                                           String username, String password) throws SQLException {
        Properties properties = RdsBackendConnector.connectionProperties(engine, username, password);
        // MySQL Connector/J expects milliseconds; the PostgreSQL driver expects seconds.
        properties.setProperty("socketTimeout", engine == DatabaseEngine.MYSQL ? "30000" : "30");
        String url = engine == DatabaseEngine.MYSQL
                ? RdsBackendConnector.mysqlJdbcUrlRequiringTls(endpoint.host(), endpoint.port(), database)
                : RdsBackendConnector.jdbcUrl(engine, endpoint.host(), endpoint.port(), database);
        return connectionOpener.open(url, properties);
    }

    private DatabaseSecretCredentials readSecret(FederatedSchemaBinding binding, RedshiftRoleCaller caller,
                                                 String fallbackRegion) {
        try {
            return secretReader.read(SERVICE, binding.iamRoleArn(), caller.accountId(), caller.service(),
                    binding.secretArn(), fallbackRegion).credentials();
        } catch (SecretReadException e) {
            throw new SpectrumSqlException(
                    e.failure() == RoleSecretReader.Failure.ACCESS_DENIED ? "42501" : "08001", e.getMessage());
        }
    }

    private Optional<ResolvedBackend> findInRegion(FederatedSchemaBinding binding, String accountId,
                                                   String region, DatabaseSecretCredentials credentials) {
        Optional<RdsEndpointLocator.Match> match;
        try {
            match = endpointLocator.find(accountId, region, binding.uri(), binding.port());
        } catch (AwsException exception) {
            String errorCode = exception.getErrorCode();
            String sqlState = ("AccessDenied".equals(errorCode) || "AccessDeniedException".equals(errorCode))
                    ? "42501"
                    : "58030";
            throw new SpectrumSqlException(sqlState,
                    "Failed to describe RDS cluster endpoints: " + exception.getMessage());
        }
        if (match.isEmpty()) {
            return Optional.empty();
        }
        requireEngine(binding, match.get().engine());
        String runtimeId = endpointLocator.ensureRuntime(match.get(), region)
                .orElseThrow(() -> new SpectrumSqlException("08001", "Federated RDS backend for '"
                        + binding.uri() + ":" + binding.port() + "' is not running"));
        return Optional.of(new ResolvedBackend(runtimeId, match.get().engine(), binding.federatedDatabase(),
                credentials.username(), credentials.password()));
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

    private static List<String> candidateRegions(String clusterRegion, String endpointRegion, String secretRegion,
                                                 String defaultRegion) {
        List<String> regions = new ArrayList<>();
        addIfPresent(regions, clusterRegion);
        addIfPresent(regions, endpointRegion);
        addIfPresent(regions, secretRegion);
        if (regions.isEmpty() && defaultRegion != null && !defaultRegion.isBlank()) {
            regions.add(defaultRegion);
        }
        return regions;
    }

    private static void addIfPresent(List<String> regions, String region) {
        if (region != null && !region.isBlank() && !regions.contains(region)) {
            regions.add(region);
        }
    }
}
