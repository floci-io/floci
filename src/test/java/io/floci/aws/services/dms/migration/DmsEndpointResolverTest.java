package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.EndpointException;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.RedshiftTarget;
import io.floci.aws.services.dms.migration.DmsEndpointResolver.SourceDatabase;
import io.floci.aws.services.iam.ServiceCaller;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.rds.RdsEndpointLocator;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsBackendConnector;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.container.RdsBackendEndpointResolver;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.redshift.RedshiftJdbcTargets;
import io.floci.aws.services.redshift.RedshiftJdbcUrl;
import io.floci.aws.services.secretsmanager.RoleSecretReader;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DmsEndpointResolverTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/dms-secrets";
    private static final String SECRET = "arn:aws:secretsmanager:us-east-1:000000000000:secret:src-AbCdEf";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private RdsService rdsService;
    private RdsBackendGate gate;
    private RdsBackendEndpointResolver backendEndpoints;
    private RedshiftJdbcTargets redshiftTargets;
    private SecretsManagerService secretsManager;
    private ServiceRoleAuthorizer authorizer;
    private AtomicReference<String> openedWith;
    private DmsEndpointResolver resolver;

    @BeforeEach
    void setUp() {
        rdsService = mock(RdsService.class);
        gate = mock(RdsBackendGate.class);
        backendEndpoints = mock(RdsBackendEndpointResolver.class);
        redshiftTargets = mock(RedshiftJdbcTargets.class);
        secretsManager = mock(SecretsManagerService.class);
        authorizer = mock(ServiceRoleAuthorizer.class);
        openedWith = new AtomicReference<>();
        when(rdsService.listDbInstances(isNull(), any())).thenReturn(List.of());
        when(rdsService.listDbClusters(isNull(), any())).thenReturn(List.of());
        when(authorizer.refusal(any(), any(), any(ServiceCaller.class), anyList())).thenReturn(Optional.empty());
        RdsBackendConnector connector = new RdsBackendConnector(gate, backendEndpoints,
                (engine, endpoint, database, username, password) -> {
                    openedWith.set(endpoint.host() + ":" + endpoint.port() + "/" + database + " as " + username
                            + "/" + password);
                    return mock(Connection.class);
                });
        resolver = new DmsEndpointResolver(new RdsEndpointLocator(rdsService), gate, backendEndpoints, connector,
                redshiftTargets, new RoleSecretReader(secretsManager, authorizer, JSON));
    }

    private static ObjectNode endpoint(String json) {
        return (ObjectNode) JSON.readTree(json);
    }

    private DbInstance postgresInstance(DatabaseEngine engine) {
        DbInstance instance = new DbInstance();
        instance.setDbInstanceIdentifier("src");
        instance.setDbInstanceArn("arn:aws:rds:us-east-1:000000000000:db:src");
        instance.setEngine(engine);
        instance.setEndpoint(new DbEndpoint("localhost", 15432));
        instance.setContainerHost("src.internal");
        instance.setContainerPort(5432);
        when(rdsService.listDbInstances(isNull(), eq(REGION))).thenReturn(List.of(instance));
        when(rdsService.instanceBackendRuntimeId(instance)).thenReturn("runtime-src");
        return instance;
    }

    private void secret(String json) {
        secret(SECRET, json);
    }

    private void secret(String secretId, String json) {
        Secret described = new Secret();
        described.setArn(SECRET);
        when(secretsManager.describeSecret(secretId, REGION)).thenReturn(described);
        SecretVersion version = new SecretVersion();
        version.setSecretString(json);
        when(secretsManager.getSecretValue(SECRET, null, null, REGION)).thenReturn(version);
    }

    @Test
    void aSourceNamedByItsEndpointResolvesToTheInstanceAndSignsInWithTheStoredPassword() throws Exception {
        postgresInstance(DatabaseEngine.POSTGRES);
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                + "\"DatabaseName\":\"shop\",\"Username\":\"admin\"}"), "s3cret", endpoint("{}"), null);

        SourceDatabase source = resolver.resolvePostgresSource(run);

        assertEquals(new SourceDatabase("runtime-src", DatabaseEngine.POSTGRES, "shop", "admin", "s3cret"), source);
        assertFalse(source.toString().contains("s3cret"));

        RdsBackendGate.Lease lease = mock(RdsBackendGate.Lease.class);
        when(gate.enterRuntime("runtime-src", true)).thenReturn(lease);
        when(backendEndpoints.resolveBackendEndpoint("runtime-src", DatabaseEngine.POSTGRES))
                .thenReturn(new EndpointInfo("src.internal", 5432));
        try (BackendConnection ignored = resolver.openSource(source)) {
            assertEquals("src.internal:5432/shop as admin/s3cret", openedWith.get());
        }
        verify(lease).close();
    }

    @Test
    void aSourceWithoutAPasswordOrSecretCannotSignIn() {
        postgresInstance(DatabaseEngine.POSTGRES);
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                + "\"DatabaseName\":\"shop\",\"Username\":\"admin\"}"), null, endpoint("{}"), null);

        EndpointException error = assertThrows(EndpointException.class, () -> resolver.resolvePostgresSource(run));
        assertTrue(error.getMessage().contains("needs a Username and a Password"), error.getMessage());
    }

    @Test
    void aSourceSecretGivesTheCredentialsAndTheHostAsTheAccessRoleReadsIt() {
        postgresInstance(DatabaseEngine.POSTGRES);
        secret("{\"username\":\"svc\",\"password\":\"fromSecret\",\"host\":\"localhost\",\"port\":\"15432\"}");
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"DatabaseName\":\"shop\","
                + "\"PostgreSQLSettings\":{\"SecretsManagerSecretId\":\"" + SECRET + "\","
                + "\"SecretsManagerAccessRoleArn\":\"" + ROLE + "\"}}"), null, endpoint("{}"), null);

        SourceDatabase source = resolver.resolvePostgresSource(run);

        assertEquals("svc", source.username());
        assertEquals("fromSecret", source.password());
        verify(authorizer).refusal(eq(ROLE), eq(ACCOUNT), eq(ServiceCaller.of("dms.amazonaws.com", null, ACCOUNT)),
                eq(List.of(new ServiceRoleAuthorizer.Permission("secretsmanager:GetSecretValue", SECRET))));
    }

    @Test
    void aSecretTheAccessRoleMayNotReadIsRefusedBeforeItIsRead() {
        secret("{\"username\":\"svc\",\"password\":\"pw\"}");
        when(authorizer.refusal(any(), any(), any(ServiceCaller.class), anyList()))
                .thenReturn(Optional.of("not authorized to perform secretsmanager:GetSecretValue"));
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                + "\"DatabaseName\":\"shop\",\"PostgreSQLSettings\":{\"SecretsManagerSecretId\":\"" + SECRET + "\","
                + "\"SecretsManagerAccessRoleArn\":\"" + ROLE + "\"}}"), null, endpoint("{}"), null);

        EndpointException error = assertThrows(EndpointException.class, () -> resolver.resolvePostgresSource(run));
        assertTrue(error.getMessage().contains("not authorized"), error.getMessage());
        verify(secretsManager, never()).getSecretValue(any(), any(), any(), any());
    }

    @Test
    void aSecretNamedByNameIsCheckedAgainstItsFullArn() {
        postgresInstance(DatabaseEngine.POSTGRES);
        secret("src-db", "{\"username\":\"svc\",\"password\":\"pw\"}");
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                + "\"DatabaseName\":\"shop\",\"PostgreSQLSettings\":{\"SecretsManagerSecretId\":\"src-db\","
                + "\"SecretsManagerAccessRoleArn\":\"" + ROLE + "\"}}"), null, endpoint("{}"), null);

        assertEquals("svc", resolver.resolvePostgresSource(run).username());
        verify(authorizer).refusal(eq(ROLE), eq(ACCOUNT), eq(ServiceCaller.of("dms.amazonaws.com", null, ACCOUNT)),
                eq(List.of(new ServiceRoleAuthorizer.Permission("secretsmanager:GetSecretValue", SECRET))));
    }

    @Test
    void aSecretOfAnotherAccountIsRefusedBeforeItIsLookedUp() {
        String foreign = "arn:aws:secretsmanager:us-east-1:111111111111:secret:src-AbCdEf";
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                + "\"DatabaseName\":\"shop\",\"PostgreSQLSettings\":{\"SecretsManagerSecretId\":\"" + foreign
                + "\",\"SecretsManagerAccessRoleArn\":\"" + ROLE + "\"}}"), null, endpoint("{}"), null);

        EndpointException error = assertThrows(EndpointException.class, () -> resolver.resolvePostgresSource(run));
        assertTrue(error.getMessage().contains("only a secret of the task's account"), error.getMessage());
        verify(secretsManager, never()).describeSecret(any(), any());
    }

    @Test
    void aSecretWithoutAnAccessRoleIsRefused() {
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\","
                + "\"DatabaseName\":\"shop\",\"PostgreSQLSettings\":{\"SecretsManagerSecretId\":\"" + SECRET
                + "\"}}"), null, endpoint("{}"), null);

        EndpointException error = assertThrows(EndpointException.class, () -> resolver.resolvePostgresSource(run));
        assertTrue(error.getMessage().contains("without SecretsManagerAccessRoleArn"), error.getMessage());
    }

    @Test
    void aSourceThatIsNotPostgresOrNotThereIsRefused() {
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                + "\"DatabaseName\":\"shop\",\"Username\":\"admin\"}"), "pw", endpoint("{}"), null);
        EndpointException missing = assertThrows(EndpointException.class, () -> resolver.resolvePostgresSource(run));
        assertTrue(missing.getMessage().contains("does not name an RDS instance or Aurora cluster"),
                missing.getMessage());

        postgresInstance(DatabaseEngine.MYSQL);
        EndpointException wrongEngine = assertThrows(EndpointException.class,
                () -> resolver.resolvePostgresSource(run));
        assertTrue(wrongEngine.getMessage().contains("not PostgreSQL"), wrongEngine.getMessage());
    }

    @Test
    void aSourceWithoutADatabaseNameIsRefused() {
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\","
                + "\"Username\":\"admin\"}"), "pw", endpoint("{}"), null);

        EndpointException error = assertThrows(EndpointException.class, () -> resolver.resolvePostgresSource(run));
        assertTrue(error.getMessage().contains("has no DatabaseName"), error.getMessage());
    }

    @Test
    void aMySqlSourceResolvesToAMySqlOrMariaDbInstanceAndOpensWithNoDefaultDatabase() throws Exception {
        for (DatabaseEngine engine : List.of(DatabaseEngine.MYSQL, DatabaseEngine.MARIADB)) {
            postgresInstance(engine);
            Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                    + "\"DatabaseName\":\"ignored\",\"Username\":\"admin\"}"), "s3cret", endpoint("{}"), null);

            SourceDatabase source = resolver.resolveMySqlSource(run);

            assertEquals(new SourceDatabase("runtime-src", engine, "", "admin", "s3cret"), source);
            RdsBackendGate.Lease lease = mock(RdsBackendGate.Lease.class);
            when(gate.enterRuntime("runtime-src", true)).thenReturn(lease);
            when(backendEndpoints.resolveBackendEndpoint("runtime-src", engine))
                    .thenReturn(new EndpointInfo("src.internal", 3306));
            try (BackendConnection ignored = resolver.openSource(source)) {
                assertEquals("src.internal:3306/ as admin/s3cret", openedWith.get());
            }
        }
    }

    @Test
    void aMySqlSourceNeedsNoDatabaseNameAndTakesItsSecretFromMySqlSettings() {
        postgresInstance(DatabaseEngine.MYSQL);
        secret("{\"username\":\"dms\",\"password\":\"pw\"}");
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                + "\"MySQLSettings\":{\"SecretsManagerSecretId\":\"" + SECRET + "\","
                + "\"SecretsManagerAccessRoleArn\":\"" + ROLE + "\"}}"), null, endpoint("{}"), null);

        SourceDatabase source = resolver.resolveMySqlSource(run);

        assertEquals(new SourceDatabase("runtime-src", DatabaseEngine.MYSQL, "", "dms", "pw"), source);
    }

    @Test
    void aMySqlSourceThatIsPostgresIsRefused() {
        postgresInstance(DatabaseEngine.POSTGRES);
        Run run = new Run(endpoint("{\"EndpointArn\":\"arn:src\",\"ServerName\":\"localhost\",\"Port\":15432,"
                + "\"Username\":\"admin\"}"), "pw", endpoint("{}"), null);

        EndpointException error = assertThrows(EndpointException.class, () -> resolver.resolveMySqlSource(run));
        assertTrue(error.getMessage().contains("not MySQL or MariaDB"), error.getMessage());
    }

    @Test
    void anAwsShapedTargetResolvesThroughItsClusterIdentifier() {
        RedshiftJdbcTargets.Backend backend = new RedshiftJdbcTargets.Backend("cluster dw", "127.0.0.1", 41234,
                "dev", "admin");
        String host = "dw.abc123.us-east-1.redshift.amazonaws.com";
        when(redshiftTargets.resolveInRegion(ACCOUNT, REGION, RedshiftJdbcUrl.parse("jdbc:redshift://" + host
                + ":5439/dev"))).thenReturn(backend);
        Run run = new Run(endpoint("{}"), null, endpoint("{\"EndpointArn\":\"arn:dst\",\"ServerName\":\"" + host
                + "\",\"DatabaseName\":\"dev\",\"Username\":\"admin\"}"), "pw");

        RedshiftTarget target = resolver.resolveRedshiftTarget(run);

        assertSame(backend, target.backend());
        assertEquals("admin", target.username());
        assertEquals("pw", target.password());
    }

    @Test
    void aTargetInAnotherRegionIsRefused() {
        Run run = new Run(endpoint("{}"), null, endpoint("{\"EndpointArn\":\"arn:dst\","
                + "\"ServerName\":\"dw.abc123.eu-west-1.redshift.amazonaws.com\",\"DatabaseName\":\"dev\","
                + "\"Username\":\"admin\"}"), "pw");

        EndpointException error = assertThrows(EndpointException.class, () -> resolver.resolveRedshiftTarget(run));
        assertTrue(error.getMessage().contains("must be in the replication task's Region, us-east-1"),
                error.getMessage());
    }

    @Test
    void aTargetNamedByTheAddressFlociAdvertisesResolvesThroughThatAddress() {
        RedshiftJdbcTargets.Backend backend = new RedshiftJdbcTargets.Backend("cluster dw", "127.0.0.1", 41234,
                "dev", "admin");
        when(redshiftTargets.resolveAdvertised(ACCOUNT, REGION, "localhost", 41234, "dev"))
                .thenReturn(Optional.of(backend));
        Run run = new Run(endpoint("{}"), null, endpoint("{\"EndpointArn\":\"arn:dst\",\"ServerName\":\"localhost\","
                + "\"Port\":41234,\"DatabaseName\":\"dev\",\"Username\":\"admin\"}"), "pw");

        assertSame(backend, resolver.resolveRedshiftTarget(run).backend());
    }

    @Test
    void aTargetNoClusterAnswersToIsRefusedWithTheServiceError() {
        when(redshiftTargets.resolveAdvertised(ACCOUNT, REGION, "localhost", 5439, "dev"))
                .thenReturn(Optional.empty());
        Run run = new Run(endpoint("{}"), null, endpoint("{\"EndpointArn\":\"arn:dst\",\"ServerName\":\"localhost\","
                + "\"DatabaseName\":\"dev\",\"Username\":\"admin\"}"), "pw");
        EndpointException none = assertThrows(EndpointException.class, () -> resolver.resolveRedshiftTarget(run));
        assertTrue(none.getMessage().contains("does not name a Redshift cluster or workgroup"), none.getMessage());

        when(redshiftTargets.resolveAdvertised(ACCOUNT, REGION, "localhost", 5439, "dev"))
                .thenThrow(new AwsException("ClusterNotFound", "Cluster dw not found", 404));
        EndpointException failed = assertThrows(EndpointException.class, () -> resolver.resolveRedshiftTarget(run));
        assertTrue(failed.getMessage().contains("Cluster dw not found"), failed.getMessage());
    }

    @Test
    void redshiftHostRegionReadsTheLabelBeforeTheServiceLabel() {
        assertEquals("us-west-2", DmsEndpointResolver.redshiftHostRegion(
                "dw.abc.us-west-2.redshift.amazonaws.com"));
        assertEquals("eu-west-1", DmsEndpointResolver.redshiftHostRegion(
                "wg.000000000000.eu-west-1.redshift-serverless.amazonaws.com"));
        assertNull(DmsEndpointResolver.redshiftHostRegion("localhost"));
    }

    private record Run(ObjectNode sourceEndpoint, String sourcePassword, ObjectNode targetEndpoint,
                       String targetPassword) implements DmsMigrationRun {

        @Override
        public String accountId() {
            return ACCOUNT;
        }

        @Override
        public String region() {
            return REGION;
        }

        @Override
        public String taskArn() {
            return "arn:aws:dms:us-east-1:000000000000:task:t1";
        }

        @Override
        public String migrationType() {
            return "full-load";
        }

        @Override
        public TableMappings tableMappings() {
            return null;
        }

        @Override
        public TaskSettings settings() {
            return TaskSettings.defaults();
        }

        @Override
        public Set<TableName> completedTables() {
            return Set.of();
        }

        @Override
        public boolean stopRequested() {
            return false;
        }

        @Override
        public void tableQueued(TableName table) {
        }

        @Override
        public void tableLoading(TableName table) {
        }

        @Override
        public void tableCompleted(TableName table, long rows) {
        }

        @Override
        public void tableFailed(TableName table, String message) {
        }

        @Override
        public void tableCancelled(TableName table) {
        }

        @Override
        public Set<TableName> erroredTables() {
            return Set.of();
        }

        @Override
        public String recoveryCheckpoint() {
            return null;
        }

        @Override
        public boolean resumed() {
            return false;
        }

        @Override
        public String cdcStartPosition() {
            return null;
        }

        @Override
        public Double cdcStartTime() {
            return null;
        }

        @Override
        public String cdcStopPosition() {
            return null;
        }

        @Override
        public void tableChanges(TableName table, long inserts, long updates, long deletes, String through) {
        }

        @Override
        public String changesCountedThrough(TableName table) {
            return null;
        }

        @Override
        public void checkpoint(String checkpoint) {
        }
    }
}
