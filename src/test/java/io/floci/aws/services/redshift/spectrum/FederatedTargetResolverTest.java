package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.iam.ServiceCaller;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.rds.RdsEndpointLocator;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.container.RdsBackendEndpointResolver;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import io.floci.aws.services.redshift.spectrum.FederatedTargetResolver.ResolvedBackend;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FederatedTargetResolverTest {
    private static final String ACCOUNT = "000000000000";
    private static final RedshiftRoleCaller CALLER = new RedshiftRoleCaller(ACCOUNT, null);
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final String SECRET_ARN = "arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf";

    private RdsService rdsService;
    private RdsBackendGate backendGate;
    private RdsBackendEndpointResolver endpointResolver;
    private SecretsManagerService secretsManager;
    private ServiceRoleAuthorizer authorizer;
    private FederatedTargetResolver resolver;
    private AtomicReference<String> openedUrl;
    private AtomicReference<Properties> openedProps;

    @BeforeEach
    void setUp() {
        rdsService = mock(RdsService.class);
        backendGate = mock(RdsBackendGate.class);
        endpointResolver = mock(RdsBackendEndpointResolver.class);
        secretsManager = mock(SecretsManagerService.class);
        authorizer = mock(ServiceRoleAuthorizer.class);
        openedUrl = new AtomicReference<>();
        openedProps = new AtomicReference<>();

        when(authorizer.refusal(any(), any(), any(ServiceCaller.class), anyList())).thenReturn(Optional.empty());
        SecretVersion secret = new SecretVersion();
        secret.setSecretString("{\"username\":\"pguser\",\"password\":\"pgpass\"}");
        when(secretsManager.getSecretValue(eq(SECRET_ARN), isNull(), isNull(), eq(REGION))).thenReturn(secret);
        Secret described = new Secret();
        described.setArn(SECRET_ARN);
        when(secretsManager.describeSecret(SECRET_ARN, REGION)).thenReturn(described);
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of());
        when(rdsService.listDbClusters(isNull(), eq(REGION))).thenReturn(List.of());

        resolver = new FederatedTargetResolver(new RdsEndpointLocator(rdsService), backendGate, endpointResolver,
                new RoleSecretReader(secretsManager, authorizer, JacksonConfig.jsonMapper()), REGION, (String url, Properties props) -> {
                    openedUrl.set(url);
                    openedProps.set(props);
                    return mock(Connection.class);
                });
    }

    private static FederatedSchemaBinding binding(FederatedEngine engine, String uri, int port) {
        return new FederatedSchemaBinding(ACCOUNT, ACCOUNT + ":c", "dev", "apg", engine,
                "orders", engine == FederatedEngine.POSTGRES ? "public" : null,
                uri, port, ROLE, SECRET_ARN);
    }

    @Test
    void resolvesStandalonePostgresInstanceAndOpensConnectionThroughGateAndEndpointResolver() throws Exception {
        DbInstance instance = new DbInstance();
        instance.setDbInstanceIdentifier("pg-1");
        instance.setDbInstanceArn("arn:aws:rds:us-east-1:000000000000:db:pg-1");
        instance.setEngine(DatabaseEngine.POSTGRES);
        instance.setEndpoint(new DbEndpoint("localhost", 15432));
        instance.setContainerHost("pg-backend.internal");
        instance.setContainerPort(55432);
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of(instance));
        when(rdsService.connectablePort(instance)).thenReturn(15432);
        when(rdsService.instanceBackendRuntimeId(instance)).thenReturn(instance.getDbInstanceArn());

        RdsBackendGate.Lease lease = mock(RdsBackendGate.Lease.class);
        when(backendGate.enterRuntime(instance.getDbInstanceArn(), true)).thenReturn(lease);
        when(endpointResolver.resolveBackendEndpoint(instance.getDbInstanceArn(), DatabaseEngine.POSTGRES))
                .thenReturn(new EndpointInfo("pg-backend.internal", 55432));

        ResolvedBackend resolved = resolver.resolve(binding(FederatedEngine.POSTGRES, "localhost", 15432), CALLER, REGION);
        assertThat(resolved.runtimeId(), equalTo(instance.getDbInstanceArn()));
        assertThat(resolved.username(), equalTo("pguser"));

        try (RdsBackendConnector.BackendConnection handle = resolver.openConnection(resolved)) {
            assertThat(openedUrl.get(), equalTo("jdbc:postgresql://pg-backend.internal:55432/orders?sslmode=disable"));
            assertThat(openedProps.get().getProperty("connectTimeout"), equalTo("5"));
            assertThat(openedProps.get().getProperty("socketTimeout"), equalTo("30"));
        }
        verify(lease).close();
    }

    @Test
    void resolvesAuroraMysqlClusterAndOpensConnectionWithMillisecondTimeouts() throws Exception {
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier("aurora-my");
        cluster.setDbClusterArn("arn:aws:rds:us-east-1:000000000000:cluster:aurora-my");
        cluster.setEngine(DatabaseEngine.MYSQL);
        cluster.setEndpoint(new DbEndpoint("aurora-my.local", 13306));
        cluster.setContainerHost("my-backend.internal");
        cluster.setContainerPort(53306);
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of());
        when(rdsService.listDbClusters(isNull(), eq(REGION))).thenReturn(List.of(cluster));
        when(rdsService.connectablePort(cluster)).thenReturn(13306);

        RdsBackendGate.Lease lease = mock(RdsBackendGate.Lease.class);
        when(backendGate.enterRuntime(cluster.getDbClusterArn(), true)).thenReturn(lease);
        when(endpointResolver.resolveBackendEndpoint(cluster.getDbClusterArn(), DatabaseEngine.MYSQL))
                .thenReturn(new EndpointInfo("my-backend.internal", 53306));

        ResolvedBackend resolved = resolver.resolve(binding(FederatedEngine.MYSQL, "aurora-my.local", 13306), CALLER, REGION);
        assertThat(resolved.engine(), equalTo(DatabaseEngine.MYSQL));

        try (RdsBackendConnector.BackendConnection handle = resolver.openConnection(resolved)) {
            assertThat(openedUrl.get(), equalTo(
                    "jdbc:mysql://my-backend.internal:53306/orders?sslMode=REQUIRED&allowPublicKeyRetrieval=false"));
            assertThat(openedProps.get().getProperty("connectTimeout"), equalTo("5000"));
            assertThat(openedProps.get().getProperty("socketTimeout"), equalTo("30000"));
        }
        verify(lease).close();
    }

    @Test
    void resolvesAuroraClusterByReaderOrCustomEndpoint() {
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier("aurora-1");
        cluster.setDbClusterArn("arn:aws:rds:us-east-1:000000000000:cluster:aurora-1");
        cluster.setEngine(DatabaseEngine.POSTGRES);
        cluster.setEndpoint(new DbEndpoint("aurora-writer.local", 25432));
        cluster.setReaderEndpoint(new DbEndpoint("aurora-reader.local", 25432));
        cluster.setContainerHost("pg-backend.internal");
        cluster.setContainerPort(55433);

        DbClusterEndpoint custom = new DbClusterEndpoint();
        custom.setDbClusterEndpointIdentifier("reporting");
        custom.setEndpoint("reporting.custom.local");

        when(rdsService.listDbClusters(isNull(), eq(REGION))).thenReturn(List.of(cluster));
        when(rdsService.connectablePort(cluster)).thenReturn(25432);
        when(rdsService.describeDbClusterEndpoints(eq(REGION), eq("aurora-1"), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(new RdsService.ClusterEndpointPage(List.of(custom), null));

        ResolvedBackend byReader = resolver.resolve(
                binding(FederatedEngine.POSTGRES, "aurora-reader.local", 25432), CALLER, REGION);
        assertThat(byReader.runtimeId(), equalTo(cluster.getDbClusterArn()));

        ResolvedBackend byCustom = resolver.resolve(
                binding(FederatedEngine.POSTGRES, "reporting.custom.local", 25432), CALLER, REGION);
        assertThat(byCustom.runtimeId(), equalTo(cluster.getDbClusterArn()));
    }

    @Test
    void rejectsUnauthorizedIamRoleWithSqlState42501() {
        when(authorizer.refusal(eq(ROLE), eq(ACCOUNT), eq(ServiceCaller.of(ServicePrincipals.of("redshift"), null, ACCOUNT)), anyList()))
                .thenReturn(Optional.of("Role is not authorized to read secret"));

        SpectrumSqlException error = assertThrows(SpectrumSqlException.class,
                () -> resolver.resolve(binding(FederatedEngine.POSTGRES, "localhost", 5432), CALLER, REGION));

        assertThat(error.sqlState(), equalTo("42501"));
        assertThat(error.getMessage(), containsString("not authorized"));
    }

    @Test
    void rejectsEngineMismatchAndUnmatchedEndpointsAndMissingSecret() {
        DbInstance mysql = new DbInstance();
        mysql.setDbInstanceIdentifier("my-1");
        mysql.setEngine(DatabaseEngine.MYSQL);
        mysql.setEndpoint(new DbEndpoint("mysql.local", 13306));
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of(mysql));
        when(rdsService.connectablePort(mysql)).thenReturn(13306);

        SpectrumSqlException mismatch = assertThrows(SpectrumSqlException.class,
                () -> resolver.resolve(binding(FederatedEngine.POSTGRES, "mysql.local", 13306), CALLER, REGION));
        assertThat(mismatch.sqlState(), equalTo("0A000"));

        SpectrumSqlException missing = assertThrows(SpectrumSqlException.class,
                () -> resolver.resolve(binding(FederatedEngine.POSTGRES, "unknown.local", 5432), CALLER, REGION));
        assertThat(missing.sqlState(), equalTo("08001"));

        when(secretsManager.getSecretValue(eq(SECRET_ARN), isNull(), isNull(), eq(REGION)))
                .thenThrow(new AwsException("ResourceNotFoundException", "Secret not found", 404));
        SpectrumSqlException secretErr = assertThrows(SpectrumSqlException.class,
                () -> resolver.resolve(binding(FederatedEngine.POSTGRES, "localhost", 5432), CALLER, REGION));
        assertThat(secretErr.sqlState(), equalTo("08001"));
    }

    @Test
    void skipsInstancesWithNullEndpointAndWrapsStoppedContainerInOpenConnection() throws Exception {
        DbInstance creating = new DbInstance();
        creating.setDbInstanceIdentifier("creating-1");
        creating.setEngine(DatabaseEngine.POSTGRES);
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of(creating));
        when(rdsService.connectablePort(creating)).thenThrow(new NullPointerException("endpoint is null"));

        SpectrumSqlException missing = assertThrows(SpectrumSqlException.class,
                () -> resolver.resolve(binding(FederatedEngine.POSTGRES, "localhost", 5432), CALLER, REGION));
        assertThat(missing.sqlState(), equalTo("08001"));

        RdsBackendGate.Lease lease = mock(RdsBackendGate.Lease.class);
        when(backendGate.enterRuntime("runtime-stopped", true)).thenReturn(lease);
        when(endpointResolver.resolveBackendEndpoint("runtime-stopped", DatabaseEngine.POSTGRES))
                .thenThrow(new IllegalStateException("RDS runtime has no active container"));

        SpectrumReadException stopped = assertThrows(SpectrumReadException.class,
                () -> resolver.openConnection(new ResolvedBackend("runtime-stopped", DatabaseEngine.POSTGRES,
                        "orders", "pguser", "pgpass")));
        assertThat(stopped.sqlState(), equalTo("08001"));
        verify(lease).close();
    }

    @Test
    void resolvesCrossRegionRdsEndpointFromHostnameAndPropagatesDescribeFailure() {
        String euRegion = "eu-west-1";
        String euHost = "pg-eu.abcdefghijkl.eu-west-1.rds.amazonaws.com";
        DbInstance euInstance = new DbInstance();
        euInstance.setDbInstanceIdentifier("pg-eu");
        euInstance.setDbInstanceArn("arn:aws:rds:eu-west-1:000000000000:db:pg-eu");
        euInstance.setEngine(DatabaseEngine.POSTGRES);
        euInstance.setEndpoint(new DbEndpoint(euHost, 5432));
        euInstance.setContainerHost("pg-eu.internal");
        euInstance.setContainerPort(55434);
        when(rdsService.listDbInstances(isNull(), eq(euRegion))).thenReturn(List.of(euInstance));
        when(rdsService.listDbClusters(isNull(), eq(euRegion))).thenReturn(List.of());
        when(rdsService.connectablePort(euInstance)).thenReturn(5432);
        when(rdsService.instanceBackendRuntimeId(euInstance)).thenReturn(euInstance.getDbInstanceArn());

        ResolvedBackend resolved = resolver.resolve(binding(FederatedEngine.POSTGRES, euHost, 5432), CALLER, REGION);
        assertThat(resolved.runtimeId(), equalTo(euInstance.getDbInstanceArn()));

        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier("aurora-err");
        cluster.setDbClusterArn("arn:aws:rds:us-east-1:000000000000:cluster:aurora-err");
        cluster.setEngine(DatabaseEngine.POSTGRES);
        cluster.setEndpoint(new DbEndpoint("aurora-err.local", 5432));
        when(rdsService.listDbClusters(isNull(), eq(REGION))).thenReturn(List.of(cluster));
        when(rdsService.connectablePort(cluster)).thenReturn(5432);
        when(rdsService.describeDbClusterEndpoints(eq(REGION), eq("aurora-err"), isNull(), isNull(), isNull(), isNull()))
                .thenThrow(new AwsException("AccessDeniedException", "Not allowed", 403));

        SpectrumSqlException describeError = assertThrows(SpectrumSqlException.class,
                () -> resolver.resolve(binding(FederatedEngine.POSTGRES, "other.custom.local", 5432), CALLER, REGION));
        assertThat(describeError.sqlState(), equalTo("42501"));
    }
}
