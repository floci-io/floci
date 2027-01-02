package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.lifecycle.EmulatorInfoController;
import io.floci.aws.services.dsql.DsqlPrincipals;
import io.floci.aws.services.dsql.dataplane.DsqlDatabases;
import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.services.dsql.dataplane.DsqlTlsCertificates;
import io.floci.aws.services.dsql.model.DsqlCluster;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.rds.container.AutoPauseListener;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.container.RdsContainerHandle;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.export.SnapshotExportSource;
import io.floci.aws.services.rds.model.BlueGreenDeployment;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceAutomatedBackup;
import io.floci.aws.services.rds.model.DbInstanceScalingChanges;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import io.floci.aws.services.rds.model.DbProxyEndpoint;
import io.floci.aws.services.rds.model.DbProxyTarget;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.aws.services.rds.model.GlobalCluster;
import io.floci.aws.services.rds.model.GlobalClusterMember;
import io.floci.aws.services.rds.model.OptionGroup;
import io.floci.aws.services.rds.model.OptionGroupOption;
import io.floci.aws.services.rds.model.PointInTimeRestoreRequest;
import io.floci.aws.services.rds.model.RdsEvent;
import io.floci.aws.services.rds.model.ReadReplicaRequest;
import io.floci.aws.services.rds.proxy.RdsAuthProxy;
import io.floci.aws.services.rds.proxy.RdsMysqlIamLogins;
import io.floci.aws.services.rds.proxy.RdsProxyBinding;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import io.floci.aws.services.rds.proxy.RdsProxyTlsCertificates;
import io.floci.aws.services.rds.proxy.RdsSigV4Validator;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ParkingStore;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.logging.LogRecord;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.securityGroup;
import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class RdsServiceTest {

    private static final String PROXY_ROLE_ARN = "arn:aws:iam::123456789012:role/proxy";
    private static final List<String> PROXY_SUBNET_IDS =
            List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000"));
    private static final List<DbProxyAuth> PROXY_AUTH = List.of(new DbProxyAuth(
            "SECRETS", "arn:aws:secretsmanager:us-east-1:123456789012:secret:db-AbCdEf",
            "DISABLED", null, null));
    private static final List<String> CURRENT_MANAGED_CLUSTER_PARAMETER_GROUP_FAMILIES = List.of(
            "aurora-mysql5.7",
            "aurora-mysql8.0",
            "aurora-mysql8.4",
            "aurora-postgresql11",
            "aurora-postgresql12",
            "aurora-postgresql13",
            "aurora-postgresql14",
            "aurora-postgresql15",
            "aurora-postgresql16",
            "aurora-postgresql17",
            "aurora-postgresql18",
            "mysql8.0",
            "mysql8.4",
            "postgres13",
            "postgres14",
            "postgres15",
            "postgres16",
            "postgres17",
            "postgres18",
            "docdb3.6",
            "docdb4.0",
            "docdb5.0",
            "docdb8.0");

    private RdsService rdsService;
    private EventBridgeService eventBridgeService;
    private RdsEventPublisher eventPublisher;
    private RdsContainerManager containerManager;
    private RdsProxyManager proxyManager;
    private Ec2Service ec2Service;
    private RegionResolver regionResolver;
    private KmsService kmsService;
    private EmulatorConfig config;
    private EmulatorConfig.RdsServiceConfig rdsConfig;
    /** The security groups the mocked EC2 knows, by id; see {@link #securityGroupsIn}. */
    private final Map<String, SecurityGroup> securityGroups = new HashMap<>();

    @BeforeEach
    void setUp() {
        eventBridgeService = mock(EventBridgeService.class);
        eventPublisher = new RdsEventPublisher(eventBridgeService, JacksonConfig.jsonMapper());
        containerManager = mock(RdsContainerManager.class);
        proxyManager = mock(RdsProxyManager.class);
        ec2Service = mock(Ec2Service.class);
        regionResolver = new RegionResolver("us-east-1", "123456789012");
        kmsService = mock(KmsService.class);
        when(kmsService.describeKey(any(), any())).thenThrow(
                new AwsException("NotFoundException", "Key not found", 404));
        stubAwsManagedKey("alias/aws/secretsmanager", "secrets-manager");
        stubAwsManagedKey("alias/aws/rds", "rds");
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        rdsConfig = mock(EmulatorConfig.RdsServiceConfig.class);

        when(config.services()).thenReturn(servicesConfig);
        when(config.defaultAccountId()).thenReturn("123456789012");
        when(servicesConfig.rds()).thenReturn(rdsConfig);
        when(rdsConfig.proxyBasePort()).thenReturn(7000);
        when(rdsConfig.proxyMaxPort()).thenReturn(7099);
        when(rdsConfig.iamTokenEndpointBinding()).thenReturn(true);
        when(rdsConfig.defaultPostgresImage()).thenReturn(Optional.empty());
        when(rdsConfig.defaultMysqlImage()).thenReturn(Optional.empty());
        when(rdsConfig.defaultMariadbImage()).thenReturn(Optional.empty());
        when(rdsConfig.defaultSqlServerImage())
                .thenReturn("mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04");

        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("cont-id", "id", "localhost", 5432));
        when(ec2Service.resolveDefaultVpcId(any()))
                .thenAnswer(invocation -> Ec2Service.defaultVpcId(invocation.getArgument(0), "000000000000"));
        when(ec2Service.describeSubnets(any(), anyList(), any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    List<String> subnetIds = invocation.getArgument(1, List.class);
                    if (subnetIds == null || subnetIds.isEmpty()) {
                        return defaultSubnets();
                    }
                    Map<String, Subnet> byId = defaultSubnets().stream()
                            .collect(Collectors.toMap(Subnet::getSubnetId, subnet -> subnet));
                    return subnetIds.stream()
                            .map(byId::get)
                            .filter(Objects::nonNull)
                            .toList();
                });
        when(ec2Service.describeSecurityGroups(any(), anyList(), anyList(), anyMap()))
                .thenAnswer(invocation -> invocation.<List<String>>getArgument(1).stream()
                        .map(securityGroups::get)
                        .filter(Objects::nonNull)
                        .toList());
    }

    /** An AWS managed key's alias resolves to a key of that name in the region asked for. */
    private void stubAwsManagedKey(String alias, String keyName) {
        doAnswer(invocation -> {
            KmsKey key = new KmsKey();
            key.setArn("arn:aws:kms:" + invocation.getArgument(1) + ":123456789012:key/" + keyName);
            return key;
        }).when(kmsService).describeKey(eq(alias), any());
    }

    @Test
    void createAcknowledgesAndPublishesBeforeTheDatabaseStarts() throws Exception {
        when(rdsConfig.mock()).thenReturn(false);
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> {
                    starting.countDown();
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Test did not release database startup");
                    }
                    return new RdsContainerHandle("test-container", "test-runtime", "localhost", 5432);
                });
        try {
            DbInstance response = beginStandaloneCreate("starting-db");
            assertTrue(starting.await(5, TimeUnit.SECONDS));
            assertEquals(DbInstanceStatus.CREATING, response.getStatus());
            assertEquals(DbInstanceStatus.CREATING, rdsService.getDbInstance("starting-db").getStatus());
            AwsException duplicate = assertThrows(AwsException.class, () -> beginStandaloneCreate("starting-db"));
            assertEquals("DBInstanceAlreadyExists", duplicate.getErrorCode());
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                AwsException modify = assertThrows(AwsException.class, () -> rdsService.modifyDbInstance(
                        "starting-db", null, null, null, null, null, "us-east-1", false));
                assertEquals("InvalidDBInstanceState", modify.getErrorCode());
                AwsException reboot = assertThrows(AwsException.class, () -> rdsService.rebootDbInstance("starting-db"));
                assertEquals("InvalidDBInstanceState", reboot.getErrorCode());
                assertEquals(400, reboot.getHttpStatus());
                assertEquals("Can only reboot db instances with state in: available, storage-optimization, "
                        + "storage-initialization, incompatible-credentials, incompatible-parameters.  "
                        + "Instance starting-db has state: creating.", reboot.getMessage());
                DbInstance pending = rdsService.ensureInstanceBackend("starting-db", "us-east-1");
                assertEquals(DbInstanceStatus.CREATING, pending.getStatus());
                assertNull(pending.getContainerId());
            });
            release.countDown();
            await().atMost(Duration.ofSeconds(5)).until(() ->
                    rdsService.getDbInstance("starting-db").getStatus() == DbInstanceStatus.AVAILABLE);
            assertEquals(DbInstanceStatus.CREATING, response.getStatus());
        } finally {
            release.countDown();
            rdsService.checkReset();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stalledInstanceStartHasABoundedDrain(boolean shutdown) throws Exception {
        when(rdsConfig.mock()).thenReturn(false);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(containerManager.tryStart(any(), eq("slow-start"), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> {
                    started.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException interrupted) {
                        // The Docker call can finish after shutdown interrupts the worker.
                        release.await();
                    }
                    return new RdsContainerHandle("slow-container", "slow-start", "localhost", 5432);
                });
        try {
            beginStandaloneCreate("slow-start");
            assertTrue(started.await(5, TimeUnit.SECONDS));
            if (shutdown) {
                assertTimeoutPreemptively(Duration.ofSeconds(25), rdsService::shutdownInstanceStarts);
                release.countDown();
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                        verify(containerManager, atLeastOnce()).stopByRuntimeId(anyString()));
                assertEquals(DbInstanceStatus.CREATING, rdsService.getDbInstance("slow-start").getStatus());
                verify(proxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
            } else {
                // Qualified here and below: this file also uses the AWS StorageFactory of the same simple name.
                io.floci.core.storage.StorageFactory storage = mock();
                ContainerTeardown otherContainers = mock();
                EmulatorInfoController controller = resetController(storage, otherContainers, List.of(rdsService));
                AwsException busy = assertTimeoutPreemptively(Duration.ofSeconds(25),
                        () -> assertThrows(AwsException.class, controller::reset));
                assertEquals(503, busy.getHttpStatus());
                assertEquals("ServiceUnavailable", busy.getErrorCode());
                verifyNoInteractions(otherContainers, storage);
                beginStandaloneCreate("next-start");
                release.countDown();
                rdsService.checkReset();
                assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbInstance("slow-start").getStatus());
                assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbInstance("next-start").getStatus());
            }
        } finally {
            release.countDown();
            rdsService.afterReset();
            rdsService.shutdownInstanceStarts();
        }
    }

    @Test
    void laterResetRefusalReopensInstanceCreation() {
        when(rdsConfig.mock()).thenReturn(false);
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        doThrow(new IllegalStateException("Docker unavailable")).when(containerManager).stopForDelete(any(), any());
        Resettable refusing = mock();
        IllegalStateException refusal = new IllegalStateException("reset refused");
        doAnswer(call -> {
            AwsException busy = assertThrows(AwsException.class, () -> beginStandaloneCreate("during-check"));
            assertEquals(503, busy.getHttpStatus());
            assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                    () -> rdsService.getDbInstance("during-check")).getErrorCode());
            verifyNoInteractions(containerManager, proxyManager);
            throw refusal;
        }).when(refusing).checkReset();
        io.floci.core.storage.StorageFactory storage = mock();
        ContainerTeardown otherContainers = mock();
        EmulatorInfoController controller = resetController(storage, otherContainers, List.of(rdsService, refusing));

        try {
            assertSame(refusal, assertThrows(IllegalStateException.class, controller::reset));
            verifyNoInteractions(otherContainers, storage);
            assertEquals(7000, beginStandaloneCreate("during-check").getProxyPort());
        } finally {
            rdsService.shutdownInstanceStarts();
        }
    }

    @Test
    void resetStopsProxiesBeforeContainers() {
        io.floci.core.storage.StorageFactory storage = mock();
        EmulatorInfoController controller = resetController(storage, mock(), List.of(rdsService));

        controller.reset();

        InOrder teardown = inOrder(proxyManager, containerManager, storage);
        teardown.verify(proxyManager).stopAllForReset();
        teardown.verify(containerManager).stopAllForReset();
        teardown.verify(storage).clearAll(Set.of());
    }

    @Test
    void failedRuntimeTeardownLeavesStorageForARetry() {
        io.floci.core.storage.StorageFactory storage = mock();
        EmulatorInfoController controller = resetController(storage, mock(), List.of(rdsService));
        IllegalStateException failure = new IllegalStateException("Docker unavailable");
        doThrow(failure).doNothing().when(containerManager).stopAllForReset();

        assertSame(failure, assertThrows(IllegalStateException.class, controller::reset));
        verifyNoInteractions(storage);

        controller.reset();
        verify(storage).clearAll(Set.of());
        verify(containerManager, times(2)).stopAllForReset();
    }

    private EmulatorInfoController resetController(io.floci.core.storage.StorageFactory storage, ContainerTeardown otherContainers,
                                                  List<Resettable> services) {
        Instance<Resettable> resettables = mock();
        when(resettables.iterator()).thenAnswer(call -> services.iterator());
        Instance<ContainerTeardown> teardowns = mock();
        when(teardowns.iterator()).thenAnswer(call -> List.of(otherContainers, rdsService).iterator());
        return new EmulatorInfoController(null, null, storage, resettables, teardowns, null, config, null, Set::of);
    }

    @Test
    void deleteDuringProxyStartupKeepsTheIdentifierUntilCleanup() throws Exception {
        when(rdsConfig.mock()).thenReturn(false);
        CountDownLatch proxyStarting = new CountDownLatch(1);
        CountDownLatch releaseProxy = new CountDownLatch(1);
        doAnswer(call -> {
            proxyStarting.countDown();
            if (!releaseProxy.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test did not release proxy startup");
            }
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        String id = "delete-during-start";
        try {
            beginStandaloneCreate(id);
            assertTrue(proxyStarting.await(5, TimeUnit.SECONDS));
            DbInstance instance = rdsService.getDbInstance(id);
            assertNull(instance.getContainerHost());
            when(containerManager.getActiveHandle(instance.getDbInstanceArn()))
                    .thenReturn(new RdsContainerHandle("cont-id", instance.getDbInstanceArn(), id, "localhost", 5432));
            when(containerManager.createPostgresSnapshot("cont-id", "admin")).thenReturn("retained dump");
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> rdsService.deleteDbInstance(id, "us-east-1", false));
            rdsService.deleteDbInstance(id);
            assertEquals(DbInstanceStatus.DELETING, rdsService.getDbInstance(id).getStatus());
            AwsException duplicate = assertThrows(AwsException.class, () -> beginStandaloneCreate(id));
            assertEquals("DBInstanceAlreadyExists", duplicate.getErrorCode());
        } finally {
            releaseProxy.countDown();
            rdsService.checkReset();
        }
        AwsException deleted = assertThrows(AwsException.class, () -> rdsService.getDbInstance(id));
        assertEquals("DBInstanceNotFound", deleted.getErrorCode());
        verify(containerManager).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(containerManager).createPostgresSnapshot("cont-id", "admin");
        verify(proxyManager).stopProxy(anyString());
        verify(containerManager).removeVolume(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deferredDeleteRecoversTheRetainedBackupBeforeRemovingTheVolume(boolean retryOnBoot, @TempDir Path tempDir)
            throws Exception {
        when(rdsConfig.mock()).thenReturn(false);
        String id = "delete-on-restore";
        String region = "us-east-1";
        DbInstance instance = rdsService.createDbInstance(id, "postgres", "16.3", "admin", "password",
                "app", "db.t3.micro", 20, false, null, null, null);
        // Startup had not published its runtime when the delete was accepted.
        instance.setContainerId(null);
        instance.setContainerHost(null);
        instance.setContainerPort(0);
        instance.setDeleteAutomatedBackupsAfterStart(false);
        instance.setBackendCleanupRequired(true);
        instance.setStatus(DbInstanceStatus.DELETING);
        Path file = tempDir.resolve("instances.json");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        new PersistentStorage<String, DbInstance>(file, type).put(region + "::" + id, instance);
        PersistentStorage<String, DbInstance> instances = new PersistentStorage<>(file, type);
        instances.load();
        RdsContainerManager manager = mock(RdsContainerManager.class);
        RdsService restarted = newService(manager, mock(RdsProxyManager.class), instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        restarted.restorePersistedRuntime();
        assertEquals(DbInstanceStatus.DELETING, restarted.getDbInstance(id).getStatus());
        verify(manager, never()).stopForDelete(any(), any());
        verify(manager, never()).removeVolume(any(), any(), any());

        String arn = instance.getDbInstanceArn();
        when(manager.tryStart(eq(arn), eq(id), eq(instance.getContainerStorageResourceId()),
                eq(instance.getDockerVolumeName()), eq(DatabaseEngine.POSTGRES), any(), eq("admin"), eq("password"),
                eq("app"), any())).thenReturn(new RdsContainerHandle("recovered", arn, id, "localhost", 5432));
        when(manager.createPostgresSnapshot("recovered", "admin")).thenReturn("retained dump");
        if (retryOnBoot) {
            restarted.restorePersistedRuntime();
        } else {
            restarted.deleteDbInstance(id, region, true);
        }
        verify(manager).removeVolume(arn, instance.getContainerStorageResourceId(), instance.getDockerVolumeName());
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class, () -> restarted.getDbInstance(id))
                .getErrorCode());

        String target = "restored-db";
        when(manager.tryStart(any(), eq(target), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("restored", target, "localhost", 5432));
        restarted.restoreDbInstanceToPointInTime(restoreLatestBackup(target, instance), region);
        verify(manager).restorePostgresSnapshot("restored", "admin", "retained dump");
    }

    @Test
    void firstDataRequestCanFinishStartingTheInstanceBeforeTheCreateWorkerRuns() {
        when(rdsConfig.mock()).thenReturn(false);
        onFirstInstanceWrite(() -> rdsService.ensureInstanceBackend("early-request", "us-east-1"));
        try {
            assertEquals(DbInstanceStatus.CREATING, beginStandaloneCreate("early-request").getStatus());
        } finally {
            rdsService.checkReset();
        }
        DbInstance instance = rdsService.getDbInstance("early-request");
        assertEquals(DbInstanceStatus.AVAILABLE, instance.getStatus());
        assertEquals("cont-id", instance.getContainerId());
        verify(containerManager).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(containerManager, never()).stopByRuntimeId(any());
    }

    @Test
    void deleteBeforeStartupKeepsARestorableBackup() {
        String id = "early-delete";
        String region = "us-east-1";
        when(containerManager.createPostgresSnapshot("cont-id", "admin")).thenReturn("retained dump");
        onFirstInstanceWrite(() -> {
            rdsService.deleteDbInstance(id, region, false);
            assertEquals(DbInstanceStatus.DELETING, rdsService.getDbInstance(id).getStatus());
            verify(containerManager, never()).removeVolume(any(), any(), any());
        });
        DbInstance created;
        try {
            created = beginStandaloneCreate(id);
            rdsService.checkReset();
        } finally {
            rdsService.afterReset();
        }
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.getDbInstance(id)).getErrorCode());
        rdsService.restoreDbInstanceToPointInTime(restoreLatestBackup("restored-db", created), region);
        verify(containerManager).restorePostgresSnapshot("cont-id", "admin", "retained dump");
    }

    private static PointInTimeRestoreRequest restoreLatestBackup(String target, DbInstance source) {
        return restoreLatest(target, null, source.getDbiResourceId());
    }

    private static PointInTimeRestoreRequest restoreLatest(String target, String identifier, String resourceId) {
        return restoreLatest(target, identifier, resourceId, null);
    }

    private static PointInTimeRestoreRequest restoreLatest(String target, String identifier, String resourceId,
                                                           String engine) {
        return new PointInTimeRestoreRequest(target, identifier, resourceId, null, null, true,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, Map.of(), null, null, engine);
    }

    @Test
    void modifyingACreatingInstanceLeavesStartupToTheWorker() {
        when(rdsConfig.mock()).thenReturn(false);
        String id = "early-modify";
        onFirstInstanceWrite(() -> {
            AwsException failure = assertThrows(AwsException.class,
                    () -> rdsService.modifyDbInstance(id, null, null, null, null, null, "us-east-1", false));
            assertEquals("InvalidDBInstanceState", failure.getErrorCode());
            assertEquals(400, failure.getHttpStatus());
            assertEquals("Database instance is not in available state.", failure.getMessage());
            DbInstance pending = rdsService.getDbInstance(id);
            assertEquals(DbInstanceStatus.CREATING, pending.getStatus());
            assertTrue(pending.isAutoMinorVersionUpgrade());
        });
        try {
            assertEquals(DbInstanceStatus.CREATING, beginStandaloneCreate(id).getStatus());
        } finally {
            rdsService.checkReset();
        }
        DbInstance ready = rdsService.getDbInstance(id);
        assertEquals(DbInstanceStatus.AVAILABLE, ready.getStatus());
        assertEquals("cont-id", ready.getContainerId());
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), eq(ready.getProxyPort()), any(),
                anyInt(), any(), any(), any(), any(), any(), any());
        DbInstance modified = rdsService.modifyDbInstance(id, null, null, null, null, null, "us-east-1", false);
        assertFalse(modified.isAutoMinorVersionUpgrade());
    }

    private void onFirstInstanceWrite(Runnable request) {
        StorageBackend<String, DbInstance> instances = spy(new InMemoryStorage<String, DbInstance>());
        rdsService = newService(containerManager, proxyManager, instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        AtomicBoolean firstWrite = new AtomicBoolean(true);
        doAnswer(call -> {
            call.callRealMethod();
            if (firstWrite.getAndSet(false)) {
                // The instance is visible here, before the create worker has been scheduled.
                request.run();
            }
            return null;
        }).when(instances).put(anyString(), any());
    }

    @Test
    void failedBackgroundStartStaysFailedIfRecoveryCannotStartTheDatabase() {
        when(rdsConfig.mock()).thenReturn(false);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("database refused startup"));
        try {
            assertEquals(DbInstanceStatus.CREATING, beginStandaloneCreate("failed-start").getStatus());
            await().atMost(Duration.ofSeconds(5)).until(() ->
                    rdsService.getDbInstance("failed-start").getStatus() == DbInstanceStatus.FAILED);
            rdsService.checkReset();
            rdsService.clear();
            rdsService.restorePersistedRuntime();
            assertEquals(DbInstanceStatus.FAILED, rdsService.getDbInstance("failed-start").getStatus());
        } finally {
            rdsService.checkReset();
        }
    }

    private DbInstance beginStandaloneCreate(String id) {
        return rdsService.beginCreateDbInstance(id, "postgres", "16.3", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, null, null);
    }

    @Test
    void startingAnInstanceWaitsForItsLockWithoutHoldingTheServiceLock() throws Exception {
        when(rdsConfig.mock()).thenReturn(true);
        rdsService.createDbInstance("lock-order", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
        rdsService.stopDbInstance("lock-order", "us-east-1");
        DbInstance instance = rdsService.getDbInstance("lock-order");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        AtomicReference<Thread> startingThread = new AtomicReference<>();
        try {
            Future<DbInstance> started;
            synchronized (instance) {
                started = executor.submit(() -> {
                    startingThread.set(Thread.currentThread());
                    return rdsService.startDbInstance("lock-order");
                });
                awaitBlockedOrDone(startingThread, started);
                assertFalse(started.isDone(), "Start must wait for the instance publication lock");
                Future<Boolean> serviceAvailable = executor.submit(() -> {
                    synchronized (rdsService) {
                        return true;
                    }
                });
                boolean acquired;
                try {
                    acquired = serviceAvailable.get(2, TimeUnit.SECONDS);
                } catch (TimeoutException expected) {
                    acquired = false;
                }
                assertTrue(acquired, "An instance lock waiter must not hold the service lock");
            }
            started.get(5, TimeUnit.SECONDS);
            assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbInstance("lock-order").getStatus());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stoppedDsqlPortConflictDoesNotAbortOtherRestores(boolean clusterCase) {
        when(rdsConfig.mock()).thenReturn(true);
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();
        RdsService initial = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        if (clusterCase) {
            DbCluster stopped = initial.createDbCluster("stopped", "aurora-mysql", "8.0", "admin",
                    "password", "dbname", false, null);
            stopped.setStatus(DbInstanceStatus.STOPPED);
            clusters.put("us-east-1::stopped", stopped);
        } else {
            DbInstance stopped = initial.createDbInstance("stopped", "postgres", "13", "admin", "password",
                    "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
            stopped.setStatus(DbInstanceStatus.STOPPED);
            instances.put("us-east-1::stopped", stopped);
        }
        DbInstance healthy = initial.createDbInstance("healthy", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
        healthy.setStatus(DbInstanceStatus.CREATING);
        instances.put("us-east-1::healthy", healthy);
        configureDsqlPort(7000, true, false);
        RdsService restored = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        assertDoesNotThrow(restored::restorePersistedRuntime);

        assertEquals(DbInstanceStatus.AVAILABLE, restored.getDbInstance("healthy").getStatus());
        if (clusterCase) {
            DbCluster stopped = restored.getDbCluster("stopped");
            assertEquals(DbInstanceStatus.STOPPED, stopped.getStatus());
            assertEquals(7000, stopped.getProxyPort());
            assertEquals("password", stopped.getMasterPassword());
            assertEquals("dbname", stopped.getDatabaseName());
        } else {
            DbInstance stopped = restored.getDbInstance("stopped");
            assertEquals(DbInstanceStatus.STOPPED, stopped.getStatus());
            assertEquals(7000, stopped.getProxyPort());
            assertEquals("password", stopped.getMasterPassword());
            assertEquals("dbname", stopped.getDbName());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stoppedDatabaseReassignsReservedPortWhenCapacityReturns(boolean clusterCase) {
        when(rdsConfig.mock()).thenReturn(true);
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();
        RdsService initial = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        if (clusterCase) {
            DbCluster stopped = initial.createDbCluster("stopped", "aurora-mysql", "8.0", "admin",
                    "password", "dbname", false, null);
            stopped.setStatus(DbInstanceStatus.STOPPED);
            clusters.put("us-east-1::stopped", stopped);
        } else {
            DbInstance stopped = initial.createDbInstance("stopped", "postgres", "13", "admin", "password",
                    "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
            stopped.setStatus(DbInstanceStatus.STOPPED);
            instances.put("us-east-1::stopped", stopped);
        }
        initial.createDbInstance("healthy", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
        configureDsqlPort(7000, true, false);
        RdsService restored = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        restored.restorePersistedRuntime();
        when(rdsConfig.mock()).thenReturn(false);
        clearInvocations(containerManager, proxyManager);

        AwsException exhausted = assertThrows(AwsException.class, () -> {
            if (clusterCase) {
                restored.startDbCluster("stopped", "us-east-1");
            } else {
                restored.startDbInstance("stopped");
            }
        });
        assertEquals("InsufficientDBInstanceCapacity", exhausted.getErrorCode());
        assertEquals(DbInstanceStatus.STOPPED, clusterCase
                ? restored.getDbCluster("stopped").getStatus() : restored.getDbInstance("stopped").getStatus());
        verifyNoInteractions(containerManager, proxyManager);

        restored.deleteDbInstance("healthy");
        clearInvocations(containerManager, proxyManager);
        if (clusterCase) {
            restored.startDbCluster("stopped", "us-east-1");
            assertEquals(7001, restored.getDbCluster("stopped").getProxyPort());
            assertEquals(7001, restored.getDbCluster("stopped").getEndpoint().port());
            assertEquals(DbInstanceStatus.AVAILABLE, restored.getDbCluster("stopped").getStatus());
        } else {
            restored.startDbInstance("stopped");
            assertEquals(7001, restored.getDbInstance("stopped").getProxyPort());
            assertEquals(7001, restored.getDbInstance("stopped").getEndpoint().port());
            assertEquals(DbInstanceStatus.AVAILABLE, restored.getDbInstance("stopped").getStatus());
        }
        verify(containerManager).tryStart(any(), eq("stopped"), any(), any(), any(), any(), any(), any(),
                any(), any());
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), eq(7001), any(), anyInt(), any(),
                any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,false,true", "false,true,false", "false,true,true",
            "true,false,false", "true,false,true", "true,true,false", "true,true,true"})
    void secretFailureDoesNotPreventBackendRecovery(boolean clusterCase, boolean migratePort,
                                                     boolean missingSecret) throws Exception {
        when(rdsConfig.mock()).thenReturn(true);
        SecretsManagerService secrets = spy(realSecretsForOptOut());
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();
        RdsService initial = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        DbInstance instance = null;
        DbCluster cluster = null;
        if (clusterCase) {
            cluster = initial.createDbCluster("managed", "aurora-mysql", "8.0", "admin", "password",
                    "dbname", false, null);
        } else {
            instance = initial.createDbInstance("managed", "postgres", "13", "admin", "password",
                    "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
        }
        int oldPort = clusterCase ? cluster.getProxyPort() : instance.getProxyPort();
        Secret secret = secrets.createSecret("broken-endpoint", "{}", null, null, null, List.of(),
                "rds", "us-east-1");
        if (clusterCase) {
            cluster.setMasterUserSecretArn(secret.getArn());
            clusters.put("us-east-1::managed", cluster);
        } else {
            instance.setMasterUserSecretArn(secret.getArn());
            instances.put("us-east-1::managed", instance);
        }
        if (missingSecret) {
            doThrow(new AwsException("ResourceNotFoundException", "Secret not found", 400))
                    .when(secrets).getSecretValue(eq(secret.getArn()), isNull(), isNull(), eq("us-east-1"));
        } else {
            doThrow(new IllegalStateException("temporary write failure")).when(secrets)
                    .putSecretValue(eq(secret.getArn()), anyString(), isNull(), isNull(), eq("us-east-1"), isNull());
        }
        if (migratePort) {
            configureDsqlPort(oldPort, true, false);
        }
        when(rdsConfig.mock()).thenReturn(false);
        clearInvocations(containerManager, proxyManager);
        RdsService restored = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);

        assertDoesNotThrow(restored::restorePersistedRuntime);

        int actualPort = clusterCase ? restored.getDbCluster("managed").getProxyPort()
                : restored.getDbInstance("managed").getProxyPort();
        assertEquals(migratePort ? oldPort + 1 : oldPort, actualPort);
        assertEquals(DbInstanceStatus.AVAILABLE, clusterCase
                ? restored.getDbCluster("managed").getStatus() : restored.getDbInstance("managed").getStatus());
        verify(containerManager).tryStart(any(), eq("managed"), any(), any(), any(), any(), any(), any(),
                any(), any());
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), eq(actualPort), any(), anyInt(), any(),
                any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,true,false", "true,false,false", "true,true,false",
            "false,false,true", "false,true,true", "true,false,true", "true,true,true"})
    void migratedManagedSecretKeepsItsPasswordAndTracksTheConnectablePort(boolean clusterCase,
                                                                          boolean stopped,
                                                                          boolean retryFailure) throws Exception {
        when(rdsConfig.mock()).thenReturn(true);
        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);
        SecretsManagerService secrets = spy(realSecretsForOptOut());
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();
        RdsService initial = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        DbInstance instance = null;
        DbCluster cluster = null;
        String host;
        int initialPort;
        if (clusterCase) {
            cluster = initial.createDbCluster("managed", "aurora-mysql", "8.0", "admin", "password",
                    "dbname", false, null, null, null, false, null, null, null, null, false, null,
                    null, false, 3306);
            host = cluster.getEndpoint().address();
            initialPort = cluster.getProxyPort();
        } else {
            instance = initial.createDbInstance("managed", "postgres", "13", "admin", "password",
                    "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
            host = instance.getEndpoint().address();
            initialPort = instance.getProxyPort();
        }
        String value = JacksonConfig.jsonMapper().writeValueAsString(Map.of("username", "admin", "password", "password",
                "host", host, "port", initialPort, "custom", "retained"));
        Secret secret = secrets.createSecret("managed-endpoint", value, null, null, null, List.of(), "rds", "us-east-1");
        if (clusterCase) {
            cluster.setMasterUserSecretArn(secret.getArn());
            cluster.setStatus(stopped ? DbInstanceStatus.STOPPED : DbInstanceStatus.AVAILABLE);
            clusters.put("us-east-1::managed", cluster);
        } else {
            instance.setMasterUserSecretArn(secret.getArn());
            instance.setStatus(stopped ? DbInstanceStatus.STOPPED : DbInstanceStatus.AVAILABLE);
            instances.put("us-east-1::managed", instance);
        }
        if (retryFailure) {
            doThrow(new IllegalStateException("secret write temporarily unavailable")).doCallRealMethod()
                    .when(secrets).putSecretValue(eq(secret.getArn()), anyString(), isNull(), isNull(),
                            eq("us-east-1"), isNull());
        }
        configureDsqlPort(initialPort, true, false);
        RdsService restored = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);

        restored.restorePersistedRuntime();
        if (retryFailure) {
            restored = newService(containerManager, proxyManager, instances, clusters,
                    new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
            restored.restorePersistedRuntime();
        }

        Map<String, Object> migrated = JacksonConfig.jsonMapper().readValue(
                secrets.getSecretValue(secret.getArn(), null, null, "us-east-1").getSecretString(),
                new TypeReference<Map<String, Object>>() {});
        int newPort = clusterCase ? restored.getDbCluster("managed").getProxyPort()
                : restored.getDbInstance("managed").getProxyPort();
        String newHost = clusterCase ? restored.getDbCluster("managed").getEndpoint().address()
                : restored.getDbInstance("managed").getEndpoint().address();
        assertNotEquals(initialPort, newPort);
        assertEquals(newPort, migrated.get("port"));
        assertEquals(newHost, migrated.get("host"));
        assertEquals("password", migrated.get("password"));
        assertEquals("retained", migrated.get("custom"));
        int versions = secrets.describeSecret(secret.getArn(), "us-east-1").getVersions().size();
        RdsService unchanged = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        unchanged.restorePersistedRuntime();
        assertEquals(versions, secrets.describeSecret(secret.getArn(), "us-east-1").getVersions().size());
    }

    private void configureDsqlPort(int port, boolean enabled, boolean mockMode) {
        EmulatorConfig.DsqlServiceConfig dsql = mock(EmulatorConfig.DsqlServiceConfig.class);
        when(config.services().dsql()).thenReturn(dsql);
        when(dsql.enabled()).thenReturn(enabled);
        when(dsql.mock()).thenReturn(mockMode);
        when(dsql.port()).thenReturn(port);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rdsAndDsqlListenersCoexistInEitherStartupOrder(boolean dsqlFirst) throws Exception {
        int[] ports = FreePorts.anyInterfacePorts(2);
        int dsqlPort = Math.min(ports[0], ports[1]);
        configureDsqlPort(dsqlPort, true, false);
        int rdsPortCandidate = Math.max(ports[0], ports[1]);
        when(rdsConfig.proxyBasePort()).thenReturn(rdsPortCandidate);
        when(rdsConfig.proxyMaxPort()).thenReturn(rdsPortCandidate);
        when(rdsConfig.proxyMaxConnections()).thenReturn(10);
        DsqlEndpoint dsql = new DsqlEndpoint(mock(DsqlTlsCertificates.class), mock(IamService.class),
                mock(IamAuthTokenAuthorizer.class), mock(DsqlPrincipals.class),
                dsqlEndpointConfig(dsqlPort), Clock.systemUTC());
        RdsProxyManager manager = new RdsProxyManager(mock(RdsSigV4Validator.class),
                mock(RdsProxyTlsCertificates.class), config, RdsBackendGate.OPEN, containerManager,
                mock(RdsMysqlIamLogins.class));
        RdsService service = newService(containerManager, manager, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DsqlCluster dsqlCluster = new DsqlCluster();
        dsqlCluster.setEndpoint("test.dsql.localhost.floci.io");
        int rdsPort = 0;
        try {
            if (dsqlFirst) {
                dsql.register(dsqlCluster, new DsqlDatabases.Backend("localhost", 1, "app", "admin", "secret", null, null));
            }
            DbCluster cluster = service.createDbCluster("coexist", "aurora-postgresql", "16.3",
                    "admin", "secret", "app", false, null);
            rdsPort = cluster.getProxyPort();
            if (!dsqlFirst) {
                dsql.register(dsqlCluster, new DsqlDatabases.Backend("localhost", 1, "app", "admin", "secret", null, null));
            }
            assertNotEquals(dsqlPort, rdsPort);
            assertEquals(rdsPort, cluster.getEndpoint().port());
            assertEquals(dsqlPort, dsql.port());
            dsql.unregister(dsqlCluster);
            assertThrows(IOException.class, () -> {
                try (ServerSocket unexpected = new ServerSocket(dsqlPort)) {
                    fail("DSQL keeps its shared listener after cluster removal");
                }
            });
            service.deleteDbCluster("coexist");
            DbCluster replacement = service.createDbCluster("coexist-again", "aurora-postgresql", "16.3",
                    "admin", "secret", "app", false, null);
            assertEquals(rdsPort, replacement.getProxyPort());
        } finally {
            manager.stopAll();
            dsql.stop();
        }
        int releasedRdsPort = rdsPort;
        await().atMost(Duration.ofSeconds(5)).ignoreException(BindException.class).untilAsserted(() -> {
            try (ServerSocket dsqlReleased = new ServerSocket();
                    ServerSocket rdsReleased = new ServerSocket()) {
                dsqlReleased.setReuseAddress(true);
                rdsReleased.setReuseAddress(true);
                dsqlReleased.bind(new InetSocketAddress(dsqlPort));
                rdsReleased.bind(new InetSocketAddress(releasedRdsPort));
                assertEquals(dsqlPort, dsqlReleased.getLocalPort());
                assertEquals(releasedRdsPort, rdsReleased.getLocalPort());
            }
        });
    }

    private EmulatorConfig dsqlEndpointConfig(int port) {
        EmulatorConfig endpointConfig = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(endpointConfig.services().dsql().port()).thenReturn(port);
        return endpointConfig;
    }

    @Test
    void dbProxyReservesDsqlPortBeforeEitherListenerStartsAndAfterDeletion() {
        configureDsqlPort(5432, true, false);
        DbProxy proxy = proxyForEndpoints("first", "POSTGRESQL");
        assertEquals(7000, proxy.getProxyPort());
        assertEquals(proxy.getEndpointHost(), proxy.getEndpoint());
        rdsService.deleteDbProxy("first");
        DbProxy replacement = proxyForEndpoints("replacement", "POSTGRESQL");
        assertEquals(7000, replacement.getProxyPort());
        assertEquals(proxy.getEndpoint(), replacement.getEndpoint());
    }

    @ParameterizedTest
    @CsvSource({"false,false,5432", "true,true,5432", "true,false,0", "true,false,15432"})
    void dbProxyKeepsPreferredPortWhenDsqlDoesNotReserveIt(boolean enabled, boolean mockMode, int port) {
        configureDsqlPort(port, enabled, mockMode);
        assertEquals(5432, proxyForEndpoints("preferred", "POSTGRESQL").getProxyPort());
    }

    @Test
    void dsqlPortIsExcludedFromTheRdsAllocationPool() {
        configureDsqlPort(7000, true, false);
        when(rdsConfig.mock()).thenReturn(true);
        DbCluster cluster = rdsService.createDbCluster("pool", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null);
        assertEquals(7001, cluster.getProxyPort());
        assertEquals(7001, cluster.getEndpoint().port());
    }

    @Test
    void explicitlyRequestedDsqlPortFailsBeforeInstancePublication() {
        configureDsqlPort(7000, true, false);
        when(rdsConfig.mock()).thenReturn(true);
        AwsException failure = assertThrows(AwsException.class, () -> rdsService.createDbInstance("reserved",
                "postgres", "16.3", "admin", "secret", "app", "db.r5.large", 20, false, null, null,
                null, null, false, false, null, Map.of(), List.of(), null, null, true,
                DbInstanceSettings.defaults(), false, 7000, false));
        assertEquals("InvalidParameterValue", failure.getErrorCode());
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("reserved"));
        verifyNoInteractions(containerManager, proxyManager);
    }

    @Test
    void onlyDsqlPortInRdsPoolFailsWithoutPublishingAResource() {
        configureDsqlPort(7000, true, false);
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        when(rdsConfig.mock()).thenReturn(true);
        AwsException failure = assertThrows(AwsException.class, () -> rdsService.createDbCluster(
                "no-port", "aurora-postgresql", "16.3", "admin", "secret", "app", false, null));
        assertEquals("InsufficientDBInstanceCapacity", failure.getErrorCode());
        assertThrows(AwsException.class, () -> rdsService.getDbCluster("no-port"));
        verifyNoInteractions(containerManager, proxyManager);
    }

    @Test
    void storedProxySelectorsAreAccountAndRegionScopedAndDoNotMigrateLegacyKeys() {
        String account = "123456789012";
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> rawGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy("one", "us-east-1", account, "one", 5432);
        proxy.setTags(new LinkedHashMap<>(Map.of("Owner", "team-a")));
        DbProxyTargetGroup one = persistedTargetGroup("one", "us-east-1", account, "one");
        DbProxyTargetGroup two = persistedTargetGroup("two", "us-east-1", account, "two");
        rawProxies.put("one", proxy);
        rawGroups.put("one", one);
        rawGroups.put(account + "/us-east-1::two", two);
        RdsService service = proxyStoreService(regionResolver, config,
                new AccountAwareStorageBackend<>(rawProxies, null, account),
                new AccountAwareStorageBackend<>(rawGroups, null, account),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        assertEquals(Optional.of(proxy.getDbProxyArn()), service.findStoredArn("proxy", List.of("one"), "us-east-1"));
        assertEquals(Optional.of(one.getTargetGroupArn()),
                service.findStoredArn("target-group", List.of("one", "default"), "us-east-1"));
        assertEquals(Optional.of(two.getTargetGroupArn()),
                service.findStoredArn("target-group", List.of("two", "default"), "us-east-1"));
        assertEquals(Optional.of(one.getTargetGroupArn()),
                service.findStoredArn("target-group", List.of("one"), "us-east-1"));
        assertEquals(Optional.empty(), service.findStoredArn("target-group", List.of("one", "other"), "us-east-1"));
        assertEquals(Optional.empty(), service.findStoredArn("target-group", List.of("default"), "us-east-1"));
        assertEquals(Optional.empty(), service.findStoredArn("proxy", List.of("one"), "us-west-2"));
        assertEquals(Map.of("Owner", "team-a"), service.storedTags(proxy.getDbProxyArn()));
        assertEquals(Map.of(), service.storedTags(proxy.getDbProxyArn().replace(account, "999999999999")));
        assertEquals(Set.of("one"), rawProxies.keys());
        assertEquals(Set.of("one", account + "/us-east-1::two"), rawGroups.keys());
        RdsService foreign = proxyStoreService(new RegionResolver("us-east-1", "999999999999"), config,
                new AccountAwareStorageBackend<>(rawProxies, null, account),
                new AccountAwareStorageBackend<>(rawGroups, null, account),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        assertEquals(Optional.empty(), foreign.findStoredArn("proxy", List.of("one"), "us-east-1"));
    }

    @Test
    void storedIamTagsReadLegacyRecordsWithoutMigratingOrMutatingThem() {
        String arn = "arn:aws:rds:us-east-1:123456789012:cluster:legacy-tags";
        InMemoryStorage<String, DbCluster> records = new InMemoryStorage<>();
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier("legacy-tags");
        cluster.setDbClusterArn(arn);
        cluster.setTags(new LinkedHashMap<>(Map.of("Owner", "fixture")));
        records.put("legacy-tags", cluster);
        RdsService service = newService(containerManager, proxyManager, new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(records, null, "123456789012"),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        Map<String, String> read = service.storedTags(arn);
        assertEquals(Map.of("Owner", "fixture"), read);
        read.put("Owner", "changed-copy");
        assertEquals(Map.of("Owner", "fixture"), cluster.getTags());
        assertEquals(Set.of("legacy-tags"), records.keys());
        assertEquals(Map.of(), service.storedTags(arn.replace("123456789012", "999999999999")));
    }

    @Test
    void createDbInstanceGeneratesMissingFields() {
        DbInstance instance = rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        assertEquals("mydb", instance.getDbInstanceIdentifier());
        assertNotNull(instance.getDbiResourceId());
        assertTrue(instance.getDbiResourceId().startsWith("db-"));
        assertEquals("arn:aws:rds:us-east-1:123456789012:db:mydb", instance.getDbInstanceArn());
    }

    /** An instance created in China carries an aws-cn ARN, and its own lookup must still find it. */
    @Test
    void aChinaInstanceIsFoundAfterCreation() {
        regionResolver = new RegionResolver("cn-north-1", "123456789012");
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        DbInstance instance = rdsService.createDbInstance("cn-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        assertEquals("arn:aws-cn:rds:cn-north-1:123456789012:db:cn-db", instance.getDbInstanceArn());
        assertEquals("cn-db", rdsService.getDbInstance("cn-db").getDbInstanceIdentifier());
    }

    @Test
    void createDbInstanceSupportsSqlServerEngineIdentifiers() {
        DbInstance instance = rdsService.createDbInstance("sqlserver-db", "sqlserver-se", "15.00",
                "sa", "Password123!", null, "db.t3.micro",
                20, false, null, null, null, null, false);

        assertEquals(DatabaseEngine.SQLSERVER, instance.getEngine());
        assertEquals("sqlserver-se", instance.getEngineIdentifier());
        verify(containerManager).tryStart(any(), any(), any(), any(), eq(DatabaseEngine.SQLSERVER),
                eq("mcr.microsoft.com/mssql/server:2022-CU27-GDR2-ubuntu-22.04"), eq("sa"), eq("Password123!"),
                isNull(), any());
    }

    @Test
    void createDbInstanceRejectsDbNameForSqlServer() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("sqlserver-db", "sqlserver-se", "15.00",
                        "sa", "Password123!", "app", "db.t3.micro",
                        20, false, null, null, null, null, false));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
        assertEquals("DBName must be null for SQL Server.", exception.getMessage());
        verifyNoInteractions(containerManager);
    }

    @Test
    void createDbInstanceMakesRequestedPasswordValidBeforeProxyStartsAcceptingConnections() {
        doAnswer(invocation -> {
            assertEquals(DbInstanceStatus.CREATING,
                    rdsService.getDbInstance("mypostgres").getStatus());
            RdsAuthProxy.MasterPasswordCheck passwordCheck = invocation.getArgument(11);
            assertTrue(passwordCheck.validate("admin", "secret123"));
            assertFalse(passwordCheck.validate("admin", "wrong"));
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());

        DbInstance instance = rdsService.createDbInstance("mypostgres", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro",
                20, false, null, null, null, null, false);

        assertEquals(DbInstanceStatus.AVAILABLE, instance.getStatus());
        assertEquals(DbInstanceStatus.AVAILABLE,
                rdsService.getDbInstance("mypostgres").getStatus());
    }

    @Test
    void createDbInstancePublishesTheBindingIamTokensAndConnectPoliciesAreCheckedAgainst() {
        DbInstance instance = rdsService.createDbInstance("mypostgres", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro",
                20, false, null, null, null, null, false);

        ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
        verify(proxyManager).startProxy(
                eq("rds-resource:" + instance.getDbInstanceArn()), eq(instance.getDbInstanceArn()),
                any(), anyBoolean(), anyInt(), any(), anyInt(), any(), any(), any(), any(), any(),
                binding.capture());
        assertEquals(new RdsProxyBinding(instance.getEndpoint().address(), instance.getProxyPort(),
                        "us-east-1", "123456789012", instance.getDbiResourceId(), true),
                binding.getValue());
    }

    @ParameterizedTest
    @CsvSource({
            "aurora-postgresql, create", "aurora-postgresql, reboot", "aurora-postgresql, retry",
            "aurora-mysql, create", "aurora-mysql, reboot", "aurora-mysql, retry"
    })
    void memberIamBindingUsesClusterResourceIdAcrossRuntimePaths(String engine, String path) {
        if ("retry".equals(path)) {
            when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(null);
        }
        DbCluster cluster = rdsService.createDbCluster("iam-cluster", engine, null,
                "admin", "password", "dbname", true, null);
        clearInvocations(proxyManager);
        DbInstance member = rdsService.createDbInstance("iam-member", engine, null,
                null, null, "dbname", "db.serverless",
                0, true, null, null, "iam-cluster");
        if (!"create".equals(path)) {
            clearInvocations(proxyManager);
            if ("reboot".equals(path)) {
                rdsService.rebootDbInstance("iam-member");
            } else {
                when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                        .thenReturn(new RdsContainerHandle("late-container", cluster.getDbClusterArn(),
                                "iam-cluster", "127.0.0.1", 15432));
                rdsService.ensureInstanceBackend("iam-member", "us-east-1");
            }
        }
        ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
        verify(proxyManager).startProxy(eq("rds-resource:" + member.getDbInstanceArn()),
                eq(cluster.getDbClusterArn()), any(), eq(true), anyInt(), any(), anyInt(), any(),
                any(), any(), any(), any(), binding.capture());
        assertEquals(cluster.getDbClusterResourceId(), binding.getValue().resourceId());
        assertNotEquals(member.getDbiResourceId(), binding.getValue().resourceId());
        assertEquals("123456789012", binding.getValue().accountId());
        assertEquals("us-east-1", binding.getValue().region());
    }

    @Test
    void restoredMemberIamBindingsResolveSameNamedClustersByStoredAccountAndRegion() {
        String defaultAccount = "123456789012";
        InMemoryStorage<String, DbCluster> rawClusters = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> rawInstances = new InMemoryStorage<>();
        int port = 7000;
        for (String account : List.of(defaultAccount, "999999999999")) {
            for (String region : List.of("us-east-1", "us-west-2")) {
                DbCluster cluster = persistedCluster(account, "password", port++);
                cluster.setDbClusterArn("arn:aws:rds:" + region + ":" + account + ":cluster:cluster1");
                cluster.setDbClusterResourceId("cluster-" + account + "-" + region);
                DbInstance member = persistedInstance("member", account, "password", port++);
                member.setDbInstanceArn("arn:aws:rds:" + region + ":" + account + ":db:member");
                member.setDbiResourceId("db-" + account + "-" + region);
                member.setDbClusterIdentifier("cluster1");
                member.setIamDatabaseAuthenticationEnabled(true);
                cluster.getDbClusterMembers().add("member");
                rawClusters.put(account + "/" + region + "::cluster1", cluster);
                rawInstances.put(account + "/" + region + "::member", member);
            }
        }
        RdsService service = newService(containerManager, proxyManager,
                new AccountAwareStorageBackend<>(rawInstances, null, defaultAccount),
                new AccountAwareStorageBackend<>(rawClusters, null, defaultAccount),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.restorePersistedRuntime();
        for (String account : List.of(defaultAccount, "999999999999")) {
            for (String region : List.of("us-east-1", "us-west-2")) {
                ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
                verify(proxyManager).startProxy(
                        eq("rds-resource:arn:aws:rds:" + region + ":" + account + ":db:member"),
                        eq("arn:aws:rds:" + region + ":" + account + ":cluster:cluster1"),
                        any(), eq(true), anyInt(), any(), anyInt(), any(), any(), any(), any(), any(),
                        binding.capture());
                assertEquals("cluster-" + account + "-" + region, binding.getValue().resourceId());
                assertEquals(account, binding.getValue().accountId());
                assertEquals(region, binding.getValue().region());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,16.3,false", "aurora-mysql,8.0,false",
            "aurora-postgresql,16.3,true", "aurora-mysql,8.0,true"})
    void modifyClusterIamAuthenticationUpdatesExistingMembers(String engine, String version, boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        DbCluster cluster = rdsService.createDbCluster("iam-cluster", engine, version,
                "admin", "password", "dbname", false, null);
        DbInstance member = rdsService.createDbInstance("iam-member", engine, version,
                null, null, "dbname", "db.r5.large",
                20, false, null, null, "iam-cluster", null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());
        cluster.getDbClusterMembers().add("missing-member");
        clearInvocations(proxyManager);

        for (boolean enabled : List.of(true, false)) {
            rdsService.modifyDbCluster("iam-cluster", null, enabled);

            assertEquals(enabled, rdsService.getDbCluster("iam-cluster").isIamDatabaseAuthenticationEnabled());
            assertEquals(enabled, rdsService.getDbInstance("iam-member").isIamDatabaseAuthenticationEnabled());
            verify(proxyManager).updateIamEnabled("rds-resource:" + cluster.getDbClusterArn(), enabled);
            verify(proxyManager).updateIamEnabled("rds-resource:" + member.getDbInstanceArn(), enabled);
            clearInvocations(proxyManager);
            rdsService.modifyDbCluster("iam-cluster", null, null);
            assertEquals(enabled, rdsService.getDbInstance("iam-member").isIamDatabaseAuthenticationEnabled());
            verifyNoInteractions(proxyManager);
        }
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,16.3,false", "aurora-mysql,8.0,false",
            "aurora-postgresql,16.3,true", "aurora-mysql,8.0,true"})
    void modifyClusterIamAuthenticationFindsMembersMissingFromClusterList(
            String engine, String version, boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        DbCluster cluster = rdsService.createDbCluster("iam-cluster", engine, version,
                "admin", "password", "dbname", false, null);
        DbInstance member = rdsService.createDbInstance("iam-member", engine, version,
                null, null, "dbname", "db.r5.large",
                20, false, null, null, "iam-cluster", null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());
        rdsService.createDbInstance("standalone", engine, version,
                "admin", "password", "dbname", "db.r5.large",
                20, false, null, null, null);
        cluster.getDbClusterMembers().clear();
        clearInvocations(proxyManager);

        for (boolean enabled : List.of(true, false)) {
            rdsService.modifyDbCluster("iam-cluster", null, enabled);

            assertEquals(enabled, rdsService.getDbInstance("iam-member").isIamDatabaseAuthenticationEnabled());
            assertFalse(rdsService.getDbInstance("standalone").isIamDatabaseAuthenticationEnabled());
            verify(proxyManager).updateIamEnabled("rds-resource:" + cluster.getDbClusterArn(), enabled);
            verify(proxyManager).updateIamEnabled("rds-resource:" + member.getDbInstanceArn(), enabled);
            verifyNoMoreInteractions(proxyManager);
            clearInvocations(proxyManager);
        }
    }

    @Test
    void memberPasswordModificationPreservesSameNamedResourcesInOtherAccountsAndRegions() {
        InMemoryStorage<String, DbInstance> rawInstances = new InMemoryStorage<>();
        InMemoryStorage<String, DbCluster> rawClusters = new InMemoryStorage<>();
        String accountA = "111111111111";
        String accountB = "222222222222";
        RdsService serviceA = new RdsService(containerManager, proxyManager, ec2Service,
                new RegionResolver("us-east-1", accountA), config,
                new AccountAwareStorageBackend<>(rawInstances, null, accountA),
                new AccountAwareStorageBackend<>(rawClusters, null, accountA),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        RdsService serviceB = new RdsService(containerManager, proxyManager, ec2Service,
                new RegionResolver("us-east-1", accountB), config,
                new AccountAwareStorageBackend<>(rawInstances, null, accountB),
                new AccountAwareStorageBackend<>(rawClusters, null, accountB),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        for (RdsService service : List.of(serviceA, serviceB)) {
            for (String region : List.of("us-east-1", "us-west-2")) {
                service.createDbCluster("shared-cluster", "aurora-postgresql", "16.3",
                        "admin", "password", "dbname", false, null, null, null, false, region);
                service.createDbInstance("shared-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.r5.large", 20, false, null, null,
                        "shared-cluster", null, false, false, null, Map.of(), List.of(), region);
            }
        }
        clearInvocations(proxyManager);

        serviceA.modifyDbInstance("shared-member", "MemberOnlyPassword!", true, null, null, null, "us-east-1");
        for (String account : List.of(accountA, accountB)) {
            for (String region : List.of("us-east-1", "us-west-2")) {
                DbInstance member = rawInstances.get(account + "/" + region + "::shared-member").orElseThrow();
                DbCluster cluster = rawClusters.get(account + "/" + region + "::shared-cluster").orElseThrow();
                assertEquals("password", member.getMasterPassword());
                assertEquals("password", cluster.getMasterPassword());
                assertEquals(account.equals(accountA) && region.equals("us-east-1"),
                        member.isIamDatabaseAuthenticationEnabled());
                assertFalse(cluster.isIamDatabaseAuthenticationEnabled());
            }
        }
    }

    @Test
    void modifyClusterCredentialsAndIamKeepOtherAccountsAndRegionsUnchanged() {
        InMemoryStorage<String, DbInstance> rawInstances = new InMemoryStorage<>();
        InMemoryStorage<String, DbCluster> rawClusters = new InMemoryStorage<>();
        String accountA = "111111111111";
        String accountB = "222222222222";
        RdsService serviceA = new RdsService(containerManager, proxyManager, ec2Service,
                new RegionResolver("us-east-1", accountA), config,
                new AccountAwareStorageBackend<>(rawInstances, null, accountA),
                new AccountAwareStorageBackend<>(rawClusters, null, accountA),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        RdsService serviceB = new RdsService(containerManager, proxyManager, ec2Service,
                new RegionResolver("us-east-1", accountB), config,
                new AccountAwareStorageBackend<>(rawInstances, null, accountB),
                new AccountAwareStorageBackend<>(rawClusters, null, accountB),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        for (RdsService service : List.of(serviceA, serviceB)) {
            for (String region : List.of("us-east-1", "us-west-2")) {
                service.createDbCluster("shared-cluster", "aurora-postgresql", "16.3",
                        "admin", "password", "dbname", false, null, null, null, false, region);
                service.createDbInstance("shared-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.r5.large", 20, false, null, null,
                        "shared-cluster", null, false, false, null, Map.of(), List.of(), region);
            }
        }
        clearInvocations(proxyManager);

        serviceA.modifyDbCluster("shared-cluster", "ScopedPassword!", true, "us-east-1");

        for (String account : List.of(accountA, accountB)) {
            for (String region : List.of("us-east-1", "us-west-2")) {
                boolean enabled = account.equals(accountA) && region.equals("us-east-1");
                DbCluster cluster = rawClusters.get(account + "/" + region + "::shared-cluster").orElseThrow();
                DbInstance member = rawInstances.get(account + "/" + region + "::shared-member").orElseThrow();
                assertEquals(enabled, cluster.isIamDatabaseAuthenticationEnabled());
                assertEquals(enabled, member.isIamDatabaseAuthenticationEnabled());
                assertEquals(enabled ? "ScopedPassword!" : "password", cluster.getMasterPassword());
                assertEquals(enabled ? "ScopedPassword!" : "password", member.getMasterPassword());
                verify(proxyManager, times(enabled ? 1 : 0))
                        .updateMasterPassword("rds-resource:" + cluster.getDbClusterArn(), "ScopedPassword!");
                verify(proxyManager, times(enabled ? 1 : 0))
                        .updateMasterPassword("rds-resource:" + member.getDbInstanceArn(), "ScopedPassword!");
                verify(proxyManager, times(enabled ? 1 : 0))
                        .updateIamEnabled("rds-resource:" + cluster.getDbClusterArn(), true);
                verify(proxyManager, times(enabled ? 1 : 0))
                        .updateIamEnabled("rds-resource:" + member.getDbInstanceArn(), true);
            }
        }
    }

    @Test
    void logFilesRecoverAMissingContainerOnceThenReportTheInstanceNotReady() {
        when(rdsConfig.mock()).thenReturn(true);
        rdsService.createDbInstance("logs-db", "postgres", "16.3", "admin", "password", "appdb",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());
        when(rdsConfig.mock()).thenReturn(false);
        RdsService service = spy(rdsService);
        DbInstance recovered = new DbInstance();
        recovered.setContainerId("fresh-container");
        doReturn(recovered).when(service).ensureInstanceBackend(eq("logs-db"), any());

        // No container id on file: the backend is found once and its log read.
        when(containerManager.readLog("fresh-container"))
                .thenReturn(List.of("2026-10-15T10:00:00Z LOG:  database system is ready to accept connections"));
        assertEquals(List.of("error/postgresql.log.2026-10-15-10"),
                service.describeDbLogFiles(null, "logs-db", null, null, null, null, null).files().stream()
                        .map(RdsLogFiles.LogFile::name).toList());

        // Docker does not know the recovered container either: the instance is not ready.
        when(containerManager.readLog("fresh-container")).thenReturn(null);
        AwsException notReady = assertThrows(AwsException.class,
                () -> service.describeDbLogFiles(null, "logs-db", null, null, null, null, null));
        assertEquals("DBInstanceNotReady", notReady.getErrorCode());

        // A read that times out is a failure, not a short log.
        when(containerManager.readLog("fresh-container")).thenThrow(new IllegalStateException("Timed out"));
        assertEquals("InternalFailure", assertThrows(AwsException.class,
                () -> service.describeDbLogFiles(null, "logs-db", null, null, null, null, null)).getErrorCode());
    }

    @Test
    void replacedClusterCannotReceiveAnOldMemberPublicationAndRetryReusesThePort() throws Exception {
        when(rdsConfig.mock()).thenReturn(false);
        rdsService.createDbCluster("replaced-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        CountDownLatch endpoint = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        when(rdsConfig.endpointHost()).thenAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                endpoint.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
            return Optional.empty();
        });
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<DbInstance> creation = worker.submit(() -> rdsService.createDbInstance("replacement-member",
                    "aurora-postgresql", "16.3", null, null, "dbname", "db.r5.large", 20,
                    true, null, null, "replaced-cluster", null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults()));
            assertTrue(endpoint.await(5, TimeUnit.SECONDS));
            rdsService.deleteDbCluster("replaced-cluster");
            rdsService.createDbCluster("replaced-cluster", "aurora-postgresql", "16.3",
                    "admin", "password", "dbname", true, null);
            release.countDown();
            ExecutionException failed = assertThrows(ExecutionException.class, () -> creation.get(5, TimeUnit.SECONDS));
            AwsException cause = assertInstanceOf(AwsException.class, failed.getCause());
            assertEquals("InvalidDBClusterStateFault", cause.getErrorCode());
            assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                    () -> rdsService.getDbInstance("replacement-member")).getErrorCode());
            assertTrue(rdsService.getDbCluster("replaced-cluster").getDbClusterMembers().isEmpty());
            DbInstance retry = rdsService.createDbInstance("replacement-member", "aurora-postgresql", "16.3",
                    null, null, "dbname", "db.r5.large", 20, false, null, null, "replaced-cluster",
                    null, false, false, null, Map.of(), List.of(), null, null, true,
                    DbInstanceSettings.defaults(), true, 7001, false);
            assertEquals(7001, retry.getProxyPort());
            assertTrue(retry.isIamDatabaseAuthenticationEnabled());
        } finally {
            release.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void standaloneCertificatePreparationDoesNotBlockUnrelatedMetadata() throws Exception {
        int port;
        try (ServerSocket reservation = new ServerSocket(0)) {
            port = reservation.getLocalPort();
        }
        when(rdsConfig.proxyBasePort()).thenReturn(port);
        when(rdsConfig.proxyMaxPort()).thenReturn(port);
        RdsProxyTlsCertificates certificates = mock(RdsProxyTlsCertificates.class);
        CountDownLatch preparing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            preparing.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(certificates).ensureHost(anyString());
        RdsProxyManager manager = new RdsProxyManager(mock(RdsSigV4Validator.class), certificates,
                config, RdsBackendGate.OPEN, containerManager, mock(RdsMysqlIamLogins.class));
        RdsService service = newService(containerManager, manager, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createGlobalCluster("unrelated-global", null, "aurora-postgresql", "16.3",
                "dbname", false, false, Map.of(), "us-east-1");
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<DbInstance> creation = workers.submit(() -> service.createDbInstance("standalone",
                    "postgres", "16.3", "admin", "password", "dbname", "db.r5.large", 20,
                    false, null, null, null, null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults()));
            assertTrue(preparing.await(5, TimeUnit.SECONDS));
            Future<GlobalCluster> unrelated = workers.submit(() -> service.describeGlobalCluster("unrelated-global"));
            assertEquals("unrelated-global", unrelated.get(1, TimeUnit.SECONDS).getGlobalClusterIdentifier());
            release.countDown();
            assertEquals(DbInstanceStatus.AVAILABLE, creation.get(5, TimeUnit.SECONDS).getStatus());
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            manager.stopAll();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void memberPublicationAndClusterIamToggleKeepProxyStateConsistent(boolean initiallyEnabled) throws Exception {
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("race-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", initiallyEnabled, null);
        service.createGlobalCluster("unrelated-global", null, "aurora-postgresql", "16.3",
                "dbname", false, false, Map.of(), "us-east-1");
        CountDownLatch published = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean firstPublication = new AtomicBoolean(true);
        AtomicBoolean installed = new AtomicBoolean(false);
        AtomicBoolean proxyIam = new AtomicBoolean(initiallyEnabled);
        doAnswer(call -> {
            Object result = call.callRealMethod();
            DbInstance value = call.getArgument(1);
            if ("race-member".equals(value.getDbInstanceIdentifier()) && firstPublication.compareAndSet(true, false)) {
                published.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
            return result;
        }).when(instances).put(any(), any());
        doAnswer(call -> {
            proxyIam.set(call.getArgument(3));
            installed.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        doAnswer(call -> {
            String key = call.getArgument(0);
            if (key.endsWith(":db:race-member") && installed.get()) {
                proxyIam.set(call.getArgument(1));
            }
            return null;
        }).when(proxyManager).updateIamEnabled(any(), anyBoolean());
        ExecutorService workers = Executors.newFixedThreadPool(4);
        AtomicReference<Thread> modifierThread = new AtomicReference<>();
        AtomicReference<Thread> deletionThread = new AtomicReference<>();
        try {
            Future<DbInstance> creation = workers.submit(() -> service.createDbInstance("race-member",
                    "aurora-postgresql", "16.3", null, null, "dbname", "db.r5.large", 20,
                    !initiallyEnabled, null, null, "race-cluster", null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults()));
            assertTrue(published.await(5, TimeUnit.SECONDS));
            Future<DbCluster> modification = workers.submit(() -> {
                modifierThread.set(Thread.currentThread());
                return service.modifyDbCluster("race-cluster", null, !initiallyEnabled);
            });
            await().atMost(Duration.ofSeconds(5)).until(() -> modification.isDone()
                    || (modifierThread.get() != null && modifierThread.get().getState() == Thread.State.BLOCKED));
            Future<AwsException> deletion = workers.submit(() -> {
                deletionThread.set(Thread.currentThread());
                return assertThrows(AwsException.class, () -> service.deleteDbCluster("race-cluster"));
            });
            await().atMost(Duration.ofSeconds(5)).until(() -> deletion.isDone()
                    || (deletionThread.get() != null && deletionThread.get().getState() == Thread.State.BLOCKED));
            Future<GlobalCluster> unrelated = workers.submit(() -> service.describeGlobalCluster("unrelated-global"));
            assertEquals("unrelated-global", unrelated.get(1, TimeUnit.SECONDS).getGlobalClusterIdentifier());
            release.countDown();
            creation.get(5, TimeUnit.SECONDS);
            modification.get(5, TimeUnit.SECONDS);
            assertEquals("InvalidDBClusterStateFault", deletion.get(5, TimeUnit.SECONDS).getErrorCode());
            assertTrue(installed.get());
            assertEquals(!initiallyEnabled, service.getDbCluster("race-cluster").isIamDatabaseAuthenticationEnabled());
            assertEquals(!initiallyEnabled, service.getDbInstance("race-member").isIamDatabaseAuthenticationEnabled());
            assertEquals(!initiallyEnabled, proxyIam.get());
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void standaloneRebootDoesNotBlockUnrelatedMetadataDuringBackendStop() throws Exception {
        rdsService.createGlobalCluster("reboot-unrelated", null, "aurora-postgresql", "16.3",
                "dbname", false, false, Map.of(), "us-east-1");
        rdsService.createDbInstance("reboot-progress", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro", 20,
                false, null, null, null, null, false);
        CountDownLatch stopping = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            stopping.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(containerManager).stop(any());
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<DbInstance> reboot = workers.submit(() -> rdsService.rebootDbInstance("reboot-progress"));
            assertTrue(stopping.await(5, TimeUnit.SECONDS));
            Future<GlobalCluster> unrelated = workers.submit(() -> rdsService.describeGlobalCluster("reboot-unrelated"));
            assertEquals("reboot-unrelated", unrelated.get(1, TimeUnit.SECONDS).getGlobalClusterIdentifier());
            release.countDown();
            assertEquals(DbInstanceStatus.AVAILABLE, reboot.get(5, TimeUnit.SECONDS).getStatus());
            assertEquals("localhost", rdsService.getDbInstance("reboot-progress").getContainerHost());
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "modify", "stop", "reboot"})
    void memberLifecycleWaitsForPublicationWithoutBlockingMetadata(String operation) throws Exception {
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("race-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        service.createGlobalCluster("unrelated-global", null, "aurora-postgresql", "16.3",
                "dbname", false, false, Map.of(), "us-east-1");
        CountDownLatch published = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean firstPublication = new AtomicBoolean(true);
        AtomicBoolean installed = new AtomicBoolean(false);
        AtomicBoolean proxyIam = new AtomicBoolean(false);
        AtomicReference<String> memberBackend = new AtomicReference<>();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            DbInstance value = call.getArgument(1);
            if ("race-member".equals(value.getDbInstanceIdentifier()) && firstPublication.compareAndSet(true, false)) {
                published.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
            return result;
        }).when(instances).put(any(), any());
        doAnswer(call -> {
            if (((String) call.getArgument(0)).endsWith(":db:race-member")) {
                memberBackend.set(call.getArgument(5));
            }
            proxyIam.set(call.getArgument(3));
            installed.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        doAnswer(call -> {
            String key = call.getArgument(0);
            if (key.endsWith(":db:race-member") && installed.get()) {
                proxyIam.set(call.getArgument(1));
            }
            return null;
        }).when(proxyManager).updateIamEnabled(any(), anyBoolean());
        doAnswer(call -> {
            installed.set(false);
            return null;
        }).when(proxyManager).stopProxy(any());
        ExecutorService workers = Executors.newFixedThreadPool(4);
        AtomicReference<Thread> modifierThread = new AtomicReference<>();
        try {
            Future<DbInstance> creation = workers.submit(() -> service.createDbInstance("race-member",
                    "aurora-postgresql", "16.3", null, null, "dbname", "db.r5.large", 20,
                    true, null, null, "race-cluster", null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults()));
            assertTrue(published.await(5, TimeUnit.SECONDS));
            if ("reboot".equals(operation)) {
                when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                        .thenReturn(new RdsContainerHandle("replacement-container", "race-cluster", "new-backend", 6543));
            }
            Future<?> modification = workers.submit(() -> {
                modifierThread.set(Thread.currentThread());
                switch (operation) {
                    case "delete" -> service.deleteDbInstance("race-member");
                    case "modify" -> service.modifyDbInstance("race-member", null, true, null);
                    case "stop" -> service.stopDbCluster("race-cluster", "us-east-1");
                    case "reboot" -> service.rebootDbCluster("race-cluster", "us-east-1");
                    default -> throw new AssertionError(operation);
                }
            });
            await().atMost(Duration.ofSeconds(5)).until(() -> modification.isDone()
                    || (modifierThread.get() != null && modifierThread.get().getState() == Thread.State.BLOCKED));
            Future<GlobalCluster> unrelated = workers.submit(() -> service.describeGlobalCluster("unrelated-global"));
            assertEquals("unrelated-global", unrelated.get(1, TimeUnit.SECONDS).getGlobalClusterIdentifier());
            release.countDown();
            creation.get(5, TimeUnit.SECONDS);
            modification.get(5, TimeUnit.SECONDS);
            if ("delete".equals(operation)) {
                assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                        () -> service.getDbInstance("race-member")).getErrorCode());
                assertFalse(installed.get());
                assertFalse(service.getDbCluster("race-cluster").getDbClusterMembers().contains("race-member"));
            } else if ("modify".equals(operation)) {
                assertTrue(installed.get());
                assertTrue(service.getDbInstance("race-member").isIamDatabaseAuthenticationEnabled());
                assertTrue(proxyIam.get());
            } else if ("stop".equals(operation)) {
                assertEquals(DbInstanceStatus.STOPPED, service.getDbCluster("race-cluster").getStatus());
                assertEquals(DbInstanceStatus.STOPPED, service.getDbInstance("race-member").getStatus());
                assertFalse(installed.get());
                assertTrue(service.getDbCluster("race-cluster").getDbClusterMembers().contains("race-member"));
            } else {
                assertEquals(DbInstanceStatus.AVAILABLE, service.getDbInstance("race-member").getStatus());
                assertEquals("new-backend", service.getDbCluster("race-cluster").getContainerHost());
                assertEquals("new-backend", service.getDbInstance("race-member").getContainerHost());
                assertEquals("new-backend", memberBackend.get());
                assertTrue(installed.get());
            }
        } finally {
            release.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }


    @ParameterizedTest
    @CsvSource({"aurora-postgresql, username, true", "aurora-postgresql, username, false",
            "aurora-postgresql, password, true", "aurora-postgresql, password, false",
            "aurora-mysql, username, true", "aurora-mysql, username, false",
            "aurora-mysql, password, true", "aurora-mysql, password, false"})
    void clusterMemberRejectsExplicitMasterCredentialsBeforeAllocation(String engine, String field, boolean matching) {
        when(rdsConfig.mock()).thenReturn(true);
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        DbCluster cluster = rdsService.createDbCluster("reject-member-credentials", engine, null,
                "clusteradmin", "ClusterPassword!", "dbname", false, null);
        String username = "username".equals(field) ? matching ? "clusteradmin" : "differentadmin" : null;
        String password = "password".equals(field) ? matching ? "ClusterPassword!" : "DifferentPassword!" : null;
        clearInvocations(containerManager, proxyManager, kmsService);
        AwsException rejected = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "rejected-member", engine, null, username, password,
                "dbname", "db.serverless", 0, false, null, null, "reject-member-credentials"));
        assertEquals("InvalidParameterCombination", rejected.getErrorCode());
        assertEquals(400, rejected.getHttpStatus());
        assertEquals("The requested DB Instance will be a member of a DB Cluster. "
                + ("password".equals(field) ? "Set master user password for the DB Cluster."
                : "Set master user name for the DB Cluster."), rejected.getMessage());
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.getDbInstance("rejected-member")).getErrorCode());
        assertTrue(cluster.getDbClusterMembers().isEmpty());
        verifyNoInteractions(containerManager, proxyManager, kmsService);
        DbInstance retry = rdsService.createDbInstance("rejected-member", engine, null, null, null,
                "dbname", "db.serverless", 0, false, null, null, "reject-member-credentials");
        assertEquals(7001, retry.getProxyPort());
        assertEquals(cluster.getMasterUsername(), retry.getMasterUsername());
        assertEquals(cluster.getMasterPassword(), retry.getMasterPassword());
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql, false", "aurora-postgresql, true",
            "aurora-mysql, false", "aurora-mysql, true"})
    void acceptedPasswordForUnprovisionedClusterUpdatesCanonicalMembers(String engine, boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(true);
        DbCluster cluster = rdsService.createDbCluster("offline-credentials", engine, null,
                "clusteradmin", "OldPassword!", "dbname", false, null);
        DbInstance member = rdsService.createDbInstance("offline-member", engine, null, null, null,
                "dbname", "db.serverless", 0, false, null, null, "offline-credentials");
        DbCluster other = rdsService.createDbCluster("other-offline-credentials", engine, null,
                "otheradmin", "OtherPassword!", "dbname", false, null);
        DbInstance sibling = rdsService.createDbInstance("other-offline-member", engine, null, null, null,
                "dbname", "db.serverless", 0, false, null, null, "other-offline-credentials");
        assertNull(cluster.getContainerId());
        assertNull(cluster.getDockerVolumeName());
        cluster.getDbClusterMembers().clear();
        when(rdsConfig.mock()).thenReturn(mockMode);
        clearInvocations(containerManager, proxyManager);
        rdsService.modifyDbCluster("offline-credentials", "AcceptedPassword!", null);
        assertEquals("AcceptedPassword!", cluster.getMasterPassword());
        assertEquals("AcceptedPassword!", member.getMasterPassword());
        assertEquals("AcceptedPassword!", rdsService.getDbInstance("offline-member").getMasterPassword());
        assertEquals("OtherPassword!", other.getMasterPassword());
        assertEquals("OtherPassword!", sibling.getMasterPassword());
        verify(containerManager, never()).rotateMasterPassword(any(), any(), any(), any(), any(), any());
        verify(proxyManager).updateMasterPassword("rds-resource:" + cluster.getDbClusterArn(), "AcceptedPassword!");
        verify(proxyManager).updateMasterPassword("rds-resource:" + member.getDbInstanceArn(), "AcceptedPassword!");
        verify(proxyManager, never()).updateMasterPassword(eq("rds-resource:" + sibling.getDbInstanceArn()), any());
        when(rdsConfig.mock()).thenReturn(false);
        clearInvocations(containerManager, proxyManager);
        DbInstance started = rdsService.ensureInstanceBackend("offline-member", "us-east-1");
        assertNotNull(started.getContainerId());
        verify(containerManager).tryStart(eq(cluster.getDbClusterArn()), eq("offline-credentials"), any(), any(),
                eq(cluster.getEngine()), any(), eq("clusteradmin"), eq("AcceptedPassword!"), eq("dbname"), any());
        verify(proxyManager).startProxy(eq("rds-resource:" + member.getDbInstanceArn()),
                eq(cluster.getDbClusterArn()), any(), anyBoolean(), anyInt(), any(), anyInt(), any(),
                eq("clusteradmin"), eq("AcceptedPassword!"), eq("dbname"), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,16.3,false,false", "aurora-postgresql,16.3,true,false",
            "aurora-mysql,8.0,false,false", "aurora-mysql,8.0,true,false",
            "aurora-postgresql,16.3,false,true", "aurora-postgresql,16.3,true,true",
            "aurora-mysql,8.0,false,true", "aurora-mysql,8.0,true,true"})
    void newClusterMembersInheritIamAuthentication(String engine, String version,
                                                  boolean clusterEnabled, boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        rdsService.createDbCluster("iam-cluster", engine, version,
                "admin", "password", "dbname", clusterEnabled, null);
        clearInvocations(proxyManager);

        DbInstance member = rdsService.createDbInstance("iam-member", engine, version,
                null, null, "dbname", "db.r5.large", 20, !clusterEnabled,
                null, null, "iam-cluster", null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());

        assertEquals(clusterEnabled, member.isIamDatabaseAuthenticationEnabled());
        assertEquals(clusterEnabled, rdsService.getDbInstance("iam-member").isIamDatabaseAuthenticationEnabled());
        if (mockMode) {
            verifyNoInteractions(proxyManager);
        } else {
            verify(proxyManager).startProxy(eq("rds-resource:" + member.getDbInstanceArn()),
                    eq("arn:aws:rds:us-east-1:123456789012:cluster:iam-cluster"), any(),
                    eq(clusterEnabled), anyInt(), any(), anyInt(), any(), any(), any(), any(), any(), any());
        }
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql, username", "aurora-postgresql, password", "aurora-postgresql, both",
            "aurora-mysql, username", "aurora-mysql, password", "aurora-mysql, both"})
    void missingClusterCredentialsDoNotEraseExistingMemberDefaults(String engine, String missing) {
        when(rdsConfig.mock()).thenReturn(false);
        String clusterUser = "username".equals(missing) || "both".equals(missing) ? null : "clusteradmin";
        String clusterPassword = "password".equals(missing) || "both".equals(missing) ? null : "ClusterPassword!";
        rdsService.createDbCluster("incomplete-credentials-cluster", engine, null,
                clusterUser, clusterPassword, "dbname", true, null);
        clearInvocations(proxyManager);
        DbInstance member = rdsService.createDbInstance("incomplete-credentials-member", engine, null,
                null, null, "dbname", "db.serverless", 0, true,
                null, null, "incomplete-credentials-cluster");
        String expectedUser = clusterUser != null ? clusterUser : "root";
        String expectedPassword = clusterPassword;
        assertEquals(expectedUser, member.getMasterUsername());
        assertEquals(expectedPassword, member.getMasterPassword());
        if (expectedPassword != null) {
            assertTrue(rdsService.validateDbPassword("incomplete-credentials-member", expectedUser, expectedPassword));
        } else {
            assertFalse(rdsService.validateDbPassword("incomplete-credentials-member", expectedUser, "invented-password"));
        }
        verify(proxyManager).startProxy(eq("rds-resource:" + member.getDbInstanceArn()),
                eq("arn:aws:rds:us-east-1:123456789012:cluster:incomplete-credentials-cluster"),
                any(), eq(true), anyInt(), any(), anyInt(), any(), eq(expectedUser), eq(expectedPassword),
                eq("dbname"), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aurora-postgresql", "aurora-mysql"})
    void memberCreationUsesCredentialsRotatedBeforePublication(String engine) throws Exception {
        when(rdsConfig.mock()).thenReturn(false);
        DbCluster cluster = rdsService.createDbCluster("credential-race-cluster", engine, null,
                "clusteradmin", "OriginalPassword!", "dbname", true, null);
        clearInvocations(proxyManager);
        CountDownLatch endpoint = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        when(rdsConfig.endpointHost()).thenAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                endpoint.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
            return Optional.empty();
        });
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<DbInstance> creation = worker.submit(() -> rdsService.createDbInstance("credential-race-member",
                    engine, null, null, null, "dbname", "db.serverless", 0, true, null, null,
                    "credential-race-cluster"));
            assertTrue(endpoint.await(5, TimeUnit.SECONDS));
            rdsService.modifyDbCluster("credential-race-cluster", "RotatedPassword!", null);
            assertEquals("RotatedPassword!", cluster.getMasterPassword());
            release.countDown();
            DbInstance member = creation.get(5, TimeUnit.SECONDS);
            assertEquals("clusteradmin", member.getMasterUsername());
            assertEquals("RotatedPassword!", member.getMasterPassword());
            assertEquals("RotatedPassword!", rdsService.getDbInstance("credential-race-member").getMasterPassword());
            verify(proxyManager).startProxy(eq("rds-resource:" + member.getDbInstanceArn()),
                    eq(cluster.getDbClusterArn()), any(), eq(true), anyInt(), any(), anyInt(), any(),
                    eq("clusteradmin"), eq("RotatedPassword!"), eq("dbname"), any(), any());
        } finally {
            release.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "aurora-postgresql, false, false", "aurora-postgresql, false, true",
            "aurora-postgresql, true, false", "aurora-postgresql, true, true",
            "aurora-mysql, false, false", "aurora-mysql, false, true",
            "aurora-mysql, true, false", "aurora-mysql, true, true"
    })
    void newClusterMemberUsesClusterMasterCredentials(String engine, boolean mockMode, boolean conflicting) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        DbCluster cluster = rdsService.createDbCluster("credentials-cluster", engine, null,
                "clusteradmin", "ClusterPassword!", "dbname", true, null);
        clearInvocations(proxyManager);
        if (conflicting) {
            AwsException rejected = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                    "credentials-member", engine, null, "differentuser", "DifferentPassword!",
                    "dbname", "db.serverless", 0, true, null, null, "credentials-cluster"));
            assertEquals("InvalidParameterCombination", rejected.getErrorCode());
        }
        DbInstance member = rdsService.createDbInstance("credentials-member", engine, null, null, null,
                "dbname", "db.serverless", 0, true, null, null, "credentials-cluster");
        assertEquals(cluster.getMasterUsername(), member.getMasterUsername());
        assertEquals(cluster.getMasterPassword(), member.getMasterPassword());
        assertEquals("clusteradmin", rdsService.getDbInstance("credentials-member").getMasterUsername());
        if (mockMode) {
            verifyNoInteractions(proxyManager);
        } else {
            verify(proxyManager).startProxy(eq("rds-resource:" + member.getDbInstanceArn()),
                    eq(cluster.getDbClusterArn()), any(), eq(true), anyInt(), any(), anyInt(), any(),
                    eq("clusteradmin"), eq("ClusterPassword!"), eq("dbname"), any(), any());
        }
    }

    @Test
    void createDbInstanceLeavesPostgresIamTokensUnboundWhenTheBindingIsTurnedOff() {
        when(rdsConfig.iamTokenEndpointBinding()).thenReturn(false);

        rdsService.createDbInstance("mypostgres", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro",
                20, false, null, null, null, null, false);

        ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), binding.capture());
        assertFalse(binding.getValue().tokensBoundToEndpoint());
    }

    @Test
    void createDbInstanceAlwaysBindsMysqlIamTokensToTheEndpoint() {
        when(rdsConfig.iamTokenEndpointBinding()).thenReturn(false);

        rdsService.createDbInstance("mymysql", "mysql", "8.0",
                "admin", "secret123", null, "db.t3.micro",
                20, false, null, null, null, null, false);

        ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), binding.capture());
        assertTrue(binding.getValue().tokensBoundToEndpoint(),
                "MySQL bound tokens to the endpoint before the setting existed and keeps doing so");
    }

    @Test
    void createDbInstanceRemovesVisibleRecordWhenProxyStartupFails() {
        doThrow(new IllegalStateException("proxy down"))
                .when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());

        assertThrows(IllegalStateException.class, () -> rdsService.createDbInstance(
                "mypostgres", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro",
                20, false, null, null, null, null, false));
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("mypostgres"));
    }

    @Test
    void failedInstanceProxyStartCleansBackendAndReusesPort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        String instanceArn = "arn:aws:rds:us-east-1:123456789012:db:retry-instance";
        IllegalStateException startupFailure = new IllegalStateException("proxy start failed");
        doThrow(startupFailure).doNothing().when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());

        assertSame(startupFailure, assertThrows(IllegalStateException.class, () ->
                rdsService.createDbInstance("retry-instance", "postgres", "13",
                        "admin", "secret123", null, "db.t3.micro",
                        20, false, null, null, null, null, false)));
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("retry-instance"));

        ArgumentCaptor<String> volumeName = ArgumentCaptor.forClass(String.class);
        verify(containerManager).tryStart(eq(instanceArn), eq("retry-instance"), any(), volumeName.capture(),
                any(), any(), any(), any(), any(), any());
        verify(proxyManager).stopProxy("rds-resource:" + instanceArn);
        verify(containerManager).stop(ArgumentMatchers.argThat(
                handle -> "cont-id".equals(handle.getContainerId())));
        verify(containerManager).removeVolume(eq(instanceArn), any(), eq(volumeName.getValue()));

        DbInstance retried = rdsService.createDbInstance("retry-instance", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro",
                20, false, null, null, null, null, false);
        assertEquals(7000, retried.getProxyPort());
    }

    @Test
    void failedInstanceProxyCleanupRetainsRecordAndPort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        IllegalStateException startupFailure = new IllegalStateException("proxy start failed");
        IllegalStateException cleanupFailure = new IllegalStateException("proxy stop failed");
        doThrow(startupFailure).when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        doThrow(cleanupFailure).when(proxyManager).stopProxy(any());

        assertSame(startupFailure, assertThrows(IllegalStateException.class, () ->
                rdsService.createDbInstance("failed-instance", "postgres", "13",
                        "admin", "secret123", null, "db.t3.micro",
                        20, false, null, null, null, null, false)));

        DbInstance retained = rdsService.getDbInstance("failed-instance");
        assertEquals(DbInstanceStatus.DELETING, retained.getStatus());
        assertEquals(7000, retained.getProxyPort());
        AwsException noPort = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("another-instance", "postgres", "13",
                        "admin", "secret123", null, "db.t3.micro",
                        20, false, null, null, null, null, false));
        assertEquals("InsufficientDBInstanceCapacity", noPort.getErrorCode());
    }

    @Test
    void failedInstanceStartRetainsNamedCleanupAfterRestart(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("rds-instance-cleanup.json");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> storage = new PersistentStorage<>(file, type);
        RdsService service = newService(containerManager, proxyManager, storage,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        IllegalStateException startupFailure = new IllegalStateException("Docker create result lost");
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(startupFailure);
        doThrow(new IllegalStateException("cleanup unavailable"))
                .when(containerManager).stopForDelete(any(), any());

        assertSame(startupFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)));
        PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        DbInstance retained = reloaded.get("us-east-1::failed-instance").orElseThrow();
        assertEquals(DbInstanceStatus.DELETING, retained.getStatus());
        assertTrue(retained.isBackendCleanupRequired());
        assertNotNull(retained.getDockerVolumeName());

        RdsContainerManager restartedManager = mock(RdsContainerManager.class);
        RdsService restarted = newService(restartedManager, mock(RdsProxyManager.class), reloaded,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();
        restarted.deleteDbInstance("failed-instance");
        verify(restartedManager).stopForDelete(retained.getDbInstanceArn(), retained.getDockerVolumeName());
        verify(restartedManager).removeVolume(retained.getDbInstanceArn(),
                retained.getContainerStorageResourceId(), retained.getDockerVolumeName());
    }

    @Test
    void failedInstanceCreatePersistsCleanupBeforeStoppingProxy(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("rds-instance-cleanup-order.json");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> storage = new PersistentStorage<>(file, type);
        RdsService service = newService(containerManager, proxyManager, storage,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        IllegalStateException startupFailure = new IllegalStateException("proxy start failed");
        doThrow(startupFailure).when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        AtomicReference<DbInstance> persistedAtCleanup = new AtomicReference<>();
        doAnswer(invocation -> {
            PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(file, type);
            reloaded.load();
            persistedAtCleanup.set(reloaded.get("us-east-1::failed-instance").orElse(null));
            return null;
        }).when(proxyManager).stopProxy(any());

        assertSame(startupFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)));
        DbInstance retained = persistedAtCleanup.get();
        assertNotNull(retained);
        assertEquals(DbInstanceStatus.DELETING, retained.getStatus());
        assertNotNull(retained.getDockerVolumeName());
        assertThrows(AwsException.class, () -> service.getDbInstance("failed-instance"));
    }

    @Test
    void failedInitialStandaloneWritesWithoutRecordReleasePort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        String instanceArn = "arn:aws:rds:us-east-1:123456789012:db:failed-instance";
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        IllegalStateException initialFailure = new IllegalStateException("initial write failed before insert");
        IllegalStateException tombstoneFailure = new IllegalStateException("tombstone write failed before insert");
        doThrow(initialFailure).doThrow(tombstoneFailure).doCallRealMethod()
                .when(instances).put(eq("us-east-1::failed-instance"), any());

        assertSame(initialFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)));
        assertTrue(List.of(initialFailure.getSuppressed()).contains(tombstoneFailure));
        assertTrue(instances.get("us-east-1::failed-instance").isEmpty());
        ArgumentCaptor<String> volumeName = ArgumentCaptor.forClass(String.class);
        verify(containerManager).tryStart(eq(instanceArn), eq("failed-instance"), any(), volumeName.capture(),
                any(), any(), any(), any(), any(), any());
        verify(containerManager).stop(ArgumentMatchers.argThat(
                handle -> "cont-id".equals(handle.getContainerId())));
        verify(containerManager).removeVolume(eq(instanceArn), any(), eq(volumeName.getValue()));

        DbInstance retried = service.createDbInstance("another-instance", "postgres", "13",
                "admin", "secret", "app", "db.t3.micro", 20, false, null, null, null);
        assertEquals(7000, retried.getProxyPort());
    }

    @Test
    void failedContainerBeforeInstanceWriteDoesNotReservePortForUnrelatedIoFailure() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        IOException cause = new IOException("container failed before instance write");
        cause.addSuppressed(new IOException("container cleanup also failed"));
        UncheckedIOException startupFailure = new UncheckedIOException(cause);
        UncheckedIOException tombstoneFailure = new UncheckedIOException(
                "Failed to inspect WAL before append", new IOException("WAL path is not a regular file"));
        doThrow(startupFailure).doReturn(new RdsContainerHandle("cont-id", "id", "localhost", 5432))
                .when(containerManager).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        doThrow(tombstoneFailure).doCallRealMethod()
                .when(instances).put(eq("us-east-1::failed-instance"), any());

        assertSame(startupFailure, assertThrows(UncheckedIOException.class, () ->
                service.createDbInstance("failed-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)));
        assertTrue(List.of(startupFailure.getSuppressed()).contains(tombstoneFailure));
        assertTrue(instances.get("us-east-1::failed-instance").isEmpty());
        DbInstance retried = service.createDbInstance("failed-instance", "postgres", "13",
                "admin", "secret", "app", "db.t3.micro", 20, false, null, null, null);
        assertEquals(7000, retried.getProxyPort());
    }

    @Test
    void failedInitialStandaloneWritesKeepPortWhenBackendCleanupFails() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        IllegalStateException initialFailure = new IllegalStateException("initial write failed before insert");
        IllegalStateException tombstoneFailure = new IllegalStateException("tombstone write failed before insert");
        IllegalStateException cleanupFailure = new IllegalStateException("volume removal failed");
        doThrow(initialFailure).doThrow(tombstoneFailure)
                .when(instances).put(eq("us-east-1::failed-instance"), any());
        doThrow(cleanupFailure).when(containerManager).removeVolume(any(), any(), any());

        assertSame(initialFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)));
        assertTrue(List.of(initialFailure.getSuppressed()).contains(tombstoneFailure));
        assertTrue(List.of(initialFailure.getSuppressed()).contains(cleanupFailure));
        assertTrue(instances.get("us-east-1::failed-instance").isEmpty());
        verify(containerManager).stop(ArgumentMatchers.argThat(
                handle -> "cont-id".equals(handle.getContainerId())));
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class, () ->
                service.createDbInstance("another-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)).getErrorCode());
    }

    @Test
    void failedStandalonePortClearWriteKeepsPersistedPort(@TempDir Path tempDir) throws Exception {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        Path file = tempDir.resolve("standalone-port-owner.json");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> instances = spy(new PersistentStorage<>(file, type));
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        IllegalStateException startupFailure = new IllegalStateException("proxy start failed");
        IllegalStateException cleanupFailure = new IllegalStateException("backend cleanup failed");
        IllegalStateException portWriteFailure = new IllegalStateException("port clearing write failed");
        doThrow(startupFailure).doNothing().when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        doThrow(cleanupFailure).when(containerManager).removeVolume(any(), any(), any());
        doCallRealMethod().doCallRealMethod().doThrow(portWriteFailure)
                .when(instances).put(eq("us-east-1::failed-instance"), any());

        assertSame(startupFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)));
        assertTrue(List.of(startupFailure.getSuppressed()).contains(cleanupFailure));
        assertTrue(List.of(startupFailure.getSuppressed()).contains(portWriteFailure));
        PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        DbInstance persisted = reloaded.get("us-east-1::failed-instance").orElseThrow();
        assertEquals(DbInstanceStatus.DELETING, persisted.getStatus());
        assertEquals(7000, persisted.getProxyPort());
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class, () ->
                service.createDbInstance("another-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)).getErrorCode());
        DbInstance retained = service.getDbInstance("failed-instance");
        assertEquals(7000, retained.getProxyPort());
        assertEquals(7000, retained.getEndpoint().port());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedStandaloneRollbackDeleteReusesPortOnlyAfterRecordIsCleared(boolean failBeforeDelete) {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        IllegalStateException startupFailure = new IllegalStateException("proxy start failed");
        IllegalStateException deletionFailure = new IllegalStateException("rollback delete failed");
        doThrow(startupFailure).doNothing().when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        doAnswer(invocation -> {
            if (!failBeforeDelete) {
                invocation.callRealMethod();
            }
            throw deletionFailure;
        }).when(instances).delete("us-east-1::failed-instance");

        assertSame(startupFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-instance", "postgres", "13", "admin", "secret",
                        "app", "db.t3.micro", 20, false, null, null, null)));
        assertTrue(List.of(startupFailure.getSuppressed()).contains(deletionFailure));
        if (failBeforeDelete) {
            DbInstance retained = instances.get("us-east-1::failed-instance").orElseThrow();
            assertEquals(DbInstanceStatus.DELETING, retained.getStatus());
            assertEquals(0, retained.getProxyPort());
        } else {
            assertTrue(instances.get("us-east-1::failed-instance").isEmpty());
        }
        assertEquals(7000, service.createDbInstance("another-instance", "postgres", "13",
                "admin", "secret", "app", "db.t3.micro", 20, false, null, null, null).getProxyPort());
    }

    @Test
    void failedInstanceRollbackKeepsPortOwnedUntilCleanupFinishes() throws Exception {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        IllegalStateException startupFailure = new IllegalStateException("backend startup failed");
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any())).thenThrow(startupFailure).thenReturn(null);
        CountDownLatch cleanupEntered = new CountDownLatch(1);
        CountDownLatch allowCleanup = new CountDownLatch(1);
        AtomicBoolean firstCleanup = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (firstCleanup.compareAndSet(true, false)) {
                cleanupEntered.countDown();
                assertTrue(allowCleanup.await(10, TimeUnit.SECONDS));
            }
            return null;
        }).when(containerManager).stopForDelete(any(), any());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        Future<?> create = executor.submit(() -> assertSame(startupFailure,
                assertThrows(IllegalStateException.class, () -> service.createDbInstance(
                        "failed-instance", "postgres", "13", "admin", "secret", "app",
                        "db.t3.micro", 20, false, null, null, null))));
        try {
            assertTrue(cleanupEntered.await(10, TimeUnit.SECONDS));
            AtomicReference<Thread> deleteThread = new AtomicReference<>();
            Future<?> delete = executor.submit(() -> {
                deleteThread.set(Thread.currentThread());
                try {
                    service.deleteDbInstance("failed-instance");
                } catch (AwsException e) {
                    assertEquals("DBInstanceNotFound", e.getErrorCode());
                }
            });
            awaitBlockedOrDone(deleteThread, delete);
            assertFalse(delete.isDone(), "delete must wait while failed-create rollback owns the instance");
            assertEquals(Thread.State.BLOCKED, deleteThread.get().getState());

            allowCleanup.countDown();
            create.get(10, TimeUnit.SECONDS);
            delete.get(10, TimeUnit.SECONDS);
            DbInstance next = service.createDbInstance("next-instance", "postgres", "13",
                    "admin", "secret", "app", "db.t3.micro", 20, false, null, null,
                    null, null, false, false, null, Map.of(), List.of(), null,
                    "us-east-1", true, DbInstanceSettings.defaults(), null, 7000);
            assertEquals(7000, next.getProxyPort());
            AwsException conflict = assertThrows(AwsException.class, () ->
                    service.createDbInstance("another-instance", "postgres", "13",
                            "admin", "secret", "app", "db.t3.micro", 20, false,
                            null, null, null, null, false, false, null, Map.of(),
                            List.of(), null, "us-east-1", true,
                            DbInstanceSettings.defaults(), null, 7000));
            assertEquals("InvalidParameterValue", conflict.getErrorCode());
        } finally {
            allowCleanup.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void invalidInstancePlacementReleasesRequestedPort() {
        AwsException invalid = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "invalid-placement", "postgres", "13", "admin", "secret123", null,
                "db.t3.micro", 20, false, null, null, null, "not-an-az", false,
                false, null, Map.of(), List.of(), null, "us-east-1", true,
                DbInstanceSettings.defaults(), null, 7005));
        assertEquals("InvalidVPCNetworkStateFault", invalid.getErrorCode());

        DbInstance retried = rdsService.createDbInstance("valid-placement", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro", 20, false, null,
                null, null, null, false, false, null, Map.of(), List.of(), null,
                "us-east-1", true, DbInstanceSettings.defaults(), null, 7005);
        assertEquals(7005, retried.getProxyPort());
    }

    @Test
    void failedInstanceEndpointResolutionReleasesPortBeforeBackendStart() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        IllegalStateException endpointFailure = new IllegalStateException("endpoint unavailable");
        when(rdsConfig.endpointHost()).thenThrow(endpointFailure).thenReturn(Optional.empty());

        assertSame(endpointFailure, assertThrows(IllegalStateException.class, () ->
                rdsService.createDbInstance("failed-endpoint", "postgres", "13", "admin",
                        "secret123", null, "db.t3.micro", 20, false, null, null, null,
                        null, false)));
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("failed-endpoint"));
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());

        DbInstance retried = rdsService.createDbInstance("valid-endpoint", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro", 20, false, null, null,
                null, null, false);
        assertEquals(7000, retried.getProxyPort());
    }

    @Test
    void failedInstanceMetadataInitializationReleasesPortBeforeBackendStart() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        DbInstanceSettings settings = new DbInstanceSettings(null, null, null, null, null, null,
                null, null, null, null, null, Collections.singletonList(null), null, null);

        assertThrows(NullPointerException.class, () -> rdsService.createDbInstance(
                "failed-metadata", "postgres", "13", "admin", "secret123", null,
                "db.t3.micro", 20, false, null, null, null, null, false, false,
                null, Map.of(), List.of(), null, "us-east-1", true, settings, null, 7000));
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("failed-metadata"));
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());

        DbInstance retried = rdsService.createDbInstance("valid-metadata", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro", 20, false, null, null,
                null, null, false);
        assertEquals(7000, retried.getProxyPort());
    }

    @Test
    void failedInstanceSecretWriteRetainsOwnedIdentityForStrictRetry() {
        when(rdsConfig.mock()).thenReturn(true);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        AtomicReference<Secret> written = new AtomicReference<>();
        IllegalStateException writeFailure = new IllegalStateException("secret response lost");
        IllegalStateException deleteFailure = new IllegalStateException("secret delete failed");
        when(secrets.createSecret(any(), any(), isNull(), any(), eq("kms-key-1"),
                any(), eq("rds"), eq("us-east-1"))).thenAnswer(invocation -> {
            Secret secret = new Secret();
            secret.setName(invocation.getArgument(0));
            secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:partial-instance");
            secret.setOwningService("rds");
            secret.setTags(invocation.getArgument(5));
            written.set(secret);
            throw writeFailure;
        });
        when(secrets.describeSecret(anyString(), eq("us-east-1"))).thenAnswer(invocation -> written.get());
        when(secrets.deleteSecret(anyString(), isNull(), eq(true), eq("us-east-1")))
                .thenThrow(deleteFailure).thenThrow(deleteFailure).thenReturn(new Secret());
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);

        assertSame(writeFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-instance", "postgres", "13", "admin", null,
                        "app", "db.t3.micro", 20, false, null, null, null, true, "kms-key-1")));
        DbInstance retained = service.getDbInstance("failed-instance");
        assertEquals(DbInstanceStatus.DELETING, retained.getStatus());
        assertEquals(written.get().getArn(), retained.getMasterUserSecretArn());
        assertTrue(retained.isManagedSecretCleanupRequired());
        assertSame(deleteFailure, assertThrows(IllegalStateException.class,
                () -> service.deleteDbInstance("failed-instance")));
        service.deleteDbInstance("failed-instance");
        assertThrows(AwsException.class, () -> service.getDbInstance("failed-instance"));
        verify(secrets, times(3)).deleteSecret(eq(written.get().getArn()),
                isNull(), eq(true), eq("us-east-1"));
    }

    @Test
    void invalidMasterUsernameDoesNotReserveRequestedPort() {
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.createDbInstance("invalid-user", "postgres", "13",
                        "1invalid", "secret123", null, "db.t3.micro",
                        20, false, null, null, null, null, false,
                        false, null, Map.of(), List.of(), null, "us-east-1",
                        true, DbInstanceSettings.defaults(), null, 7005)).getErrorCode());

        DbInstance retried = rdsService.createDbInstance("valid-user", "postgres", "13",
                "admin", "secret123", null, "db.t3.micro",
                20, false, null, null, null, null, false,
                false, null, Map.of(), List.of(), null, "us-east-1",
                true, DbInstanceSettings.defaults(), null, 7005);
        assertEquals(7005, retried.getProxyPort());
    }

    @Test
    void createDbInstanceRejectsLegacyBareAuroraEngine() {
        // "aurora" (bare) is the retired Aurora MySQL 5.6 identifier; real AWS no
        // longer accepts it for new instances/clusters and rejects it outright
        // rather than silently treating it as aurora-mysql.
        AwsException invalidEngine = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("mydb", "aurora", "13",
                        "admin", "password", "dbname", "db.t3.micro",
                        20, false, null, null, null, null, false));
        assertEquals("InvalidParameterValue", invalidEngine.getErrorCode());
    }

    @Test
    void vpcSecurityGroupsPersistThroughCreateModifyAndCloudFormationsExactSet() {
        securityGroupsIn("vpc-default", "sg-created", "sg-updated-a", "sg-updated-b");
        DbInstance instance = createInstanceWithGroups(null, List.of("sg-created"));

        assertEquals(List.of("sg-created"), instance.getVpcSecurityGroupIds());

        DbInstance modified = rdsService.modifyDbInstance("mydb", null, null, null,
                List.of("sg-updated-a", "sg-updated-b"));

        assertEquals(List.of("sg-updated-a", "sg-updated-b"), modified.getVpcSecurityGroupIds());
        assertEquals(List.of("sg-updated-a", "sg-updated-b"), rdsService.getDbInstance("mydb").getVpcSecurityGroupIds());

        // ModifyDBInstance cannot leave an instance without groups; CloudFormation's rollback can.
        assertEquals(List.of(), rdsService.setDbInstanceVpcSecurityGroups("us-east-1", "mydb", List.of())
                .getVpcSecurityGroupIds());
        assertEquals(List.of(), rdsService.getDbInstance("mydb").getVpcSecurityGroupIds());

        vpcDefaultGroup("vpc-default", "sg-default");
        assertEquals(List.of("sg-default"), rdsService.defaultVpcSecurityGroupIds("us-east-1", "mydb", null));
    }

    @Test
    void createDbInstanceRefusesGroupsThatDoNotExistAndKeepsNothing() {
        anotherVpc();

        AwsException refused = assertThrows(AwsException.class,
                () -> createInstanceWithGroups(null, List.of("sg-first", "sg-missing", "sg-gone")));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Invalid security group , groupId= sg-missing, sg-gone, groupName=.", refused.getMessage());
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("mydb"));
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(7000, createInstanceWithGroups(null, List.of("sg-first")).getEndpoint().port(),
                "the refused create gave its proxy port back");
    }

    @Test
    void createDbInstanceRefusesAGroupOutsideTheVpcOfItsSubnetGroup() {
        anotherVpc();

        AwsException refused = assertThrows(AwsException.class,
                () -> createInstanceWithGroups("app-subnets", List.of("sg-app", "sg-first")));

        assertEquals("InvalidParameterCombination", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("The DB instance and EC2 security group are in different VPCs. The DB instance is in vpc-app"
                + " and the EC2 security group is in vpc-default", refused.getMessage());
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("mydb"));
    }

    @Test
    void modifyDbInstanceRefusesAMissingGroupOrOneOfAnotherVpcAndKeepsTheGroups() {
        instanceBesideAnotherVpc();

        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.modifyDbInstance("mydb", null, null, null, List.of("sg-missing"))).getErrorCode());
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.modifyDbInstance("mydb", null, null, null, List.of("sg-app"))).getErrorCode());

        assertEquals(List.of("sg-first"), rdsService.getDbInstance("mydb").getVpcSecurityGroupIds());
    }

    @Test
    void modifyDbInstanceChecksTheGroupsAgainstTheVpcOfANewSubnetGroup() {
        instanceBesideAnotherVpc();

        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.modifyDbInstance("mydb", null, null, "app-subnets", List.of("sg-first"))).getErrorCode());
        assertEquals("default", rdsService.getDbInstance("mydb").getDbSubnetGroupName());

        rdsService.modifyDbInstance("mydb", null, null, "app-subnets", List.of("sg-app"));
        assertEquals("vpc-app", rdsService.getDbInstance("mydb").getVpcId());
        // The instance is in vpc-app now, so a later change of the groups alone is checked against it.
        assertEquals(List.of("sg-app-second"), rdsService.modifyDbInstance("mydb", null, null, null,
                List.of("sg-app-second")).getVpcSecurityGroupIds());
    }

    @Test
    void cloudFormationsGroupChangeIsCheckedLikeModifyDbInstance() {
        instanceBesideAnotherVpc();

        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.setDbInstanceVpcSecurityGroups("us-east-1", "mydb", List.of("sg-missing")))
                .getErrorCode());
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.setDbInstanceVpcSecurityGroups("us-east-1", "mydb", List.of("sg-app")))
                .getErrorCode());

        assertEquals(List.of("sg-first"), rdsService.getDbInstance("mydb").getVpcSecurityGroupIds());
    }

    @Test
    void cloudFormationChecksAndDefaultsTheGroupsForTheVpcItsUpdateLeavesTheInstanceIn() {
        instanceBesideAnotherVpc();

        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.requireVpcSecurityGroupsFit("us-east-1", "mydb", "app-subnets", List.of("sg-first")))
                .getErrorCode());
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.requireVpcSecurityGroupsFit("us-east-1", "mydb", null, List.of("sg-app")))
                .getErrorCode());
        rdsService.requireVpcSecurityGroupsFit("us-east-1", "mydb", "app-subnets", List.of("sg-app"));
        assertEquals(List.of("sg-app-default"),
                rdsService.defaultVpcSecurityGroupIds("us-east-1", "mydb", "app-subnets"));

        assertEquals("default", rdsService.getDbInstance("mydb").getDbSubnetGroupName(), "neither moves the instance");
    }

    @Test
    void aStandaloneInstanceThatNamesNoGroupsGetsItsVpcsDefaultGroupAndAClusterMemberIsOnlyShownOnIt() {
        // A cluster member's groups are its cluster's, which Floci does not keep.
        vpcDefaultGroup("vpc-default", "sg-default");
        rdsService.createDbCluster("groups-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        assertEquals(List.of("sg-default"), createInstanceWithGroups(null, List.of()).getVpcSecurityGroupIds());
        DbInstance member = createMember(rdsService, "member", "db.r5.large", "groups-cluster");
        assertEquals(List.of(), member.getVpcSecurityGroupIds());
        assertEquals(List.of("sg-default"), rdsService.defaultVpcSecurityGroupIds(member));
    }

    @Test
    void anInstanceStoredWithoutGroupsIsOnItsVpcsDefaultGroupWhileThatVpcIsThere() {
        vpcDefaultGroup("vpc-default", "sg-default");
        when(ec2Service.defaultSecurityGroupOf("us-east-1", "vpc-gone"))
                .thenThrow(new AwsException("InvalidVpcID.NotFound", "The vpc ID 'vpc-gone' does not exist", 400));
        DbInstance stored = persistedInstance("stored", "000000000000", "password", 5432);

        assertEquals(List.of(), rdsService.defaultVpcSecurityGroupIds(stored), "no VPC recorded");
        stored.setVpcId("vpc-default");
        assertEquals(List.of("sg-default"), rdsService.defaultVpcSecurityGroupIds(stored));
        stored.setVpcId("vpc-gone");
        assertEquals(List.of(), rdsService.defaultVpcSecurityGroupIds(stored));
    }

    @Test
    void aReplicaInAnotherVpcGetsThatVpcsDefaultGroupAndOneInTheSourcesVpcItsGroups() {
        instanceBesideAnotherVpc();
        String source = "arn:aws:rds:us-east-1:123456789012:db:mydb";

        assertEquals(List.of("sg-app-default"), rdsService.createDbInstanceReadReplica(
                replicaRequest("app-replica", source, "app-subnets"), null).getVpcSecurityGroupIds());
        assertEquals(List.of("sg-first"), rdsService.createDbInstanceReadReplica(
                replicaRequest("default-replica", source, "default"), null).getVpcSecurityGroupIds());
    }

    @Test
    void aMoveToAnotherVpcWithoutGroupsPutsTheInstanceOnThatVpcsDefaultGroup() {
        instanceBesideAnotherVpc();

        assertEquals(List.of("sg-app-default"), rdsService.modifyDbInstance("mydb", null, null, "app-subnets", null)
                .getVpcSecurityGroupIds());

        // A subnet group of the VPC the instance is already in keeps its groups.
        rdsService.modifyDbInstance("mydb", null, null, null, List.of("sg-app"));
        assertEquals(List.of("sg-app"), rdsService.modifyDbInstance("mydb", null, null, "app-subnets", null)
                .getVpcSecurityGroupIds());
    }

    @Test
    void clusterCreatedWithNoGroupsGetsTheVpcDefaultAndModifyOnlyStoresWhatItNames() {
        SecurityGroup defaultGroup = new SecurityGroup();
        defaultGroup.setGroupId("sg-default");
        when(ec2Service.defaultSecurityGroupOf(eq("us-east-1"), any())).thenReturn(Optional.of(defaultGroup));
        DbCluster created = rdsService.createDbCluster("sg-cluster", "aurora-postgresql", null,
                "admin", "password", "dbname", false, null);
        assertEquals(List.of("sg-default"), created.getVpcSecurityGroupIds());

        // an unrelated Modify leaves a null-groups request alone
        assertEquals(List.of("sg-default"), rdsService.setDbClusterRequestSettings(
                "sg-cluster", "us-east-1", null, null, null).getVpcSecurityGroupIds());
        rdsService.setDbClusterRequestSettings("sg-cluster", "us-east-1", List.of(), null, null);
        assertEquals(List.of(), rdsService.getDbCluster("sg-cluster").getVpcSecurityGroupIds());
        // ... and does not re-assign the default to a cluster stored with no groups
        rdsService.setDbClusterRequestSettings("sg-cluster", "us-east-1", null, null, null);
        assertEquals(List.of(), rdsService.getDbCluster("sg-cluster").getVpcSecurityGroupIds());
    }

    @Test
    void restoredAndGlobalMemberClustersGetTheVpcDefaultGroup() {
        SecurityGroup defaultGroup = new SecurityGroup();
        defaultGroup.setGroupId("sg-default");
        when(ec2Service.defaultSecurityGroupOf(eq("us-east-1"), any())).thenReturn(Optional.of(defaultGroup));

        clusterSnapshotOfNewCluster("csnap");
        assertEquals(List.of("sg-default"), rdsService.restoreDbClusterFromSnapshot("restored-sg", "csnap",
                "aurora-postgresql", null, null, null, null, null, null, null, null, false, null, "us-east-1")
                .getVpcSecurityGroupIds());

        rdsService.createGlobalCluster("sg-global", null, "aurora-postgresql", "16.3",
                "dbname", false, false, Map.of(), "us-east-1");
        assertEquals(List.of("sg-default"), rdsService.createDbClusterInGlobalCluster("sg-global", "global-member",
                "aurora-postgresql", null, "admin", "password", "dbname", false, null, null, null, false,
                "us-east-1", null, null, null, false, null, null, false).getVpcSecurityGroupIds());
    }

    @Test
    void createAndModifyDbInstancePersistPubliclyAccessible() {
        DbInstance instance = rdsService.createDbInstance("pubdb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), true);

        assertTrue(instance.isPubliclyAccessible());
        assertTrue(rdsService.getDbInstance("pubdb").isPubliclyAccessible());

        DbInstance modified = rdsService.modifyDbInstance("pubdb", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), false);

        assertFalse(modified.isPubliclyAccessible());
        assertFalse(rdsService.getDbInstance("pubdb").isPubliclyAccessible());
    }

    @Test
    void createAndModifyDbInstancePersistDeletionProtection() {
        DbInstance instance = rdsService.createDbInstance("prot-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, null, true);

        assertTrue(instance.isDeletionProtection());
        assertTrue(rdsService.getDbInstance("prot-db").isDeletionProtection());

        DbInstance untouched = rdsService.modifyDbInstance("prot-db", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                DbInstanceScalingChanges.unchanged(), null);

        assertTrue(untouched.isDeletionProtection());
        assertTrue(rdsService.getDbInstance("prot-db").isDeletionProtection());

        DbInstance modified = rdsService.modifyDbInstance("prot-db", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                DbInstanceScalingChanges.unchanged(), false);

        assertFalse(modified.isDeletionProtection());
        assertFalse(rdsService.getDbInstance("prot-db").isDeletionProtection());

        DbInstance reEnabled = rdsService.modifyDbInstance("prot-db", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                DbInstanceScalingChanges.unchanged(), true);

        assertTrue(reEnabled.isDeletionProtection());
        assertTrue(rdsService.getDbInstance("prot-db").isDeletionProtection());

        DbInstance defaultInstance = rdsService.createDbInstance("unprot-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());

        assertFalse(defaultInstance.isDeletionProtection());
        assertFalse(rdsService.getDbInstance("unprot-db").isDeletionProtection());
    }

    @Test
    void deleteDbInstanceRefusesProtectedInstance() {
        rdsService.createDbInstance("protected-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, null, true);

        AwsException error = assertThrows(AwsException.class,
                () -> rdsService.deleteDbInstance("protected-db"));
        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals("Cannot delete protected DB Instance, please disable deletion protection and try again.", error.getMessage());
        assertEquals(400, error.getHttpStatus());

        assertNotNull(rdsService.getDbInstance("protected-db"));

        rdsService.modifyDbInstance("protected-db", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                DbInstanceScalingChanges.unchanged(), false);

        rdsService.deleteDbInstance("protected-db");
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("protected-db"));
    }

    @Test
    void advertiseRequestedPortReportsRequestedInstancePortAndKeepsProxyInRange() {
        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);

        DbInstance instance = createInstanceWithPort("advertised", 5432);

        assertEquals(5432, instance.getEndpoint().port());
        assertTrue(instance.getProxyPort() >= 7000 && instance.getProxyPort() <= 7099);
        assertEquals(5432, rdsService.getDbInstance("advertised").getEndpoint().port());
    }

    @Test
    void advertiseRequestedPortReportsRequestedClusterPort() {
        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);

        rdsService.createDbCluster("advertised-cluster", "aurora-mysql", "8.0", "admin", "password",
                "dbname", false, null, null, null, false, null, null, null, null, false, null,
                null, false, 3306);

        DbCluster cluster = rdsService.getDbCluster("advertised-cluster");
        assertEquals(3306, cluster.getEndpoint().port());
        assertEquals(3306, cluster.getReaderEndpoint().port());
        assertTrue(cluster.getProxyPort() >= 7000 && cluster.getProxyPort() <= 7099);
    }

    @Test
    void requestedPortOutsideProxyRangeIsReportedAsProxyPortWhenFlagOff() {
        DbInstance instance = createInstanceWithPort("not-advertised", 5432);

        assertEquals(instance.getProxyPort(), instance.getEndpoint().port());
    }

    /** Each restore branch rebuilds the endpoint, so each one needs its own run. */
    @ParameterizedTest
    @CsvSource({"false,AVAILABLE", "true,AVAILABLE", "false,STOPPED"})
    void advertisedRequestedPortSurvivesRestartThroughJsonStorage(
            boolean mock, DbInstanceStatus status, @TempDir Path tempDir) {
        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);
        when(rdsConfig.mock()).thenReturn(mock);
        Path instanceFile = tempDir.resolve("instances.json");
        Path clusterFile = tempDir.resolve("clusters.json");
        PersistentStorage<String, DbInstance> instances =
                new PersistentStorage<>(instanceFile, new TypeReference<Map<String, DbInstance>>() {});
        PersistentStorage<String, DbCluster> clusters =
                new PersistentStorage<>(clusterFile, new TypeReference<Map<String, DbCluster>>() {});
        RdsService first = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        first.createDbInstance("restart-instance", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
        first.createDbCluster("restart-cluster", "aurora-mysql", "8.0", "admin", "password",
                "dbname", false, null, null, null, false, null, null, null, null, false, null,
                null, false, 3306);
        DbInstance instance = first.getDbInstance("restart-instance");
        DbCluster cluster = first.getDbCluster("restart-cluster");
        instance.setStatus(status);
        cluster.setStatus(status);
        if (status == DbInstanceStatus.STOPPED) {
            // A stopped record only has its endpoint rebuilt when its port is no longer claimable,
            // as with a record that has no port.
            instance.setProxyPort(0);
            cluster.setProxyPort(0);
        }
        instances.put("us-east-1::restart-instance", instance);
        clusters.put("us-east-1::restart-cluster", cluster);

        // Fresh storage objects read back from disk, so only what the JSON carries survives.
        PersistentStorage<String, DbInstance> reloadedInstances =
                new PersistentStorage<>(instanceFile, new TypeReference<Map<String, DbInstance>>() {});
        reloadedInstances.load();
        PersistentStorage<String, DbCluster> reloadedClusters =
                new PersistentStorage<>(clusterFile, new TypeReference<Map<String, DbCluster>>() {});
        reloadedClusters.load();
        assertEquals(5432, reloadedInstances.get("us-east-1::restart-instance").orElseThrow().getRequestedPort());
        RdsService restarted = newService(containerManager, proxyManager, reloadedInstances,
                reloadedClusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();

        assertEquals(5432, restarted.getDbInstance("restart-instance").getEndpoint().port());
        assertEquals(3306, restarted.getDbCluster("restart-cluster").getEndpoint().port());
        assertEquals(3306, restarted.getDbCluster("restart-cluster").getReaderEndpoint().port());
    }

    @Test
    void managedSecretCarriesTheConnectablePortNotTheAdvertisedOne() {
        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        when(secretsManager.createSecret(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new Secret());
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);

        DbInstance instance = service.createDbInstance("secret-instance", "postgres", "13", "admin",
                null, "dbname", "db.t3.micro", 20, false, null, null, null, null, false, true, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
        DbCluster cluster = service.createDbCluster("secret-cluster", "aurora-mysql", "8.0", "admin",
                null, "dbname", false, null, null, null, false, null, null, null, null, true, null,
                null, false, 3306);

        ArgumentCaptor<String> secretString = ArgumentCaptor.forClass(String.class);
        verify(secretsManager, times(2)).createSecret(any(), secretString.capture(), any(), any(),
                any(), any(), any(), any());
        assertEquals(5432, instance.getEndpoint().port());
        assertEquals(3306, cluster.getEndpoint().port());
        assertTrue(secretString.getAllValues().get(0).contains("\"port\":" + instance.getProxyPort()));
        assertTrue(secretString.getAllValues().get(1).contains("\"port\":" + cluster.getProxyPort()));
    }

    @Test
    void clusterMemberReportsTheClusterRequestedPort() {
        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);
        rdsService.createDbCluster("member-cluster", "aurora-mysql", "8.0", "admin", "password",
                "dbname", false, null, null, null, false, null, null, null, null, false, null,
                null, false, 3306);

        DbInstance member = rdsService.createDbInstance("member", "aurora-mysql", "8.0", null, null,
                "dbname", "db.r5.large", 20, false, null, null, "member-cluster", null, false, false,
                null, Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, null);

        assertEquals(3306, member.getEndpoint().port());
    }

    @Test
    void theAdvertisedPortFollowsTheEndpointThroughABlueGreenSwitchoverAndARestart(@TempDir Path tempDir) {
        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);
        when(rdsConfig.mock()).thenReturn(true);
        Path instanceFile = tempDir.resolve("instances.json");
        PersistentStorage<String, DbInstance> instances =
                new PersistentStorage<>(instanceFile, new TypeReference<Map<String, DbInstance>>() {});
        RdsService service = newService(containerManager, proxyManager, instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbInstance blue = service.createDbInstance("bg-blue", "postgres", "16.3", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 1, null, null, null), null, 5432);
        BlueGreenDeployment deployment = service.createBlueGreenDeployment(
                new RdsService.BlueGreenDeploymentRequest("bg", blue.getDbInstanceArn(), "17.4", null, null, null,
                        null, null, Map.of()), "us-east-1");

        service.switchoverBlueGreenDeployment(deployment.getBlueGreenDeploymentIdentifier(), null, "us-east-1");
        assertEquals(5432, service.getDbInstance("bg-blue").getEndpoint().port());

        PersistentStorage<String, DbInstance> reloaded =
                new PersistentStorage<>(instanceFile, new TypeReference<Map<String, DbInstance>>() {});
        reloaded.load();
        RdsService restarted = newService(containerManager, proxyManager, reloaded, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();

        DbInstance production = restarted.getDbInstance("bg-blue");
        assertEquals("17.4", production.getEngineVersion());
        assertEquals(5432, production.getEndpoint().port(), "the upgraded instance keeps the blue Port");
        DbInstance retired = restarted.getDbInstance("bg-blue-old1");
        assertEquals(retired.getProxyPort(), retired.getEndpoint().port(),
                "the old blue keeps the endpoint green had, which asked for no Port");
    }

    @Test
    void theConnectablePortIsTheProxysOnlyWhileTheEndpointAdvertisesTheRequestedPort() {
        DbInstance plain = createInstanceWithPort("plain", 5432);
        assertEquals(plain.getEndpoint().port(), rdsService.connectablePort(plain));

        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);
        DbInstance advertising = createInstanceWithPort("advertising", 5432);
        DbCluster cluster = rdsService.createDbCluster("advertising-cluster", "aurora-mysql", "8.0", "admin",
                "password", "dbname", false, null, null, null, false, null, null, null, null, false, null,
                null, false, 3306);

        assertEquals(5432, advertising.getEndpoint().port());
        assertEquals(advertising.getProxyPort(), rdsService.connectablePort(advertising));
        assertEquals(3306, cluster.getEndpoint().port());
        assertEquals(cluster.getProxyPort(), rdsService.connectablePort(cluster));
    }

    /** A stopped record keeps its proxy port across a restart, and must still follow a changed setting. */
    @ParameterizedTest
    @CsvSource({"true,false", "false,true"})
    void aStoppedDatabaseFollowsTheSettingAcrossARestart(boolean before, boolean after, @TempDir Path tempDir) {
        when(rdsConfig.advertiseRequestedPort()).thenReturn(before);
        Path instanceFile = tempDir.resolve("instances.json");
        Path clusterFile = tempDir.resolve("clusters.json");
        PersistentStorage<String, DbInstance> instances =
                new PersistentStorage<>(instanceFile, new TypeReference<Map<String, DbInstance>>() {});
        PersistentStorage<String, DbCluster> clusters =
                new PersistentStorage<>(clusterFile, new TypeReference<Map<String, DbCluster>>() {});
        RdsService first = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbInstance instance = first.createDbInstance("stopped-instance", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, 5432);
        DbCluster cluster = first.createDbCluster("stopped-cluster", "aurora-mysql", "8.0", "admin", "password",
                "dbname", false, null, null, null, false, null, null, null, null, false, null,
                null, false, 3306);
        instance.setStatus(DbInstanceStatus.STOPPED);
        cluster.setStatus(DbInstanceStatus.STOPPED);
        instances.put("us-east-1::stopped-instance", instance);
        clusters.put("us-east-1::stopped-cluster", cluster);
        int instanceProxyPort = instance.getProxyPort();
        int clusterProxyPort = cluster.getProxyPort();

        when(rdsConfig.advertiseRequestedPort()).thenReturn(after);
        PersistentStorage<String, DbInstance> reloadedInstances =
                new PersistentStorage<>(instanceFile, new TypeReference<Map<String, DbInstance>>() {});
        reloadedInstances.load();
        PersistentStorage<String, DbCluster> reloadedClusters =
                new PersistentStorage<>(clusterFile, new TypeReference<Map<String, DbCluster>>() {});
        reloadedClusters.load();
        RdsService restarted = newService(containerManager, proxyManager, reloadedInstances, reloadedClusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();

        DbInstance stoppedInstance = restarted.getDbInstance("stopped-instance");
        DbCluster stoppedCluster = restarted.getDbCluster("stopped-cluster");
        assertEquals(instanceProxyPort, stoppedInstance.getProxyPort(), "the proxy port was reclaimed unchanged");
        assertEquals(after ? 5432 : instanceProxyPort, stoppedInstance.getEndpoint().port());
        assertEquals(after ? 3306 : clusterProxyPort, stoppedCluster.getEndpoint().port());
        assertEquals(after ? 3306 : clusterProxyPort, stoppedCluster.getReaderEndpoint().port());
    }

    private DbInstance createInstanceWithPort(String id, int port) {
        return rdsService.createDbInstance(id, "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, port);
    }

    @Test
    void failedInstanceStorageDeleteRetainsRecordAndPortForRetry() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbInstance("old-instance", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        IllegalStateException failure = new IllegalStateException("delete wrote then failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw failure;
        }).doCallRealMethod().when(instances).delete("us-east-1::old-instance");

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.deleteDbInstance("old-instance")));
        assertEquals(DbInstanceStatus.DELETING, service.getDbInstance("old-instance").getStatus());
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class,
                () -> service.createDbInstance("new-instance", "postgres", "13", "admin", "password",
                        "dbname", "db.t3.micro", 20, false, null, null, null, null, false)).getErrorCode());

        RdsService restarted = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class,
                () -> restarted.createDbInstance("new-instance", "postgres", "13", "admin", "password",
                        "dbname", "db.t3.micro", 20, false, null, null, null, null, false)).getErrorCode());

        restarted.deleteDbInstance("old-instance");
        assertEquals(7000, restarted.createDbInstance("new-instance", "postgres", "13", "admin",
                "password", "dbname", "db.t3.micro", 20, false, null, null, null, null, false)
                .getProxyPort());
    }

    @Test
    void retainedInstanceBackupDeleteRetryReusesSavedDump() {
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbInstance("retry-backup", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot("cont-id", "admin"))
                .thenReturn("saved-dump").thenThrow(new IllegalStateException("container is gone"));
        IllegalStateException failure = new IllegalStateException("delete wrote then failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw failure;
        }).doCallRealMethod().when(instances).delete("us-east-1::retry-backup");

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.deleteDbInstance("retry-backup", "us-east-1", false)));
        assertEquals(DbInstanceStatus.DELETING, service.getDbInstance("retry-backup").getStatus());
        assertDoesNotThrow(() -> service.deleteDbInstance("retry-backup", "us-east-1", false));
        verify(containerManager).createPostgresSnapshot("cont-id", "admin");
        assertTrue(service.describeDbInstanceAutomatedBackups("us-east-1", null, "retry-backup", null,
                List.of(), List.of(), List.of(), null, null).backups().getFirst().isDataSaved());
    }

    @Test
    void failedClusterStorageDeleteRetainsRecordAndPortForRetry() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        InMemoryStorage<String, DbCluster> clusters = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), clusters, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("old-cluster", "postgres", "17.5", "admin", "password",
                "dbname", false, null, null, null, false);
        IllegalStateException failure = new IllegalStateException("delete wrote then failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw failure;
        }).doCallRealMethod().when(clusters).delete("us-east-1::old-cluster");

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.deleteDbCluster("old-cluster")));
        assertEquals(DbInstanceStatus.DELETING, service.getDbCluster("old-cluster").getStatus());
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class,
                () -> service.createDbCluster("new-cluster", "postgres", "17.5", "admin", "password",
                        "dbname", false, null, null, null, false)).getErrorCode());

        RdsService restarted = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), clusters, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class,
                () -> restarted.createDbCluster("new-cluster", "postgres", "17.5", "admin", "password",
                        "dbname", false, null, null, null, false)).getErrorCode());

        restarted.deleteDbCluster("old-cluster");
        assertEquals(7000, restarted.createDbCluster("new-cluster", "postgres", "17.5", "admin",
                "password", "dbname", false, null, null, null, false).getProxyPort());
    }

    @Test
    void retainedClusterBackupDeleteRetryReusesSavedDump() {
        InMemoryStorage<String, DbCluster> clusters = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), clusters, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("retry-backup", "postgres", "17.5", "admin", "password",
                "dbname", false, null, null, null, false);
        when(containerManager.createPostgresSnapshot("cont-id", "admin"))
                .thenReturn("saved-dump").thenThrow(new IllegalStateException("container is gone"));
        IllegalStateException failure = new IllegalStateException("delete wrote then failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw failure;
        }).doCallRealMethod().when(clusters).delete("us-east-1::retry-backup");

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.deleteDbCluster("retry-backup", "us-east-1", false)));
        assertEquals(DbInstanceStatus.DELETING, service.getDbCluster("retry-backup").getStatus());
        assertDoesNotThrow(() -> service.deleteDbCluster("retry-backup", "us-east-1", false));
        verify(containerManager).createPostgresSnapshot("cont-id", "admin");
        assertTrue(service.describeDbClusterAutomatedBackups("us-east-1", null, "retry-backup",
                List.of(), List.of(), List.of(), null, null).backups().getFirst().isDataSaved());
    }

    @Test
    void failedClusterMemberPublicationRestoresMembershipAndPort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7002);
        InMemoryStorage<String, DbCluster> clusters = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        RdsService service = newService(containerManager, proxyManager, instances,
                clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        service.createDbInstance("writer-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        List<String> originalMembers = List.copyOf(cluster.getDbClusterMembers());
        String originalWriter = cluster.getClusterWriterIdentifier();
        clearInvocations(containerManager, proxyManager);

        IllegalStateException failure = new IllegalStateException("member publication wrote then failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw failure;
        }).doCallRealMethod().when(clusters).put(eq("us-east-1::member-cluster"), any());

        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        assertTrue(instances.get("us-east-1::failed-member").isEmpty());
        assertEquals(originalMembers, cluster.getDbClusterMembers());
        assertEquals(originalWriter, cluster.getClusterWriterIdentifier());
        assertEquals(originalMembers, service.getDbCluster("member-cluster").getDbClusterMembers());
        verify(proxyManager).stopProxy(
                "rds-resource:arn:aws:rds:us-east-1:123456789012:db:failed-member");
        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).stopByRuntimeId(any());
        verify(containerManager, never()).removeVolume(any(), any(), any());

        DbInstance retried = service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        assertEquals(7002, retried.getProxyPort());
        assertEquals(List.of("writer-member", "failed-member"), cluster.getDbClusterMembers());
        assertEquals(originalWriter, cluster.getClusterWriterIdentifier());
    }

    @Test
    void failedFinalClusterMemberWriteRestoresMembership() {
        InMemoryStorage<String, DbCluster> clusters = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException failure = new IllegalStateException("final member write failed");
        doCallRealMethod().doAnswer(invocation -> {
            invocation.callRealMethod();
            throw failure;
        }).doCallRealMethod().when(instances).put(eq("us-east-1::failed-member"), any());

        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        assertTrue(instances.get("us-east-1::failed-member").isEmpty());
        assertTrue(cluster.getDbClusterMembers().isEmpty());
        assertNull(cluster.getClusterWriterIdentifier());
        verify(proxyManager).stopProxy(
                "rds-resource:arn:aws:rds:us-east-1:123456789012:db:failed-member");
    }

    @Test
    void failedClusterMemberWritePersistsTombstoneBeforeStoppingProxy(@TempDir Path tempDir) throws Exception {
        Path instanceFile = tempDir.resolve("member-instance.json");
        TypeReference<Map<String, DbInstance>> instanceType = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> instances = spy(new PersistentStorage<>(instanceFile, instanceType));
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException failure = new IllegalStateException("final member write failed");
        doCallRealMethod().doAnswer(invocation -> {
            invocation.callRealMethod();
            throw failure;
        }).doCallRealMethod().when(instances).put(eq("us-east-1::failed-member"), any());
        List<DbInstanceStatus> statusesAtProxyStop = new ArrayList<>();
        String relayKey = "rds-resource:arn:aws:rds:us-east-1:123456789012:db:failed-member";
        doAnswer(invocation -> {
            PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(instanceFile, instanceType);
            reloaded.load();
            statusesAtProxyStop.add(reloaded.get("us-east-1::failed-member").orElseThrow().getStatus());
            return null;
        }).when(proxyManager).stopProxy(relayKey);

        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        assertEquals(List.of(DbInstanceStatus.DELETING), statusesAtProxyStop);
        verify(proxyManager).stopProxy(relayKey);
        assertThrows(AwsException.class, () -> service.getDbInstance("failed-member"));
    }

    @Test
    void failedClusterMemberTombstoneWriteKeepsRelayAndPort(@TempDir Path tempDir) throws Exception {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        Path instanceFile = tempDir.resolve("member-instance.json");
        TypeReference<Map<String, DbInstance>> instanceType = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> instances = spy(new PersistentStorage<>(instanceFile, instanceType));
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException startupFailure = new IllegalStateException("member proxy start failed");
        IllegalStateException writeFailure = new IllegalStateException("tombstone write failed");
        doCallRealMethod().doThrow(writeFailure)
                .when(instances).put(eq("us-east-1::failed-member"), any());
        doThrow(startupFailure).when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());

        assertSame(startupFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        assertTrue(List.of(startupFailure.getSuppressed()).contains(writeFailure));
        PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(instanceFile, instanceType);
        reloaded.load();
        assertEquals(DbInstanceStatus.CREATING,
                reloaded.get("us-east-1::failed-member").orElseThrow().getStatus());
        verify(proxyManager, never()).stopProxy(
                "rds-resource:arn:aws:rds:us-east-1:123456789012:db:failed-member");
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class, () ->
                service.createDbInstance("other-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")).getErrorCode());
    }

    @Test
    void failedInitialClusterMemberWriteWithoutRecordReleasesPort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException initialFailure = new IllegalStateException("initial write failed before insert");
        IllegalStateException tombstoneFailure = new IllegalStateException("tombstone write failed before insert");
        doThrow(initialFailure).doThrow(tombstoneFailure).doCallRealMethod()
                .when(instances).put(eq("us-east-1::failed-member"), any());

        assertSame(initialFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        assertTrue(List.of(initialFailure.getSuppressed()).contains(tombstoneFailure));
        assertTrue(instances.get("us-east-1::failed-member").isEmpty());
        assertTrue(cluster.getDbClusterMembers().isEmpty());

        DbInstance retried = service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        assertEquals(7001, retried.getProxyPort());
    }

    @Test
    void failedBufferedWalRollbackKeepsRecoveredMemberPort(@TempDir Path tempDir) throws Exception {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        Path snapshot = tempDir.resolve("member-instances.json");
        Path log = tempDir.resolve("member-instances.wal");
        Path retainedLog = tempDir.resolve("retained-member-instances.wal");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        WalStorage<String, DbInstance> wal = new WalStorage<>(snapshot, log, type, Long.MAX_VALUE, WalDialect.AWS_CBOR);
        wal.load();
        try {
            AccountAwareStorageBackend<DbInstance> instances =
                    new AccountAwareStorageBackend<>(wal, null, "123456789012");
            RdsService service = newService(containerManager, proxyManager, instances,
                    new InMemoryStorage<>(), new InMemoryStorage<>(),
                    new InMemoryStorage<>(), new InMemoryStorage<>());
            service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                    "admin", "password", "dbname", false, null);

            Field writerField = WalStorage.class.getDeclaredField("walWriter");
            writerField.setAccessible(true);
            ((DataOutputStream) writerField.get(wal)).close();
            OutputStream append = Files.newOutputStream(log, StandardOpenOption.APPEND);
            writerField.set(wal, new DataOutputStream(append) {
                @Override
                public void flush() throws IOException {
                    append.flush();
                    append.close();
                    Files.move(log, retainedLog);
                    Files.createDirectory(log);
                    throw new IOException("flush failed after complete WAL append");
                }

                @Override
                public void close() throws IOException {
                    append.close();
                }
            });

            UncheckedIOException failure = assertThrows(UncheckedIOException.class, () ->
                    service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                            null, null, "dbname", "db.serverless", 0, false,
                            null, null, "member-cluster"));
            assertEquals(1, failure.getCause().getSuppressed().length);
            assertTrue(instances.getForAccount("123456789012", "us-east-1::failed-member").isEmpty());
            assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class, () ->
                    service.createDbInstance("other-member", "aurora-postgresql", "16.3",
                            null, null, "dbname", "db.serverless", 0, false,
                            null, null, "member-cluster")).getErrorCode());

            Files.delete(log);
            Files.move(retainedLog, log);
            WalStorage<String, DbInstance> reloaded = new WalStorage<>(snapshot, log, type, Long.MAX_VALUE, WalDialect.AWS_CBOR);
            reloaded.load();
            try {
                DbInstance recovered = reloaded.get("123456789012/us-east-1::failed-member").orElseThrow();
                assertEquals(7001, recovered.getProxyPort());
                assertEquals(DbInstanceStatus.CREATING, recovered.getStatus());
            } finally {
                reloaded.shutdown();
            }
        } finally {
            wal.shutdown();
        }
    }

    @Test
    void failedPreAppendWalInspectionWithoutRecordReleasesMemberPort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        UncheckedIOException initialFailure = new UncheckedIOException(
                "Failed to inspect WAL before append", new IOException("WAL path is not a regular file"));
        UncheckedIOException tombstoneFailure = new UncheckedIOException(
                "Failed to inspect WAL before append", new IOException("WAL path is not a regular file"));
        doThrow(initialFailure).doThrow(tombstoneFailure).doCallRealMethod()
                .when(instances).put(eq("us-east-1::failed-member"), any());

        assertSame(initialFailure, assertThrows(UncheckedIOException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        assertTrue(List.of(initialFailure.getSuppressed()).contains(tombstoneFailure));
        assertTrue(instances.get("us-east-1::failed-member").isEmpty());
        DbInstance retried = service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        assertEquals(7001, retried.getProxyPort());
    }

    @Test
    void unrelatedStorageWriteFailureDoesNotBlockMemberRollback(@TempDir Path tempDir) throws Exception {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        Path file = tempDir.resolve("member-instances.json");
        Path blockedTempFile = tempDir.resolve("member-instances.json.tmp");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> instances = spy(new PersistentStorage<>(file, type));
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException initialFailure = new IllegalStateException("initial member write failed");
        CountDownLatch tombstoneWritten = new CountDownLatch(1);
        CountDownLatch resumeRollback = new CountDownLatch(1);
        doThrow(initialFailure).doAnswer(invocation -> {
            invocation.callRealMethod();
            tombstoneWritten.countDown();
            assertTrue(resumeRollback.await(5, TimeUnit.SECONDS));
            return null;
        }).when(instances).put(eq("us-east-1::failed-member"), any());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Throwable> failedCreate = executor.submit(() -> assertThrows(IllegalStateException.class, () ->
                    service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                            null, null, "dbname", "db.serverless", 0, false,
                            null, null, "member-cluster")));
            assertTrue(tombstoneWritten.await(5, TimeUnit.SECONDS));
            Files.createDirectory(blockedTempFile);
            instances.delete("unrelated-instance");
            Files.delete(blockedTempFile);
            resumeRollback.countDown();
            assertSame(initialFailure, failedCreate.get(5, TimeUnit.SECONDS));
        } finally {
            resumeRollback.countDown();
            executor.shutdownNow();
            Files.deleteIfExists(blockedTempFile);
        }
        assertTrue(instances.get("us-east-1::failed-member").isEmpty());
        assertTrue(cluster.getDbClusterMembers().isEmpty());
        PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        assertTrue(reloaded.get("us-east-1::failed-member").isEmpty());
        DbInstance retried = service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        assertEquals(7001, retried.getProxyPort());
    }

    @Test
    void failedInitialClusterMemberWriteWithPublishedRecordKeepsPort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException initialFailure = new IllegalStateException("initial write published then failed");
        IllegalStateException tombstoneFailure = new IllegalStateException("tombstone write failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw initialFailure;
        }).doThrow(tombstoneFailure).doCallRealMethod()
                .when(instances).put(eq("us-east-1::failed-member"), any());

        assertSame(initialFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        assertEquals(7001, service.getDbInstance("failed-member").getProxyPort());
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class, () ->
                service.createDbInstance("other-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")).getErrorCode());

        service.deleteDbInstance("failed-member");
        DbInstance retried = service.createDbInstance("other-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        assertEquals(7001, retried.getProxyPort());
    }

    @Test
    void failedClusterMembershipRestoreRetainsMemberForDeleteRetry(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("member-cluster.json");
        TypeReference<Map<String, DbCluster>> type = new TypeReference<>() {};
        PersistentStorage<String, DbCluster> clusters = spy(new PersistentStorage<>(file, type));
        Path instanceFile = tempDir.resolve("member-instance.json");
        TypeReference<Map<String, DbInstance>> instanceType = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> instances = new PersistentStorage<>(instanceFile, instanceType);
        RdsService service = newService(containerManager, proxyManager, instances,
                clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException publicationFailure = new IllegalStateException("cluster write failed");
        IllegalStateException restoreFailure = new IllegalStateException("cluster restore failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw publicationFailure;
        }).doThrow(restoreFailure).doCallRealMethod()
                .when(clusters).put(eq("us-east-1::member-cluster"), any());

        assertSame(publicationFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        DbInstance retained = service.getDbInstance("failed-member");
        assertEquals(DbInstanceStatus.DELETING, retained.getStatus());
        assertEquals(0, retained.getProxyPort());
        assertTrue(List.of(publicationFailure.getSuppressed()).contains(restoreFailure));
        assertTrue(cluster.getDbClusterMembers().isEmpty());
        PersistentStorage<String, DbInstance> reloadedInstances =
                new PersistentStorage<>(instanceFile, instanceType);
        reloadedInstances.load();
        assertEquals(DbInstanceStatus.DELETING,
                reloadedInstances.get("us-east-1::failed-member").orElseThrow().getStatus());
        PersistentStorage<String, DbCluster> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        assertEquals(List.of("failed-member"),
                reloaded.get("us-east-1::member-cluster").orElseThrow().getDbClusterMembers());

        service.deleteDbInstance("failed-member");
        assertThrows(AwsException.class, () -> service.getDbInstance("failed-member"));
        reloadedInstances.load();
        assertTrue(reloadedInstances.get("us-east-1::failed-member").isEmpty());
        reloaded.load();
        assertTrue(reloaded.get("us-east-1::member-cluster").orElseThrow().getDbClusterMembers().isEmpty());
    }

    @Test
    void failedClusterMemberFallbackWriteKeepsPortForDeleteRetry() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        InMemoryStorage<String, DbCluster> clusters = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbInstance> instances = spy(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException publicationFailure = new IllegalStateException("cluster write failed");
        IllegalStateException restoreFailure = new IllegalStateException("cluster restore failed");
        IllegalStateException fallbackFailure = new IllegalStateException("fallback write failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw publicationFailure;
        }).doThrow(restoreFailure).doCallRealMethod()
                .when(clusters).put(eq("us-east-1::member-cluster"), any());
        doCallRealMethod().doCallRealMethod().doThrow(fallbackFailure).doCallRealMethod()
                .when(instances).put(eq("us-east-1::failed-member"), any());

        assertSame(publicationFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        DbInstance retained = service.getDbInstance("failed-member");
        assertEquals(DbInstanceStatus.DELETING, retained.getStatus());
        assertEquals(7001, retained.getProxyPort());
        assertEquals(7001, retained.getEndpoint().port());
        assertTrue(List.of(publicationFailure.getSuppressed()).contains(restoreFailure));
        assertTrue(List.of(publicationFailure.getSuppressed()).contains(fallbackFailure));

        service.deleteDbInstance("failed-member");
        DbInstance replacement = service.createDbInstance("other-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        assertEquals(7001, replacement.getProxyPort());
    }

    @Test
    void failedClusterMemberProxyCleanupKeepsPortUntilDeleteRetry() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        InMemoryStorage<String, DbCluster> clusters = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        RdsService service = newService(containerManager, proxyManager, instances,
                clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        IllegalStateException publicationFailure = new IllegalStateException("cluster write failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw publicationFailure;
        }).doCallRealMethod().when(clusters).put(eq("us-east-1::member-cluster"), any());
        String relayKey = "rds-resource:arn:aws:rds:us-east-1:123456789012:db:failed-member";
        IllegalStateException cleanupFailure = new IllegalStateException("proxy stop failed");
        doThrow(cleanupFailure).doNothing().when(proxyManager).stopProxy(relayKey);

        assertSame(publicationFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        DbInstance retained = service.getDbInstance("failed-member");
        assertEquals(DbInstanceStatus.DELETING, retained.getStatus());
        assertEquals(7001, retained.getProxyPort());
        assertEquals(List.of(), cluster.getDbClusterMembers());
        assertTrue(List.of(publicationFailure.getSuppressed()).contains(cleanupFailure));
        assertEquals("InsufficientDBInstanceCapacity", assertThrows(AwsException.class, () ->
                service.createDbInstance("other-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")).getErrorCode());

        service.deleteDbInstance("failed-member");
        DbInstance replacement = service.createDbInstance("other-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        assertEquals(7001, replacement.getProxyPort());
        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).stopByRuntimeId(any());
        verify(containerManager, never()).removeVolume(any(), any(), any());
    }

    @Test
    void failedClusterMemberProxyStartStopsRelayAndReusesPort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7001);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = service.createDbCluster("member-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        clearInvocations(containerManager, proxyManager);
        IllegalStateException failure = new IllegalStateException("member proxy start failed");
        doThrow(failure).doNothing().when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());

        assertSame(failure, assertThrows(IllegalStateException.class, () ->
                service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                        null, null, "dbname", "db.serverless", 0, false,
                        null, null, "member-cluster")));
        assertThrows(AwsException.class, () -> service.getDbInstance("failed-member"));
        assertTrue(cluster.getDbClusterMembers().isEmpty());
        verify(proxyManager).stopProxy(
                "rds-resource:arn:aws:rds:us-east-1:123456789012:db:failed-member");
        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).removeVolume(any(), any(), any());

        DbInstance retried = service.createDbInstance("failed-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false,
                null, null, "member-cluster");
        assertEquals(7001, retried.getProxyPort());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void persistedInstanceTombstoneRetriesNamedBackendCleanup(boolean mockOnRestart, @TempDir Path tempDir)
            throws Exception {
        Path file = tempDir.resolve("rds-instance-retry.json");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> storage = new PersistentStorage<>(file, type);
        RdsService service = newService(containerManager, proxyManager, storage,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        DbInstance instance = service.createDbInstance("retry-instance", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        instance.setStatus(DbInstanceStatus.DELETING);
        instance.setBackendCleanupRequired(true);
        storage.put("us-east-1::retry-instance", instance);

        PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        DbInstance retained = reloaded.get("us-east-1::retry-instance").orElseThrow();
        assertTrue(retained.isBackendCleanupRequired());
        assertNotNull(retained.getDockerVolumeName());
        when(rdsConfig.mock()).thenReturn(mockOnRestart);
        RdsContainerManager restartedManager = mock(RdsContainerManager.class);
        RdsService restarted = newService(restartedManager, mock(RdsProxyManager.class), reloaded,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();
        restarted.deleteDbInstance("retry-instance");
        verify(restartedManager).stopForDelete(retained.getDbInstanceArn(), retained.getDockerVolumeName());
        verify(restartedManager).removeVolume(retained.getDbInstanceArn(),
                retained.getContainerStorageResourceId(), retained.getDockerVolumeName());
        assertThrows(AwsException.class, () -> restarted.getDbInstance("retry-instance"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void persistedClusterTombstoneRetriesNamedBackendCleanup(boolean mockOnRestart, @TempDir Path tempDir)
            throws Exception {
        Path file = tempDir.resolve("rds-cluster-retry.json");
        TypeReference<Map<String, DbCluster>> type = new TypeReference<>() {};
        PersistentStorage<String, DbCluster> storage = new PersistentStorage<>(file, type);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), storage, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = service.createDbCluster("retry-cluster", "postgres", "17.5", "admin", "password",
                "dbname", false, null, null, null, false);
        cluster.setStatus(DbInstanceStatus.DELETING);
        cluster.setBackendCleanupRequired(true);
        storage.put("us-east-1::retry-cluster", cluster);

        PersistentStorage<String, DbCluster> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        DbCluster retained = reloaded.get("us-east-1::retry-cluster").orElseThrow();
        assertTrue(retained.isBackendCleanupRequired());
        assertNotNull(retained.getDockerVolumeName());
        when(rdsConfig.mock()).thenReturn(mockOnRestart);
        RdsContainerManager restartedManager = mock(RdsContainerManager.class);
        RdsService restarted = newService(restartedManager, mock(RdsProxyManager.class),
                new InMemoryStorage<>(), reloaded, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();
        restarted.deleteDbCluster("retry-cluster");
        verify(restartedManager).stopForDelete(retained.getDbClusterArn(), retained.getDockerVolumeName());
        verify(restartedManager).removeVolume(retained.getDbClusterArn(),
                retained.getContainerStorageResourceId(), retained.getDockerVolumeName());
        assertThrows(AwsException.class, () -> restarted.getDbCluster("retry-cluster"));
    }

    @Test
    void instanceTombstoneKeepsManagedSecretForStrictDeleteRetry() {
        when(rdsConfig.mock()).thenReturn(true);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        DbInstance instance = service.createDbInstance("retry-secret", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:owned-instance";
        instance.setStatus(DbInstanceStatus.DELETING);
        instance.setMasterUserSecretArn(secretArn);
        instance.setManagedSecretCleanupRequired(true);
        IllegalStateException failure = new IllegalStateException("Secrets Manager unavailable");
        when(secrets.deleteSecret(eq(secretArn), isNull(), eq(true), eq("us-east-1")))
                .thenThrow(failure).thenReturn(new Secret());

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.deleteDbInstance("retry-secret")));
        assertTrue(service.getDbInstance("retry-secret").isManagedSecretCleanupRequired());
        service.deleteDbInstance("retry-secret");
        assertThrows(AwsException.class, () -> service.getDbInstance("retry-secret"));
        verify(secrets, times(2)).deleteSecret(eq(secretArn), isNull(), eq(true), eq("us-east-1"));
    }

    @Test
    void clusterTombstoneKeepsManagedSecretForStrictDeleteRetry() {
        when(rdsConfig.mock()).thenReturn(true);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        DbCluster cluster = service.createDbCluster("retry-secret", "postgres", "17.5", "admin", "password",
                "dbname", false, null, null, null, false);
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:owned-cluster";
        cluster.setStatus(DbInstanceStatus.DELETING);
        cluster.setMasterUserSecretArn(secretArn);
        cluster.setManagedSecretCleanupRequired(true);
        IllegalStateException failure = new IllegalStateException("Secrets Manager unavailable");
        when(secrets.deleteSecret(eq(secretArn), isNull(), eq(true), eq("us-east-1")))
                .thenThrow(failure).thenReturn(new Secret());

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.deleteDbCluster("retry-secret")));
        assertTrue(service.getDbCluster("retry-secret").isManagedSecretCleanupRequired());
        service.deleteDbCluster("retry-secret");
        assertThrows(AwsException.class, () -> service.getDbCluster("retry-secret"));
        verify(secrets, times(2)).deleteSecret(eq(secretArn), isNull(), eq(true), eq("us-east-1"));
    }

    @Test
    void instanceTombstoneDoesNotDeleteUnownedManagedSecretName() {
        when(rdsConfig.mock()).thenReturn(true);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        DbInstance instance = service.createDbInstance("retry-secret", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        instance.setStatus(DbInstanceStatus.DELETING);
        instance.setManagedSecretCleanupRequired(true);
        Secret unowned = new Secret();
        unowned.setName("rds!" + instance.getDbiResourceId());
        unowned.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:unowned");
        unowned.setOwningService("rds");
        when(secrets.describeSecret(eq(unowned.getName()), eq("us-east-1"))).thenReturn(unowned);

        service.deleteDbInstance("retry-secret");
        verify(secrets, never()).deleteSecret(any(), any(), anyBoolean(), any());
    }

    @Test
    void instanceTombstoneRetainsManagedSecretWhenServiceIsUnavailable() {
        when(rdsConfig.mock()).thenReturn(true);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), (SecretsManagerService) null);
        DbInstance instance = service.createDbInstance("retry-secret", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        instance.setStatus(DbInstanceStatus.DELETING);
        instance.setMasterUserSecretArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:owned-instance");
        instance.setManagedSecretCleanupRequired(true);

        assertThrows(IllegalStateException.class, () -> service.deleteDbInstance("retry-secret"));
        assertTrue(service.getDbInstance("retry-secret").isManagedSecretCleanupRequired());
        assertNotNull(service.getDbInstance("retry-secret").getMasterUserSecretArn());
    }

    @Test
    void modifyDbInstanceAppliesInstanceClassStorageAndEngineVersion() {
        when(rdsConfig.mock()).thenReturn(true);
        createScalingInstance("scaled", "postgres", "13", 20);

        DbInstance modified = rdsService.modifyDbInstance("scaled", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges("db.t3.large", 100, "13.7", null));

        assertEquals("db.t3.large", modified.getDbInstanceClass());
        assertEquals(100, modified.getAllocatedStorage());
        assertEquals("13.7", modified.getEngineVersion());

        DbInstance stored = rdsService.getDbInstance("scaled");
        assertEquals("db.t3.large", stored.getDbInstanceClass());
        assertEquals(100, stored.getAllocatedStorage());
        assertEquals("13.7", stored.getEngineVersion());
    }

    @Test
    void modifyDbInstanceLeavesScalingMembersAloneWhenTheRequestOmitsThem() {
        createScalingInstance("untouched", "postgres", "13", 20);

        DbInstance modified = rdsService.modifyDbInstance("untouched", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                DbInstanceScalingChanges.unchanged());

        assertEquals("db.t3.micro", modified.getDbInstanceClass());
        assertEquals(20, modified.getAllocatedStorage());
        assertEquals("13", modified.getEngineVersion());
    }

    @Test
    void modifyDbInstanceRoundsAllocatedStorageUpToTenPercentGreater() {
        createScalingInstance("rounded", "postgres", "13", 20);

        DbInstance modified = rdsService.modifyDbInstance("rounded", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges(null, 21, null, null));

        assertEquals(22, modified.getAllocatedStorage());
    }

    @Test
    void modifyDbInstanceKeepsSqlServerStorageExactlyAsAsked() {
        createScalingInstance("mssql", "sqlserver-se", "15.00", 20);

        DbInstance modified = rdsService.modifyDbInstance("mssql", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges(null, 21, null, null));

        assertEquals(21, modified.getAllocatedStorage());
    }

    @Test
    void modifyDbInstanceLeavesAllocatedStorageAloneWhenItIsUnchanged() {
        createScalingInstance("same-storage", "postgres", "13", 20);

        DbInstance modified = rdsService.modifyDbInstance("same-storage", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges(null, 20, null, null));

        assertEquals(20, modified.getAllocatedStorage());
    }

    @Test
    void modifyDbInstanceRejectsAllocatedStorageDecrease() {
        createScalingInstance("shrinking", "postgres", "13", 20);

        AwsException error = assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("shrinking", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges(null, 10, null, null)));

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(20, rdsService.getDbInstance("shrinking").getAllocatedStorage());
    }

    @Test
    void modifyDbInstanceRejectsMajorEngineVersionUpgradeWithoutTheFlag() {
        when(rdsConfig.mock()).thenReturn(true);
        createScalingInstance("major", "postgres", "13", 20);

        AwsException error = assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("major", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges(null, null, "14", null)));

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals("13", rdsService.getDbInstance("major").getEngineVersion());
    }

    @Test
    void modifyDbInstanceAppliesMajorEngineVersionUpgradeWithTheFlag() {
        when(rdsConfig.mock()).thenReturn(true);
        createScalingInstance("major-allowed", "postgres", "13", 20);

        DbInstance modified = rdsService.modifyDbInstance("major-allowed", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges(null, null, "14", true));

        assertEquals("14", modified.getEngineVersion());
    }

    @Test
    void modifyDbInstanceLeavesInstanceClassAloneWhenTheStorageShrinkIsRejected() {
        createScalingInstance("rejected-shrink", "postgres", "13", 20);

        assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("rejected-shrink", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges("db.t3.large", 10, null, null)));

        DbInstance stored = rdsService.getDbInstance("rejected-shrink");
        assertEquals("db.t3.micro", stored.getDbInstanceClass());
        assertEquals(20, stored.getAllocatedStorage());
    }

    @Test
    void modifyDbInstanceLeavesClassAndStorageAloneWhenTheMajorUpgradeIsRejected() {
        createScalingInstance("rejected-upgrade", "postgres", "13", 20);

        assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("rejected-upgrade", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges("db.t3.large", 100, "14", null)));

        DbInstance stored = rdsService.getDbInstance("rejected-upgrade");
        assertEquals("db.t3.micro", stored.getDbInstanceClass());
        assertEquals(20, stored.getAllocatedStorage());
        assertEquals("13", stored.getEngineVersion());
    }

    @Test
    void modifyDbInstanceLeavesEveryOtherMemberAloneWhenAScalingChangeIsRejected() {
        createScalingInstance("rejected-whole", "postgres", "13", 20);

        assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("rejected-whole", null, null, null,
                        null, null, null, false,
                        new DbInstanceSettings(null, null, 7, null, null, null), null,
                        new DbInstanceScalingChanges(null, 10, null, null)));

        DbInstance stored = rdsService.getDbInstance("rejected-whole");
        assertTrue(stored.isAutoMinorVersionUpgrade());
        assertEquals(1, stored.getBackupRetentionPeriod());
    }

    @Test
    void modifyDbInstanceRestartsAMinorUpgradeOnTheSameStorageAndEndpoint() {
        createScalingInstance("minor-upgrade", "postgres", "16.4", 20);
        DbInstance original = rdsService.getDbInstance("minor-upgrade");
        DbEndpoint endpoint = original.getEndpoint();
        String volume = original.getDockerVolumeName();
        String storageId = original.getContainerStorageResourceId();
        clearInvocations(containerManager, proxyManager);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("upgraded-container", "minor-upgrade", "localhost", 15432));

        DbInstance modified = rdsService.modifyDbInstance("minor-upgrade", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges("db.t3.large", 100, "16.5", null));

        assertEquals("16.5", modified.getEngineVersion());
        assertEquals("upgraded-container", modified.getContainerId());
        assertEquals("db.t3.large", modified.getDbInstanceClass());
        assertEquals(100, modified.getAllocatedStorage());
        assertEquals(endpoint, modified.getEndpoint());
        assertEquals(volume, modified.getDockerVolumeName());
        assertEquals(storageId, modified.getContainerStorageResourceId());
        verify(containerManager).stop(any());
        verify(containerManager).tryStart(eq(original.getDbInstanceArn()), eq("minor-upgrade"),
                eq(storageId), eq(volume), eq(DatabaseEngine.POSTGRES), eq("postgres:16.5-alpine"),
                eq("admin"), eq("Password123!"), eq("dbname"), any());
        verify(proxyManager).stopProxy(any());
    }

    @ParameterizedTest
    @CsvSource({"mysql,8.0.36,8.0.37,mysql:8.0.37", "mariadb,10.11.11,10.11.12,mariadb:10.11.12",
            "postgres,9.5.1,9.5.2,postgres:9.5.2-alpine"})
    void minorUpgradeUsesTheEnginesVersionedImage(String engine, String current, String target, String image) {
        createScalingInstance("minor-image", engine, current, 20);
        clearInvocations(containerManager);

        DbInstance modified = rdsService.modifyDbInstance("minor-image", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges(null, null, target, null));

        assertEquals(target, modified.getEngineVersion());
        assertEquals(DbInstanceStatus.AVAILABLE, modified.getStatus());
        verify(containerManager).tryStart(any(), eq("minor-image"), any(), any(), eq(modified.getEngine()),
                eq(image), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void minorUpgradeRefusesAPinnedImageWithoutChangingTheInstance(boolean offline) {
        when(rdsConfig.defaultPostgresImage()).thenReturn(Optional.of("postgres:16.4-alpine"));
        if (offline) {
            when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(null);
        }
        createScalingInstance("pinned-upgrade", "postgres", "16.4", 20);
        clearInvocations(containerManager, proxyManager);

        AwsException error = assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("pinned-upgrade", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges("db.t3.large", 100, "16.5", null)));

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals("16.4", rdsService.getDbInstance("pinned-upgrade").getEngineVersion());
        assertEquals("db.t3.micro", rdsService.getDbInstance("pinned-upgrade").getDbInstanceClass());
        assertEquals(20, rdsService.getDbInstance("pinned-upgrade").getAllocatedStorage());
        verifyNoInteractions(containerManager, proxyManager);
    }

    @ParameterizedTest
    @ValueSource(strings = {"stop", "start", "unavailable", "proxy"})
    void failedMinorUpgradeDoesNotReportAnAvailableDatabase(String failurePhase) {
        createScalingInstance("failed-minor", "postgres", "16.4", 20);
        if ("stop".equals(failurePhase)) {
            doThrow(new IllegalStateException("stop failed")).when(containerManager).stop(any());
        } else if ("start".equals(failurePhase)) {
            when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenThrow(new IllegalStateException("start failed"));
        } else if ("unavailable".equals(failurePhase)) {
            when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(null);
        } else {
            when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(new RdsContainerHandle("new-container", "failed-minor", "localhost", 15432));
            doThrow(new IllegalStateException("proxy failed")).when(proxyManager).startProxy(
                    any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                    any(), any(), any(), any(), any(), any());
        }

        assertThrows(RuntimeException.class, () ->
                rdsService.modifyDbInstance("failed-minor", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges(null, null, "16.5", null)));

        DbInstance failed = rdsService.getDbInstance("failed-minor");
        assertEquals(DbInstanceStatus.FAILED, failed.getStatus());
        assertEquals("proxy".equals(failurePhase) ? "16.5" : "16.4", failed.getEngineVersion());
        verify(containerManager, never()).removeVolume(any(), any(), any());
    }

    @Test
    void modifyDbInstanceRejectsContainerBackedMajorEngineVersionChanges() {
        createScalingInstance("real-engine", "postgres", "16.4", 20);

        AwsException error = assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("real-engine", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges(null, null, "17.2", true)));

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("16.4", rdsService.getDbInstance("real-engine").getEngineVersion());
    }

    @Test
    void modifyDbInstanceUpdatesEngineVersionBeforeTheFirstBackendStart() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        createScalingInstance("offline-upgrade", "postgres", "16.4", 20);
        assertNull(rdsService.getDbInstance("offline-upgrade").getContainerId());
        assertNull(rdsService.ensureInstanceBackend("offline-upgrade", "us-east-1").getContainerId());

        DbInstance modified = rdsService.modifyDbInstance("offline-upgrade", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges(null, null, "17.2", true));

        assertEquals("17.2", modified.getEngineVersion());
        assertTrue(modified.isBackendNeverStarted());
        clearInvocations(containerManager);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("new-container", "offline-upgrade", "localhost", 5432));
        DbInstance started = rdsService.ensureInstanceBackend("offline-upgrade", "us-east-1");

        assertEquals("17.2", started.getEngineVersion());
        assertEquals("new-container", started.getContainerId());
        assertFalse(started.isBackendNeverStarted());
        verify(containerManager).tryStart(any(), eq("offline-upgrade"), any(), any(), eq(DatabaseEngine.POSTGRES),
                eq("postgres:17.2-alpine"), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void engineVersionProtectionSurvivesMissingRuntimeAndStorageReload(
            boolean started, @TempDir Path directory) {
        Path file = directory.resolve("instances.json");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> instances = new PersistentStorage<>(file, type);
        rdsService = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        if (!started) {
            when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(null);
        }
        createScalingInstance("history-db", "postgres", "16.4", 20);
        DbInstance created = rdsService.getDbInstance("history-db");
        created.setContainerId(null);
        created.setContainerHost(null);
        created.setContainerPort(0);
        instances.put(instances.keys().iterator().next(), created);

        PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        rdsService = newService(containerManager, proxyManager, reloaded,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        Executable modify = () -> rdsService.modifyDbInstance("history-db", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges(null, null, "17.2", true));

        if (started) {
            assertEquals("InvalidParameterCombination", assertThrows(AwsException.class, modify).getErrorCode());
            assertEquals("16.4", rdsService.getDbInstance("history-db").getEngineVersion());
        } else {
            assertDoesNotThrow(modify);
            assertEquals("17.2", rdsService.getDbInstance("history-db").getEngineVersion());
        }
    }

    @Test
    void engineVersionProtectionIsPersistedBeforeAProxyStartupFailure(@TempDir Path directory) {
        Path file = directory.resolve("instances.json");
        TypeReference<Map<String, DbInstance>> type = new TypeReference<>() {};
        PersistentStorage<String, DbInstance> instances = new PersistentStorage<>(file, type);
        rdsService = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        createScalingInstance("failed-proxy", "postgres", "16.4", 20);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("late-container", "failed-proxy", "localhost", 5432));
        doThrow(new IllegalStateException("port in use")).when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(), any(), any(), any(), any(), any(), any());

        assertThrows(IllegalStateException.class, () -> rdsService.ensureInstanceBackend("failed-proxy", "us-east-1"));

        PersistentStorage<String, DbInstance> reloaded = new PersistentStorage<>(file, type);
        reloaded.load();
        rdsService = newService(containerManager, proxyManager, reloaded,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        assertNull(rdsService.getDbInstance("failed-proxy").getContainerId());
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("failed-proxy", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges(null, null, "17.2", true))).getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({"mysql,8.0,8.4", "mariadb,10.11,11.4", "mariadb,10.11,10.12", "sqlserver-se,15.00,16.00",
            "sqlserver-se,15.00,15.00.2000", "postgres,16.4,16.3", "postgres,9.5.1,9.6.1"})
    void modifyDbInstanceRejectsOtherContainerBackedVersionChanges(
            String engine, String currentVersion, String targetVersion) {
        createScalingInstance("other-engine", engine, currentVersion, 20);

        AwsException error = assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("other-engine", null, null, null,
                        null, null, null, null, DbInstanceSettings.unchanged(), null,
                        new DbInstanceScalingChanges(null, null, targetVersion, true)));

        assertEquals("InvalidParameterCombination", error.getErrorCode());
        assertEquals(currentVersion, rdsService.getDbInstance("other-engine").getEngineVersion());
    }

    @Test
    void rejectedContainerEngineUpgradeLeavesOtherSettingsAndBackendsUntouched() {
        createScalingInstance("atomic-upgrade", "postgres", "16.4", 20);
        clearInvocations(containerManager, proxyManager);

        assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance("atomic-upgrade", "ChangedPassword!", true, null,
                        null, null, null, false,
                        new DbInstanceSettings(null, null, 7, null, null, null), null,
                        new DbInstanceScalingChanges("db.t3.large", 100, "17.2", true)));

        DbInstance stored = rdsService.getDbInstance("atomic-upgrade");
        assertEquals("16.4", stored.getEngineVersion());
        assertEquals("db.t3.micro", stored.getDbInstanceClass());
        assertEquals(20, stored.getAllocatedStorage());
        assertEquals("Password123!", stored.getMasterPassword());
        assertFalse(stored.isIamDatabaseAuthenticationEnabled());
        assertTrue(stored.isAutoMinorVersionUpgrade());
        assertEquals(1, stored.getBackupRetentionPeriod());
        verifyNoInteractions(containerManager, proxyManager);
    }

    @ParameterizedTest
    @ValueSource(strings = {"16.4", "", "  "})
    void modifyDbInstanceAcceptsUnchangedContainerBackedEngineVersion(String version) {
        createScalingInstance("same-engine", "postgres", "16.4", 20);

        DbInstance modified = rdsService.modifyDbInstance("same-engine", null, null, null,
                null, null, null, null, DbInstanceSettings.unchanged(), null,
                new DbInstanceScalingChanges("db.t3.large", 100, version, null));

        assertEquals("16.4", modified.getEngineVersion());
        assertEquals("db.t3.large", modified.getDbInstanceClass());
        assertEquals(100, modified.getAllocatedStorage());
    }

    private void createScalingInstance(String id, String engine, String engineVersion, int storage) {
        String dbName = engine.startsWith("sqlserver") ? null : "dbname";
        rdsService.createDbInstance(id, engine, engineVersion,
                "admin", "Password123!", dbName, "db.t3.micro",
                storage, false, null, null, null, null, false);
    }

    @Test
    void createDbInstanceOmittedPubliclyAccessibleDefaultsTrueForNonAuroraWithNoSubnetGroup() {
        DbInstance instance = rdsService.createDbInstance("plain-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());

        assertTrue(instance.isPubliclyAccessible());
    }

    @Test
    void createDbInstanceOmittedPubliclyAccessibleDefaultsFalseForAuroraWithNoSubnetGroup() {
        rdsService.createDbCluster("aurora-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        DbInstance member = rdsService.createDbInstance("aurora-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.r5.large",
                20, false, null, null, "aurora-cluster", null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());

        assertFalse(member.isPubliclyAccessible());
    }

    @Test
    void createDbInstanceOmittedPubliclyAccessibleDefaultsFalseForNamedNonDefaultSubnetGroup() {
        rdsService.createDbSubnetGroup("custom-subnets", "test", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));

        DbInstance instance = rdsService.createDbInstance("custom-subnet-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, "custom-subnets", null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());

        assertFalse(instance.isPubliclyAccessible());
    }

    @Test
    void createDbInstanceOmittedPubliclyAccessibleDefaultsTrueForDefaultSubnetGroup() {
        DbInstance instance = rdsService.createDbInstance("default-subnet-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, "default", null, null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());

        assertTrue(instance.isPubliclyAccessible());
    }

    @Test
    void postgresImageUsesRequestedEngineVersionAndDefaultFlavor() {
        assertEquals("postgres:18.1-alpine",
                RdsService.imageForRequestedVersion("postgres:16-alpine", "18.1"));
        assertEquals("example.com/library/postgres:18.1-alpine",
                RdsService.imageForRequestedVersion("example.com/library/postgres:16-alpine", "18.1"));
        assertEquals("postgres:18.1",
                RdsService.imageForRequestedVersion("postgres", "18.1"));
        assertEquals("postgres:18.1-alpine",
                RdsService.imageForRequestedVersion("postgres:16-alpine", "18.1-alpine"));
    }

    @Test
    void auroraMysqlImageUsesTheMysqlVersionInFrontOfTheAuroraSuffix() {
        assertEquals("mysql:8.0",
                RdsService.imageForRequestedVersion("mysql:8.0", "8.0.mysql_aurora.3.08.0"));
        assertEquals("mysql:5.7",
                RdsService.imageForRequestedVersion("mysql:8.0", "5.7.mysql_aurora.2.12.5"));
        assertEquals("mysql:8.4",
                RdsService.imageForRequestedVersion("mysql:8.0", "8.4.mysql_aurora.3.10.0"));
        assertEquals("mysql:8.0.36",
                RdsService.imageForRequestedVersion("mysql:8.0", "8.0.36"));
    }

    @Test
    void createDbClusterRejectsADuplicateIdentifier() {
        rdsService.createDbCluster("dup-cluster", "postgres", "17.5",
                "admin", "password", "dbname", false, null, null, null, false);

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbCluster("dup-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false));
        assertEquals("DBClusterAlreadyExistsFault", exception.getErrorCode());
        verify(containerManager, times(1)).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * A client-side retry that arrives while the first CreateDBCluster is still
     * pulling the image used to pass the exists-check (the cluster is registered
     * only after provisioning) and start a second backing container, silently
     * splitting the cluster and instance endpoints across two databases. The
     * duplicate must fail fast instead, and only one container may ever start.
     */
    @Test
    void createDbClusterRejectsADuplicateWhileTheFirstIsStillProvisioning() throws Exception {
        CountDownLatch insideStart = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    insideStart.countDown();
                    assertTrue(releaseStart.await(5, TimeUnit.SECONDS), "test released the latch");
                    return new RdsContainerHandle("cont-id", "id", "localhost", 5432);
                });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DbCluster> first = executor.submit(() -> rdsService.createDbCluster(
                    "racy-cluster", "postgres", "17.5", "admin", "password", "dbname",
                    false, null, null, null, false));
            assertTrue(insideStart.await(5, TimeUnit.SECONDS), "first create reached provisioning");

            AwsException fault = assertThrows(AwsException.class, () ->
                    rdsService.createDbCluster("racy-cluster", "postgres", "17.5",
                            "admin", "password", "dbname", false, null, null, null, false));
            assertEquals("DBClusterAlreadyExistsFault", fault.getErrorCode());
            assertEquals(400, fault.getHttpStatus());

            releaseStart.countDown();
            assertNotNull(first.get(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
        verify(containerManager, times(1)).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertNotNull(rdsService.getDbCluster("racy-cluster"));
    }

    @Test
    void createDbInstanceRejectsADuplicateWhileTheFirstIsStillProvisioning() throws Exception {
        CountDownLatch insideStart = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    insideStart.countDown();
                    assertTrue(releaseStart.await(5, TimeUnit.SECONDS), "test released the latch");
                    return new RdsContainerHandle("cont-id", "id", "localhost", 5432);
                });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DbInstance> first = executor.submit(() -> rdsService.createDbInstance(
                    "racy-db", "postgres", "17.5", "admin", "password", "dbname",
                    "db.t3.micro", 20, false, null, null, null, null, false));
            assertTrue(insideStart.await(5, TimeUnit.SECONDS), "first create reached provisioning");

            AwsException fault = assertThrows(AwsException.class, () ->
                    rdsService.createDbInstance("racy-db", "postgres", "17.5",
                            "admin", "password", "dbname", "db.t3.micro",
                            20, false, null, null, null, null, false));
            assertEquals("DBInstanceAlreadyExists", fault.getErrorCode());
            assertEquals(400, fault.getHttpStatus());

            releaseStart.countDown();
            assertNotNull(first.get(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
        verify(containerManager, times(1)).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertNotNull(rdsService.getDbInstance("racy-db"));
    }

    /**
     * The issue's own repro provisions a cluster and an instance under one
     * identifier — the two live in separate namespaces, so the guard must not
     * let an in-flight cluster create block an instance create of the same name.
     */
    @Test
    void clusterAndInstanceMayShareAnIdentifierEvenWhileProvisioning() throws Exception {
        CountDownLatch insideStart = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        AtomicBoolean firstCall = new AtomicBoolean(true);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    if (firstCall.getAndSet(false)) {
                        insideStart.countDown();
                        assertTrue(releaseStart.await(5, TimeUnit.SECONDS), "test released the latch");
                    }
                    return new RdsContainerHandle("cont-id", "id", "localhost", 5432);
                });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DbCluster> cluster = executor.submit(() -> rdsService.createDbCluster(
                    "shared-id", "postgres", "17.5", "admin", "password", "dbname",
                    false, null, null, null, false));
            assertTrue(insideStart.await(5, TimeUnit.SECONDS), "cluster create reached provisioning");

            assertNotNull(rdsService.createDbInstance("shared-id", "postgres", "17.5",
                    "admin", "password", "dbname", "db.t3.micro",
                    20, false, null, null, null, null, false));

            releaseStart.countDown();
            assertNotNull(cluster.get(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    /** A successful create must release the identifier too — delete then recreate reuses it. */
    @Test
    void deleteThenRecreateReusesTheIdentifier() {
        assertNotNull(rdsService.createDbCluster("reused-cluster", "postgres", "17.5",
                "admin", "password", "dbname", false, null, null, null, false));
        rdsService.deleteDbCluster("reused-cluster");
        assertNotNull(rdsService.createDbCluster("reused-cluster", "postgres", "17.5",
                "admin", "password", "dbname", false, null, null, null, false));
        verify(containerManager, times(2)).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** The instance-side twin: a successful create must release the identifier too. */
    @Test
    void deleteThenRecreateReusesTheInstanceIdentifier() {
        assertNotNull(rdsService.createDbInstance("reused-db", "postgres", "17.5",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false));
        rdsService.deleteDbInstance("reused-db");
        assertNotNull(rdsService.createDbInstance("reused-db", "postgres", "17.5",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false));
        verify(containerManager, times(2)).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * The sentinel must be held until registration completes: releasing it
     * before the store write would re-open the double-provision window this
     * fix closes, for a duplicate landing between release and registration.
     */
    @Test
    void sentinelIsHeldUntilRegistrationCompletes() throws Exception {
        CountDownLatch insidePut = new CountDownLatch(1);
        CountDownLatch releasePut = new CountDownLatch(1);
        InMemoryStorage<String, DbCluster> blockingClusters = new InMemoryStorage<>() {
            @Override
            public void put(String key, DbCluster value) {
                insidePut.countDown();
                try {
                    assertTrue(releasePut.await(5, TimeUnit.SECONDS), "test released the latch");
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                super.put(key, value);
            }
        };
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), blockingClusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DbCluster> first = executor.submit(() -> service.createDbCluster(
                    "ordered-cluster", "postgres", "17.5", "admin", "password", "dbname",
                    false, null, null, null, false));
            assertTrue(insidePut.await(5, TimeUnit.SECONDS), "first create reached registration");

            AwsException fault = assertThrows(AwsException.class, () ->
                    service.createDbCluster("ordered-cluster", "postgres", "17.5",
                            "admin", "password", "dbname", false, null, null, null, false));
            assertEquals("DBClusterAlreadyExistsFault", fault.getErrorCode());

            releasePut.countDown();
            assertNotNull(first.get(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    /** A failed container start must release its identifier and reserved port for retry. */
    @Test
    void createDbClusterFailureReleasesTheIdentifierForRetry() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("image pull failed"))
                .thenReturn(new RdsContainerHandle("cont-id", "id", "localhost", 5432));

        assertThrows(RuntimeException.class, () ->
                rdsService.createDbCluster("retry-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false));

        DbCluster retried = rdsService.createDbCluster("retry-cluster", "postgres", "17.5",
                "admin", "password", "dbname", false, null, null, null, false);
        assertEquals(7000, retried.getProxyPort());
        verify(containerManager, times(2)).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void createDbClusterProxyFailureStopsContainerAndReusesPort() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        String clusterArn = "arn:aws:rds:us-east-1:123456789012:cluster:retry-cluster";
        IllegalStateException startupFailure = new IllegalStateException("proxy start failed after binding");
        AtomicBoolean proxyRunning = new AtomicBoolean();
        doAnswer(invocation -> {
            proxyRunning.set(true);
            throw startupFailure;
        }).doAnswer(invocation -> {
            proxyRunning.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        doAnswer(invocation -> {
            proxyRunning.set(false);
            return null;
        }).when(proxyManager).stopProxy("rds-resource:" + clusterArn);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                rdsService.createDbCluster("retry-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false));

        assertSame(startupFailure, thrown);
        assertFalse(proxyRunning.get());
        verify(containerManager).stop(ArgumentMatchers.argThat(
                handle -> "cont-id".equals(handle.getContainerId())));
        assertThrows(AwsException.class, () -> rdsService.getDbCluster("retry-cluster"));
        DbCluster retried = rdsService.createDbCluster("retry-cluster", "postgres", "17.5",
                "admin", "password", "dbname", false, null, null, null, false);
        assertEquals(7000, retried.getProxyPort());
    }

    @Test
    void createDbClusterPersistenceFailureRollsBackRuntimeAndRecord() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        InMemoryStorage<String, DbCluster> clusters = spy(new InMemoryStorage<>());
        String clusterKey = "us-east-1::retry-cluster";
        IllegalStateException persistenceFailure = new IllegalStateException("store wrote then failed");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw persistenceFailure;
        }).doCallRealMethod().when(clusters).put(eq(clusterKey), any());
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.createDbCluster("retry-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false));

        assertSame(persistenceFailure, thrown);
        assertTrue(clusters.get(clusterKey).isEmpty());
        verify(proxyManager).stopProxy(
                "rds-resource:arn:aws:rds:us-east-1:123456789012:cluster:retry-cluster");
        verify(containerManager).stop(ArgumentMatchers.argThat(
                handle -> "cont-id".equals(handle.getContainerId())));
        DbCluster retried = service.createDbCluster("retry-cluster", "postgres", "17.5",
                "admin", "password", "dbname", false, null, null, null, false);
        assertEquals(7000, retried.getProxyPort());
    }

    @Test
    void createDbClusterRetainsPortIfProxyCleanupFails() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        IllegalStateException startupFailure = new IllegalStateException("proxy start failed");
        IllegalStateException cleanupFailure = new IllegalStateException("proxy stop failed");
        doThrow(startupFailure).when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        doThrow(cleanupFailure).when(proxyManager).stopProxy(any());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                rdsService.createDbCluster("failed-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false));

        assertSame(startupFailure, thrown);
        assertTrue(List.of(thrown.getSuppressed()).contains(cleanupFailure));
        verify(containerManager).stop(ArgumentMatchers.argThat(
                handle -> "cont-id".equals(handle.getContainerId())));
        AwsException noPort = assertThrows(AwsException.class, () ->
                rdsService.createDbCluster("another-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false));
        assertEquals("InsufficientDBInstanceCapacity", noPort.getErrorCode());
    }

    @Test
    void createDbClusterRetainsPortIfUnregisteredProxyCleanupFails() {
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        IllegalStateException startupFailure = new IllegalStateException("proxy start failed after binding");
        startupFailure.addSuppressed(new IllegalStateException("unregistered proxy could not stop"));
        doThrow(startupFailure).when(proxyManager).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());

        assertSame(startupFailure, assertThrows(IllegalStateException.class, () ->
                rdsService.createDbCluster("failed-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false)));

        verify(proxyManager).stopProxy(any());
        verify(containerManager).stop(ArgumentMatchers.argThat(
                handle -> "cont-id".equals(handle.getContainerId())));
        AwsException noPort = assertThrows(AwsException.class, () ->
                rdsService.createDbCluster("another-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false));
        assertEquals("InsufficientDBInstanceCapacity", noPort.getErrorCode());
    }

    @Test
    void createDbClusterPreservesOriginalFailureWhenStorageVerificationRethrowsIt() {
        InMemoryStorage<String, DbCluster> clusters = spy(new InMemoryStorage<>());
        String clusterKey = "us-east-1::failed-cluster";
        IllegalStateException persistenceFailure = new IllegalStateException("store failed");
        AtomicBoolean writeStarted = new AtomicBoolean();
        doAnswer(invocation -> {
            invocation.callRealMethod();
            writeStarted.set(true);
            throw persistenceFailure;
        }).when(clusters).put(eq(clusterKey), any());
        doAnswer(invocation -> {
            if (writeStarted.get()) {
                throw persistenceFailure;
            }
            return invocation.callRealMethod();
        }).when(clusters).get(clusterKey);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        assertSame(persistenceFailure, assertThrows(IllegalStateException.class, () ->
                service.createDbCluster("failed-cluster", "postgres", "17.5",
                        "admin", "password", "dbname", false, null, null, null, false)));
        assertTrue(clusters.keys().isEmpty());
    }

    @Test
    void createDbInstanceStartsContainerWithRequestedEngineVersionImage() {
        rdsService.createDbInstance("mydb", "postgres", "18.1",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        verify(containerManager).tryStart(
                eq("arn:aws:rds:us-east-1:123456789012:db:mydb"), eq("mydb"),
                any(), any(), eq(DatabaseEngine.POSTGRES),
                eq("postgres:18.1-alpine"), eq("admin"), eq("password"), eq("dbname"), any());
    }

    @Test
    void clusterContainerRunsWithItsClusterParameterGroupAndPicksUpChangesOnReboot() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("cont-id", "id", "localhost", 3306));
        rdsService.createDbClusterParameterGroup("app-cluster-params", "aurora-mysql8.0", "app");
        rdsService.modifyDbClusterParameterGroup("app-cluster-params",
                Map.of("max_connections", "500", "slow_query_log", "1"));

        DbCluster cluster = rdsService.createDbCluster("app-cluster", "aurora-mysql",
                "8.0.mysql_aurora.3.05.2", "admin", "password", null, false, "app-cluster-params");

        verify(containerManager).tryStart(eq(cluster.getDbClusterArn()), eq("app-cluster"),
                any(), any(), any(), any(), any(), any(), any(),
                eq(Map.of("max_connections", "500", "slow_query_log", "1")));

        rdsService.modifyDbClusterParameterGroup("app-cluster-params", Map.of("max_connections", "400"));
        rdsService.rebootDbCluster("app-cluster", "us-east-1");

        verify(containerManager).tryStart(eq(cluster.getDbClusterArn()), eq("app-cluster"),
                any(), any(), any(), any(), any(), any(), any(),
                eq(Map.of("max_connections", "400", "slow_query_log", "1")));
    }

    @Test
    void auroraWriterDbParameterGroupIsLayeredOverTheClusterParameterGroup() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("cont-id", "id", "localhost", 3306));
        rdsService.createDbClusterParameterGroup("app-cluster-params", "aurora-mysql8.0", "app");
        rdsService.modifyDbClusterParameterGroup("app-cluster-params",
                Map.of("max_connections", "500", "slow_query_log", "1"));
        rdsService.createDbParameterGroup("writer-params", "aurora-mysql8.0", "writer");
        rdsService.modifyDbParameterGroup("writer-params", Map.of("max_connections", "800"));
        rdsService.createDbParameterGroup("reader-params", "aurora-mysql8.0", "reader");
        rdsService.modifyDbParameterGroup("reader-params", Map.of("max_connections", "50"));
        DbCluster cluster = rdsService.createDbCluster("app-cluster", "aurora-mysql",
                "8.0.mysql_aurora.3.05.2", "admin", "password", null, false, "app-cluster-params");
        Map<String, String> writerLayered = Map.of("max_connections", "800", "slow_query_log", "1");

        // The writer's group reaches the database as soon as the writer exists.
        rdsService.createDbInstance("writer", "aurora-mysql", "8.0.mysql_aurora.3.05.2", null, null, null,
                "db.r6g.large", 0, false, "writer-params", null, "app-cluster");
        verify(containerManager).tryStart(eq(cluster.getDbClusterArn()), eq("app-cluster"),
                any(), any(), any(), any(), any(), any(), any(), eq(writerLayered));

        // A reader's group does not, and the writer's survives a reboot.
        rdsService.createDbInstance("reader", "aurora-mysql", "8.0.mysql_aurora.3.05.2", null, null, null,
                "db.r6g.large", 0, false, "reader-params", null, "app-cluster");
        rdsService.rebootDbCluster("app-cluster", "us-east-1");
        verify(containerManager, times(2)).tryStart(eq(cluster.getDbClusterArn()), eq("app-cluster"),
                any(), any(), any(), any(), any(), any(), any(), eq(writerLayered));
        verify(containerManager, times(3))
                .tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void auroraWriterWithoutOverridesDoesNotRestartTheClusterEngine() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("cont-id", "id", "localhost", 3306));
        rdsService.createDbParameterGroup("writer-params", "aurora-mysql8.0", "writer");
        rdsService.createDbCluster("app-cluster", "aurora-mysql",
                "8.0.mysql_aurora.3.05.2", "admin", "password", null, false, null);

        rdsService.createDbInstance("writer", "aurora-mysql", "8.0.mysql_aurora.3.05.2", null, null, null,
                "db.r6g.large", 0, false, "writer-params", null, "app-cluster");

        verify(containerManager, times(1))
                .tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(containerManager, never()).stop(any());
    }

    @Test
    void rebootingTheAuroraWriterRestartsTheClusterEngineWithItsGroupsAndAReaderRebootDoesNot() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("cont-id", "id", "localhost", 3306));
        rdsService.createDbClusterParameterGroup("app-cluster-params", "aurora-mysql8.0", "app");
        rdsService.createDbParameterGroup("writer-params", "aurora-mysql8.0", "writer");
        rdsService.modifyDbParameterGroup("writer-params", Map.of("max_connections", "800"));
        DbCluster cluster = rdsService.createDbCluster("app-cluster", "aurora-mysql",
                "8.0.mysql_aurora.3.05.2", "admin", "password", null, false, "app-cluster-params");
        rdsService.createDbInstance("writer", "aurora-mysql", "8.0.mysql_aurora.3.05.2", null, null, null,
                "db.r6g.large", 0, false, "writer-params", null, "app-cluster");
        rdsService.createDbInstance("reader", "aurora-mysql", "8.0.mysql_aurora.3.05.2", null, null, null,
                "db.r6g.large", 0, false, null, null, "app-cluster");
        clearInvocations(containerManager);

        rdsService.rebootDbInstance("reader");
        verify(containerManager, never())
                .tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        rdsService.modifyDbClusterParameterGroup("app-cluster-params", Map.of("slow_query_log", "1"));
        DbInstance rebooted = rdsService.rebootDbInstance("writer");

        verify(containerManager).stop(any());
        verify(containerManager).tryStart(eq(cluster.getDbClusterArn()), eq("app-cluster"),
                any(), any(), any(), any(), any(), any(), any(),
                eq(Map.of("max_connections", "800", "slow_query_log", "1")));
        assertEquals(DbInstanceStatus.AVAILABLE, rebooted.getStatus());
        assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbInstance("reader").getStatus());
    }

    @Test
    void aClusterMemberSharesItsClusterDatabaseRefusingItsParameterGroup() {
        rdsService.createDbInstance("app-db", "mysql", "8.0.36", "admin", "password", "app",
                "db.t3.micro", 20, false, null, null, null);
        DbCluster cluster = rdsService.createDbCluster("app-cluster", "aurora-mysql",
                "8.0.mysql_aurora.3.05.2", "admin", "password", null, false, null);
        rdsService.createDbInstance("writer", "aurora-mysql", "8.0.mysql_aurora.3.05.2", null, null, null,
                "db.r6g.large", 0, false, null, null, "app-cluster");
        DbInstance standalone = rdsService.getDbInstance("app-db");
        DbInstance member = rdsService.getDbInstance("writer");
        assertFalse(rdsService.databaseRefusedParameterGroup(standalone));

        when(containerManager.refusedParameterGroup(cluster.getDbClusterArn())).thenReturn(true);

        assertTrue(rdsService.databaseRefusedParameterGroup(member));
        assertFalse(rdsService.databaseRefusedParameterGroup(standalone));
        when(containerManager.refusedParameterGroup(standalone.getDbInstanceArn())).thenReturn(true);
        assertTrue(rdsService.databaseRefusedParameterGroup(standalone));
    }

    @Test
    void modifyDbInstanceSwitchesTheParameterGroupTheEngineRunsWithAfterAReboot() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("cont-id", "app-db", "localhost", 3306));
        rdsService.createDbParameterGroup("old-params", "mysql8.0", "old");
        rdsService.modifyDbParameterGroup("old-params", Map.of("max_connections", "300"));
        rdsService.createDbParameterGroup("new-params", "mysql8.0", "new");
        rdsService.modifyDbParameterGroup("new-params", Map.of("max_connections", "600"));
        rdsService.createDbInstance("app-db", "mysql", "8.0.36", "admin", "password", "app",
                "db.t3.micro", 20, false, "old-params", null, null);

        DbInstance modified = rdsService.modifyDbInstance("app-db", null, null, null, null, null,
                "us-east-1", null, DbInstanceSettings.unchanged(), null,
                DbInstanceScalingChanges.unchanged(), null, "new-params");
        assertEquals("new-params", modified.getParameterGroupName());
        assertEquals("new-params", rdsService.getDbInstance("app-db").getParameterGroupName());

        rdsService.rebootDbInstance("app-db");
        verify(containerManager).tryStart(eq("arn:aws:rds:us-east-1:123456789012:db:app-db"), eq("app-db"),
                any(), any(), eq(DatabaseEngine.MYSQL), any(), any(), any(), any(),
                eq(Map.of("max_connections", "600")));
    }

    @Test
    void modifyDbInstanceRefusesAMissingOrMismatchedParameterGroupAndChangesNothing() {
        rdsService.createDbParameterGroup("pg-params", "postgres16", "pg");
        rdsService.createDbInstance("app-db", "mysql", "8.0.36", "admin", "password", "app",
                "db.t3.micro", 20, false, null, null, null);

        AwsException missing = assertThrows(AwsException.class, () -> rdsService.modifyDbInstance(
                "app-db", null, null, null, null, null, "us-east-1", null, DbInstanceSettings.unchanged(),
                null, DbInstanceScalingChanges.unchanged(), true, "no-such-params"));
        assertEquals("DBParameterGroupNotFound", missing.getErrorCode());
        AwsException mismatched = assertThrows(AwsException.class, () -> rdsService.modifyDbInstance(
                "app-db", null, null, null, null, null, "us-east-1", null, DbInstanceSettings.unchanged(),
                null, DbInstanceScalingChanges.unchanged(), true, "pg-params"));
        assertEquals("InvalidParameterCombination", mismatched.getErrorCode());

        DbInstance unchanged = rdsService.getDbInstance("app-db");
        assertNull(unchanged.getParameterGroupName());
        assertFalse(unchanged.isDeletionProtection());
    }

    @Test
    void modifyDbClusterSwitchesTheClusterParameterGroupTheEngineRunsWithAfterAReboot() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("cont-id", "id", "localhost", 3306));
        rdsService.createDbClusterParameterGroup("new-cluster-params", "aurora-mysql8.0", "new");
        rdsService.modifyDbClusterParameterGroup("new-cluster-params", Map.of("max_connections", "700"));
        DbCluster cluster = rdsService.createDbCluster("app-cluster", "aurora-mysql",
                "8.0.mysql_aurora.3.05.2", "admin", "password", null, false, null);

        DbCluster modified = rdsService.modifyDbCluster("app-cluster", null, null, null, null, null,
                null, null, "new-cluster-params", "us-east-1");
        assertEquals("new-cluster-params", modified.getParameterGroupName());
        assertEquals("new-cluster-params", rdsService.getDbCluster("app-cluster").getParameterGroupName());

        rdsService.rebootDbCluster("app-cluster", "us-east-1");
        verify(containerManager).tryStart(eq(cluster.getDbClusterArn()), eq("app-cluster"),
                any(), any(), any(), any(), any(), any(), any(), eq(Map.of("max_connections", "700")));
    }

    @Test
    void modifyDbClusterRefusesAMissingOrMismatchedClusterParameterGroupAndChangesNothing() {
        rdsService.createDbClusterParameterGroup("pg-cluster-params", "aurora-postgresql16", "pg");
        rdsService.createDbCluster("app-cluster", "aurora-mysql",
                "8.0.mysql_aurora.3.05.2", "admin", "password", null, false, null);

        AwsException missing = assertThrows(AwsException.class, () -> rdsService.modifyDbCluster(
                "app-cluster", "NewPassword1!", null, null, null, null, null, null,
                "no-such-params", "us-east-1"));
        assertEquals("DBClusterParameterGroupNotFound", missing.getErrorCode());
        AwsException mismatched = assertThrows(AwsException.class, () -> rdsService.modifyDbCluster(
                "app-cluster", "NewPassword1!", null, null, null, null, null, null,
                "pg-cluster-params", "us-east-1"));
        assertEquals("InvalidParameterCombination", mismatched.getErrorCode());

        DbCluster unchanged = rdsService.getDbCluster("app-cluster");
        assertNull(unchanged.getParameterGroupName());
        assertEquals("password", unchanged.getMasterPassword());
    }

    @Test
    void standaloneInstanceContainerRunsWithItsDbParameterGroup() {
        rdsService.createDbParameterGroup("app-params", "mysql8.0", "app");
        rdsService.modifyDbParameterGroup("app-params", Map.of("max_connections", "300"));

        rdsService.createDbInstance("app-db", "mysql", "8.0.36", "admin", "password", "app",
                "db.t3.micro", 20, false, "app-params", null, null);

        verify(containerManager).tryStart(eq("arn:aws:rds:us-east-1:123456789012:db:app-db"), eq("app-db"),
                any(), any(), eq(DatabaseEngine.MYSQL), any(), any(), any(), any(),
                eq(Map.of("max_connections", "300")));
    }

    @Test
    void containerWithoutAParameterGroupStartsWithNoOverrides() {
        rdsService.createDbInstance("plain-db", "mysql", "8.0.36", "admin", "password", "app",
                "db.t3.micro", 20, false, null, null, null);

        verify(containerManager).tryStart(eq("arn:aws:rds:us-east-1:123456789012:db:plain-db"), eq("plain-db"),
                any(), any(), eq(DatabaseEngine.MYSQL), any(), any(), any(), any(), eq(Map.of()));
    }

    @Test
    void configuredPostgresImageIsNotRewrittenForRequestedEngineVersion() {
        when(rdsConfig.defaultPostgresImage()).thenReturn(Optional.of("postgres:16.14-alpine3.23"));

        rdsService.createDbCluster("cluster1", "postgres", "16.3",
                "admin", "password", "dbname", false, null);

        verify(containerManager).tryStart(
                eq("arn:aws:rds:us-east-1:123456789012:cluster:cluster1"), eq("cluster1"),
                any(), any(), eq(DatabaseEngine.POSTGRES),
                eq("postgres:16.14-alpine3.23"), eq("admin"), eq("password"), eq("dbname"), any());
    }

    @Test
    void explicitlyConfiguredDefaultPostgresImageIsNotRewritten() {
        when(rdsConfig.defaultPostgresImage())
                .thenReturn(Optional.of(EmulatorConfig.RdsServiceConfig.DEFAULT_POSTGRES_IMAGE));

        rdsService.createDbCluster("cluster1", "postgres", "18.1",
                "admin", "password", "dbname", false, null);

        verify(containerManager).tryStart(
                eq("arn:aws:rds:us-east-1:123456789012:cluster:cluster1"), eq("cluster1"),
                any(), any(), eq(DatabaseEngine.POSTGRES),
                eq(EmulatorConfig.RdsServiceConfig.DEFAULT_POSTGRES_IMAGE),
                eq("admin"), eq("password"), eq("dbname"), any());
    }

    @Test
    void dbInstanceTagsRoundTripAndMutateByArn() {
        DbInstance instance = rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, false, null,
                Map.of("example:ClusterId", "cluster-a"));

        assertEquals(Map.of("example:ClusterId", "cluster-a"),
                rdsService.listTagsForResource(instance.getDbInstanceArn()));

        rdsService.addTagsToResource(instance.getDbInstanceArn(), Map.of("Name", "mydb"));
        assertEquals(Map.of("example:ClusterId", "cluster-a", "Name", "mydb"),
                rdsService.listTagsForResource(instance.getDbInstanceArn()));

        rdsService.removeTagsFromResource(instance.getDbInstanceArn(), List.of("Name"));
        assertEquals(Map.of("example:ClusterId", "cluster-a"),
                rdsService.listTagsForResource(instance.getDbInstanceArn()));
    }

    @Test
    void dbInstanceEndpointUsesResolvedProxyHost() {
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.resolve()).thenReturn("floci.local");
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), null, dockerHostResolver, null);

        DbInstance instance = service.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        assertEquals("floci.local", instance.getEndpoint().address());
    }

    @Test
    void dbProxyEndpointUsesConfiguredEndpointHostOnCreateAndRestore() {
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(dockerHostResolver.resolve()).thenReturn("floci.local");
        when(config.services().rds().endpointHost()).thenReturn(Optional.of("db.local"));
        StorageBackend<String, DbProxy> proxies = new InMemoryStorage<>();
        StorageBackend<String, DbProxyTargetGroup> proxyTargetGroups = new InMemoryStorage<>();
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), null, dockerHostResolver,
                proxies, proxyTargetGroups);

        DbProxy created = service.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertEquals("db.local", created.getEndpoint());

        RdsService restarted = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), null, dockerHostResolver,
                proxies, proxyTargetGroups);
        restarted.restorePersistedRuntime();

        assertEquals("db.local", restarted.getDbProxy("app-proxy").getEndpoint());
    }

    @Test
    void dbInstanceEndpointUsesPublishedProxyPort() {
        CurrentContainerNetworkResolver currentContainerNetworkResolver = mock(CurrentContainerNetworkResolver.class);
        when(config.services().rds().endpointHost()).thenReturn(Optional.of("localhost"));
        when(currentContainerNetworkResolver.resolvePublishedPort(7000)).thenReturn(OptionalInt.of(49173));
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), null, null, currentContainerNetworkResolver);

        DbInstance instance = service.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        assertEquals("localhost", instance.getEndpoint().address());
        assertEquals(49173, instance.getEndpoint().port());
        assertEquals(7000, instance.getProxyPort());
        ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), eq(7000), any(), anyInt(),
                any(), any(), any(), any(), any(), binding.capture());
        assertEquals(new RdsProxyBinding("localhost", 49173, "us-east-1", "123456789012",
                instance.getDbiResourceId(), true), binding.getValue());
    }

    @ParameterizedTest
    @CsvSource({"false,7000", "true,49173"})
    void iamBindingUsesStoredEndpointWhenPublishedPortLookupChanges(boolean mapped, int advertisedPort) {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(config.services().rds().endpointHost()).thenReturn(Optional.of("localhost"));
        when(resolver.resolvePublishedPort(7000)).thenReturn(
                mapped ? OptionalInt.of(49173) : OptionalInt.empty(), OptionalInt.of(49174));
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), null, null, resolver);

        DbInstance instance = service.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro", 20, true, null, null, null);

        ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), eq(7000), any(), anyInt(),
                any(), any(), any(), any(), any(), binding.capture());
        assertEquals(advertisedPort, instance.getEndpoint().port());
        assertEquals(new RdsProxyBinding(instance.getEndpoint().address(), instance.getEndpoint().port(),
                "us-east-1", "123456789012", instance.getDbiResourceId(), true), binding.getValue());
        verify(resolver).resolvePublishedPort(7000);
    }

    @ParameterizedTest
    @CsvSource({"false,7000", "true,49173"})
    void clusterIamBindingUsesStoredEndpointWhenPublishedPortLookupChanges(boolean mapped, int advertisedPort) {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(config.services().rds().endpointHost()).thenReturn(Optional.of("localhost"));
        when(resolver.resolvePublishedPort(7000)).thenReturn(
                mapped ? OptionalInt.of(49173) : OptionalInt.empty(), OptionalInt.of(49174));
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), null, null, resolver);

        DbCluster cluster = service.createDbCluster("cluster", "aurora-postgresql", "16.3",
                "admin", "password", "app", true, null);

        ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), eq(7000), any(), anyInt(),
                any(), any(), any(), any(), any(), binding.capture());
        assertEquals(advertisedPort, cluster.getEndpoint().port());
        assertEquals(new RdsProxyBinding(cluster.getEndpoint().address(), cluster.getEndpoint().port(),
                "us-east-1", "123456789012", cluster.getDbClusterResourceId(), true), binding.getValue());
        verify(resolver).resolvePublishedPort(7000);
    }

    @ParameterizedTest
    @CsvSource({"postgres,POSTGRESQL,5432", "mysql,MYSQL,3306"})
    void dbProxyIamBindingUsesEachListenerPort(String engine, String family, int defaultPort) {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(config.services().rds().endpointHost()).thenReturn(Optional.of("localhost"));
        when(resolver.resolvePublishedPort(anyInt())).thenReturn(OptionalInt.of(49173));
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), null, null, resolver);
        DbInstance target = service.createDbInstance("mydb", engine, null,
                "admin", "password", "app", "db.t3.micro", 20,
                true, null, null, null);
        DbProxy first = service.createDbProxy("proxy-a", family, true, true, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxy second = service.createDbProxy("proxy-b", family, true, true, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        clearInvocations(proxyManager, resolver);

        for (DbProxy proxy : List.of(first, second)) {
            service.registerDbProxyTargets(proxy.getDbProxyName(), null,
                    List.of(), List.of("mydb"), 90, 40);
            ArgumentCaptor<RdsProxyBinding> binding = ArgumentCaptor.forClass(RdsProxyBinding.class);
            verify(proxyManager).startProxy(
                    any(), eq(target.getDbInstanceArn()), any(), anyBoolean(),
                    eq(proxy.getProxyPort()), any(), anyInt(), any(), any(), any(), any(), any(),
                    binding.capture(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
            assertEquals(proxy.getEndpointHost(), proxy.getEndpoint());
            assertEquals(new RdsProxyBinding(proxy.getEndpointHost(), proxy.getProxyPort(), "us-east-1",
                    "123456789012", proxy.getDbProxyResourceId(), true), binding.getValue());
            clearInvocations(proxyManager);
            service.modifyDbProxy(proxy.getDbProxyName(), null, PROXY_AUTH, null, null, null,
                    null, null, null, "us-east-1");
            verify(proxyManager).startProxy(
                    any(), eq(target.getDbInstanceArn()), any(), eq(false),
                    eq(proxy.getProxyPort()), any(), anyInt(), any(), any(), any(), any(), any(),
                    binding.capture(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
            assertEquals(new RdsProxyBinding(proxy.getEndpointHost(), proxy.getProxyPort(), "us-east-1",
                    "123456789012", proxy.getDbProxyResourceId(), true), binding.getValue());
            clearInvocations(proxyManager);
        }
        assertEquals(defaultPort, first.getProxyPort());
        assertNotEquals(defaultPort, second.getProxyPort());
        verifyNoInteractions(resolver);
    }

    @Test
    void createDbInstanceWithManagedMasterPasswordCreatesSecret() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!db-secret");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq("kms-key-1"), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);

        DbInstance instance = service.createDbInstance("mydb", "postgres", "13",
                "admin", null, "dbname", "db.t3.micro",
                20, true, null, null, null, true, "kms-key-1");

        assertEquals("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!db-secret", instance.getMasterUserSecretArn());
        assertEquals("active", instance.getMasterUserSecretStatus());
        assertEquals("kms-key-1", instance.getMasterUserSecretKmsKeyId());
        assertNotNull(instance.getMasterPassword());
        assertTrue(instance.getMasterPassword().startsWith("floci-"));

        ArgumentCaptor<String> secretName = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> secretString = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Secret.Tag>> secretTags = ArgumentCaptor.forClass(List.class);
        verify(secretsManager).createSecret(secretName.capture(), secretString.capture(), eq(null), any(),
                eq("kms-key-1"), secretTags.capture(), eq("rds"), eq("us-east-1"));
        assertTrue(secretName.getValue().startsWith("rds!db-"));
        assertTrue(secretString.getValue().contains("\"username\":\"admin\""));
        assertTrue(secretString.getValue().contains("\"password\":\"" + instance.getMasterPassword() + "\""));
        assertTrue(secretString.getValue().contains("\"dbInstanceIdentifier\":\"mydb\""));

        // AWS marks the secret it manages with both of these tags, alongside OwningService.
        assertTrue(secretTags.getValue().contains(
                new Secret.Tag("aws:secretsmanager:owningService", "rds")));
        assertTrue(secretTags.getValue().contains(
                new Secret.Tag("aws:rds:primaryDBInstanceArn", instance.getDbInstanceArn())));
    }

    @Test
    void deleteDbInstanceDeletesManagedMasterPasswordSecret() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!db-secret";
        secret.setArn(secretArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        service.createDbInstance("mydb", "postgres", "13",
                "admin", null, "dbname", "db.t3.micro",
                20, true, null, null, null, true, null);

        service.deleteDbInstance("mydb");

        verify(secretsManager).deleteSecret(secretArn, null, true, "us-east-1");
        assertEquals(0, service.listDbInstances(null).size());
    }

    @Test
    void deleteDbInstanceCompletesWhenManagedSecretHasReplicas() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<Secret>create(eq("secretsmanager"), any(), any()))
                .thenReturn(AccountAwareStorageBackend.inMemory("123456789012"));
        EmulatorConfig.SecretsManagerServiceConfig secretsConfig = mock(EmulatorConfig.SecretsManagerServiceConfig.class);
        when(config.services().secretsmanager()).thenReturn(secretsConfig);
        when(secretsConfig.defaultRecoveryWindowDays()).thenReturn(30);
        SecretsManagerService secretsManager = new SecretsManagerService(
                factory, config, regionResolver, null, JacksonConfig.jsonMapper(), null);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        DbInstance instance = service.createDbInstance("replicated-secret-db", "postgres", "13",
                "admin", null, "dbname", "db.t3.micro",
                20, true, null, null, null, true, null);
        String secretArn = instance.getMasterUserSecretArn();
        secretsManager.replicateSecretToRegions(secretArn,
                List.of(new SecretsManagerService.ReplicaRegion("us-west-2", null)), false, "us-east-1");
        clearInvocations(containerManager, proxyManager);

        service.deleteDbInstance("replicated-secret-db");

        assertTrue(service.listDbInstances(null).isEmpty());
        verify(containerManager).stop(any());
        verify(containerManager).removeVolume(any(), any(), any());
        verify(proxyManager).stopProxy(any());
        assertNotNull(secretsManager.getSecretValue(secretArn, null, null, "us-east-1"));
        assertNotNull(secretsManager.describeSecret(secretArn, "us-east-1").getReplicationStatus());
    }

    @Test
    void deleteDbInstanceCompletesWhenSecretCleanupFails() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!db-secret";
        secret.setArn(secretArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        service.createDbInstance("mydb", "postgres", "13",
                "admin", null, "dbname", "db.t3.micro",
                20, true, null, null, null, true, null);

        when(secretsManager.deleteSecret(secretArn, null, true, "us-east-1"))
                .thenThrow(new IllegalStateException("Secret cleanup unavailable"));

        service.deleteDbInstance("mydb");

        verify(secretsManager).deleteSecret(secretArn, null, true, "us-east-1");
        assertTrue(service.listDbInstances(null).isEmpty());
    }

    @Test
    void deleteDbInstanceToleratesAlreadyMissingManagedSecret() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!db-secret";
        secret.setArn(secretArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        service.createDbInstance("mydb", "postgres", "13",
                "admin", null, "dbname", "db.t3.micro",
                20, true, null, null, null, true, null);

        when(secretsManager.deleteSecret(secretArn, null, true, "us-east-1"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Secret already removed", 400));

        service.deleteDbInstance("mydb");

        verify(secretsManager).deleteSecret(secretArn, null, true, "us-east-1");
        assertEquals(0, service.listDbInstances(null).size());
    }

    @Test
    void deleteDbInstanceDoesNotDeleteSecretsForUnmanagedPassword() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        service.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, true, null, null, null);

        service.deleteDbInstance("mydb");

        verify(secretsManager, never()).deleteSecret(any(), any(), anyBoolean(), any());
        assertEquals(0, service.listDbInstances(null).size());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void defaultManagedKeyFailureLeavesCreateRetryable(boolean cluster, boolean mock) {
        when(config.services().rds().mock()).thenReturn(mock);
        when(rdsConfig.proxyMaxPort()).thenReturn(7000);
        doThrow(new AwsException("NotFoundException", "Key not found", 404))
                .when(kmsService).describeKey("alias/aws/secretsmanager", "us-east-1");
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        Runnable create = () -> {
            if (cluster) {
                service.createDbCluster("mydb", "aurora-postgresql", "16.3",
                        "admin", null, "dbname", false, null, null, null, false, "us-east-1",
                        null, null, null, true, null);
            } else {
                service.createDbInstance("mydb", "postgres", "13", "admin", null,
                        "dbname", "db.t3.micro", 20, true, null, null, null, true, null);
            }
        };
        assertEquals("NotFoundException", assertThrows(AwsException.class, create::run).getErrorCode());
        verifyNoInteractions(secretsManager, containerManager, proxyManager);
        assertTrue(service.listDbInstances(null).isEmpty());
        assertTrue(service.listDbClusters(null).isEmpty());

        KmsKey key = new KmsKey();
        key.setArn("arn:aws:kms:us-east-1:123456789012:key/secrets-manager");
        doReturn(key).when(kmsService).describeKey("alias/aws/secretsmanager", "us-east-1");
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!retry");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        create.run();
        assertEquals(7000, cluster ? service.getDbCluster("mydb").getProxyPort()
                : service.getDbInstance("mydb").getProxyPort());
    }

    @Test
    void defaultManagedKeyFailureDoesNotModifyCluster() {
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), mock(SecretsManagerService.class));
        DbCluster cluster = rdsService.createDbCluster("cluster1", "postgres", "13",
                "admin", "original-password", "dbname", false, null);
        clearInvocations(containerManager, proxyManager);
        doThrow(new AwsException("NotFoundException", "Key not found", 404))
                .when(kmsService).describeKey("alias/aws/secretsmanager", "us-east-1");

        assertEquals("NotFoundException", assertThrows(AwsException.class, () ->
                rdsService.modifyDbCluster("cluster1", null, true,
                        null, null, null, true, null, "us-east-1")).getErrorCode());

        assertFalse(cluster.isIamDatabaseAuthenticationEnabled());
        assertNull(cluster.getMasterUserSecretArn());
        verifyNoInteractions(containerManager, proxyManager);
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,true,false", "true,false,false", "true,true,false",
            "false,false,true", "false,true,true", "true,false,true", "true,true,true"})
    void startupRecoversLegacyManagedKeyMetadata(boolean cluster, boolean list, boolean customKey) {
        regionResolver = new RegionResolver("cn-north-1", "222222222222");
        when(config.services().rds().mock()).thenReturn(true);
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws-cn:secretsmanager:cn-north-1:222222222222:secret:rds!legacy");
        String expectedKey = "arn:aws-cn:kms:cn-north-1:222222222222:key/"
                + (customKey ? "customer" : "secrets-manager");
        secret.setKmsKeyId(customKey ? expectedKey : null);
        KmsKey key = new KmsKey();
        key.setArn(expectedKey);
        doReturn(key).when(kmsService).describeKey("alias/aws/secretsmanager", "cn-north-1");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq("stored-key"), any(), eq("rds"), any()))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        DbInstance instance = null;
        DbCluster databaseCluster = null;
        if (cluster) {
            databaseCluster = service.createDbCluster("legacy", "aurora-postgresql", "16.3",
                    "admin", null, "dbname", false, null, null, null, false, "cn-north-1",
                    null, null, null, true, "stored-key");
        } else {
            instance = service.createDbInstance("legacy", "postgres", "13", "admin", null,
                    "dbname", "db.t3.micro", 20, true, null, null, null, true, "stored-key");
        }
        clearInvocations(secretsManager, kmsService);
        service.backfillManagedSecretOwnership();
        clearInvocations(secretsManager);
        assertEquals("stored-key", readManagedSecretKey(service, cluster, list));
        verifyNoInteractions(secretsManager, kmsService);
        if (cluster) {
            databaseCluster.setMasterUserSecretKmsKeyId(null);
        } else {
            instance.setMasterUserSecretKmsKeyId(null);
        }
        doThrow(new AwsException("ResourceNotFoundException", "Temporarily unavailable", 400))
                .when(secretsManager).describeSecret(secret.getArn(), "cn-north-1");
        service.backfillManagedSecretOwnership();
        assertNull(readManagedSecretKey(service, cluster, list));
        assertNull(cluster ? databaseCluster.getMasterUserSecretKmsKeyId() : instance.getMasterUserSecretKmsKeyId());
        doReturn(secret).when(secretsManager).describeSecret(secret.getArn(), "cn-north-1");
        clearInvocations(secretsManager, kmsService);

        service.backfillManagedSecretOwnership();
        assertEquals(expectedKey, readManagedSecretKey(service, cluster, list));
        assertEquals(expectedKey, readManagedSecretKey(service, cluster, !list));
        assertEquals(secret.getArn(), cluster ? databaseCluster.getMasterUserSecretArn() : instance.getMasterUserSecretArn());
        verify(secretsManager).describeSecret(secret.getArn(), "cn-north-1");
        if (customKey) {
            verifyNoInteractions(kmsService);
        } else {
            verify(kmsService).describeKey("alias/aws/secretsmanager", "cn-north-1");
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void managedSecretReadsDoNotWaitForProvisioning(boolean cluster, boolean list) throws Exception {
        when(config.services().rds().mock()).thenReturn(true);
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!legacy");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq("stored-key"), any(), eq("rds"), any()))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                AccountAwareStorageBackend.inMemory("123456789012"),
                AccountAwareStorageBackend.inMemory("123456789012"),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        if (cluster) {
            service.createDbCluster("legacy", "aurora-postgresql", "16.3",
                    "admin", null, "dbname", false, null, null, null, false, "us-east-1",
                    null, null, null, true, "stored-key").setMasterUserSecretKmsKeyId(null);
        } else {
            service.createDbInstance("legacy", "postgres", "13", "admin", null,
                    "dbname", "db.t3.micro", 20, true, null, null, null, true, "stored-key")
                    .setMasterUserSecretKmsKeyId(null);
        }
        clearInvocations(secretsManager, kmsService);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            synchronized (service) {
                Future<String> read = executor.submit(() -> readManagedSecretKey(service, cluster, list));
                assertNull(read.get(5, TimeUnit.SECONDS));
            }
        }
        verifyNoInteractions(secretsManager, kmsService);
    }

    private String readManagedSecretKey(RdsService service, boolean cluster, boolean list) {
        if (cluster) {
            return (list ? service.listDbClusters(null).iterator().next() : service.getDbCluster("legacy"))
                    .getMasterUserSecretKmsKeyId();
        }
        return (list ? service.listDbInstances(null).iterator().next() : service.getDbInstance("legacy"))
                .getMasterUserSecretKmsKeyId();
    }

    @Test
    void createDbClusterWithManagedMasterPasswordCreatesSecret() {
        when(config.services().rds().mock()).thenReturn(true);
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-ABC");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq("kms-key-1"), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);

        DbCluster cluster = service.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "omni_admin", null, "omni", false, null, null, null, false, "us-east-1",
                0.5, 1.0, null, true, "kms-key-1");

        assertEquals("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-ABC",
                cluster.getMasterUserSecretArn());
        assertEquals("active", cluster.getMasterUserSecretStatus());
        assertEquals("kms-key-1", cluster.getMasterUserSecretKmsKeyId());
        assertNotNull(cluster.getMasterPassword());
        assertTrue(cluster.getMasterPassword().startsWith("floci-"));

        ArgumentCaptor<String> secretName = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> secretString = ArgumentCaptor.forClass(String.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Secret.Tag>> secretTags = ArgumentCaptor.forClass(List.class);
        verify(secretsManager).createSecret(secretName.capture(), secretString.capture(), eq(null), any(),
                eq("kms-key-1"), secretTags.capture(), eq("rds"), eq("us-east-1"));
        assertTrue(secretName.getValue().startsWith("rds!cluster-"));
        assertTrue(secretString.getValue().contains("\"username\":\"omni_admin\""));
        assertTrue(secretString.getValue().contains("\"password\":\"" + cluster.getMasterPassword() + "\""));
        assertTrue(secretString.getValue().contains("\"dbClusterIdentifier\":\"cluster1\""));

        assertTrue(secretTags.getValue().contains(
                new Secret.Tag("aws:secretsmanager:owningService", "rds")));
        assertTrue(secretTags.getValue().contains(
                new Secret.Tag("aws:rds:primaryDBClusterArn", cluster.getDbClusterArn())));
    }

    @Test
    void createDbClusterRollsBackManagedSecretWhenProxyStartupFails() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-RB";
        secret.setArn(secretArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        doThrow(new IllegalStateException("proxy down"))
                .when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);

        assertThrows(IllegalStateException.class, () -> service.createDbCluster(
                "cluster1", "aurora-postgresql", "16.3",
                "admin", null, "omni", false, null, null, null, false, "us-east-1",
                null, null, null, true, null));

        verify(secretsManager).deleteSecret(eq(secretArn), any(), anyBoolean(), eq("us-east-1"));
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,16.3,true", "aurora-mysql,8.0,true",
            "aurora-postgresql,16.3,false", "aurora-mysql,8.0,false"})
    void replicatedClusterOptOutPreservesCredentials(String engine, String version, boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        SecretsManagerService secrets = realSecretsForOptOut();
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        DbCluster cluster = service.createDbCluster("optout", engine, version,
                "admin", null, "dbname", false, null, null, null, false, "us-east-1",
                null, null, null, true, null);
        String oldPassword = cluster.getMasterPassword();
        String arn = cluster.getMasterUserSecretArn();
        String key = cluster.getMasterUserSecretKmsKeyId();
        DbInstance member = service.createDbInstance("optout-member", engine, version,
                null, null, "dbname", "db.r5.large", 20, false, null, null, "optout");
        secrets.replicateSecretToRegions(arn,
                List.of(new SecretsManagerService.ReplicaRegion("us-west-2", null)), false, "us-east-1");
        String secretValue = secrets.getSecretValue(arn, null, null, "us-east-1").getSecretString();
        clearInvocations(containerManager, proxyManager);

        DbCluster modified = service.modifyDbCluster("optout", "replacement-password", true,
                null, null, null, false, null, "us-east-1");

        assertAll(
                () -> assertEquals(oldPassword, modified.getMasterPassword()),
                () -> assertTrue(modified.isIamDatabaseAuthenticationEnabled()),
                () -> assertEquals(oldPassword, member.getMasterPassword()),
                () -> assertEquals(arn, modified.getMasterUserSecretArn()),
                () -> assertEquals("active", modified.getMasterUserSecretStatus()),
                () -> assertEquals(key, modified.getMasterUserSecretKmsKeyId()),
                () -> assertEquals(secretValue, secrets.getSecretValue(arn, null, null, "us-east-1").getSecretString()),
                () -> verify(containerManager, never()).rotateMasterPassword(any(), any(), any(), any(), any(), any()),
                () -> verify(proxyManager, never()).updateMasterPassword(any(), any()));
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,16.3", "aurora-mysql,8.0"})
    void clusterOptOutRotationFailureRetainsManagedSecret(String engine, String version) {
        SecretsManagerService secrets = realSecretsForOptOut();
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        DbCluster cluster = service.createDbCluster("optout-fail", engine, version,
                "admin", null, "dbname", false, null, null, null, false, "us-east-1",
                null, null, null, true, null);
        String oldPassword = cluster.getMasterPassword();
        String arn = cluster.getMasterUserSecretArn();
        String key = cluster.getMasterUserSecretKmsKeyId();
        String secretValue = secrets.getSecretValue(arn, null, null, "us-east-1").getSecretString();
        doThrow(new IllegalStateException("backend rotation failed"))
                .when(containerManager).rotateMasterPassword(any(), any(), any(), any(), any(), any());
        clearInvocations(proxyManager);

        assertThrows(IllegalStateException.class, () -> service.modifyDbCluster("optout-fail",
                "replacement-password", null, null, null, null, false, null, "us-east-1"));

        assertAll(
                () -> assertEquals(oldPassword, cluster.getMasterPassword()),
                () -> assertEquals(arn, cluster.getMasterUserSecretArn()),
                () -> assertEquals("active", cluster.getMasterUserSecretStatus()),
                () -> assertEquals(key, cluster.getMasterUserSecretKmsKeyId()),
                () -> assertEquals(secretValue, secrets.getSecretValue(arn, null, null, "us-east-1").getSecretString()),
                () -> verify(proxyManager, never()).updateMasterPassword(any(), any()));
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,16.3,true", "aurora-mysql,8.0,true",
            "aurora-postgresql,16.3,false", "aurora-mysql,8.0,false"})
    void clusterOptOutRetryDeletesSecretAfterReplicationRemoved(String engine, String version, boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        SecretsManagerService secrets = realSecretsForOptOut();
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        DbCluster cluster = service.createDbCluster("optout-retry", engine, version,
                "admin", null, "dbname", false, null, null, null, false, "us-east-1",
                null, null, null, true, null);
        String arn = cluster.getMasterUserSecretArn();
        String oldPassword = cluster.getMasterPassword();
        DbInstance member = service.createDbInstance("retry-member", engine, version,
                null, null, "dbname", "db.r5.large", 20, false, null, null, "optout-retry");
        secrets.replicateSecretToRegions(arn,
                List.of(new SecretsManagerService.ReplicaRegion("us-west-2", null)), false, "us-east-1");
        service.modifyDbCluster("optout-retry", "replacement-password", null,
                null, null, null, false, null, "us-east-1");
        secrets.removeRegionsFromReplication(arn, List.of("us-west-2"), "us-east-1");

        DbCluster modified = service.modifyDbCluster("optout-retry", "replacement-password", null,
                null, null, null, false, null, "us-east-1");

        assertAll(
                () -> assertNull(modified.getMasterUserSecretArn()),
                () -> assertNull(modified.getMasterUserSecretStatus()),
                () -> assertNull(modified.getMasterUserSecretKmsKeyId()),
                () -> assertEquals("replacement-password", modified.getMasterPassword()),
                () -> assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                        () -> secrets.getSecretValue(arn, null, null, "us-east-1")).getErrorCode()));
        if (!mockMode) {
            assertEquals("replacement-password", member.getMasterPassword());
            verify(containerManager).rotateMasterPassword(cluster.getDockerVolumeName(), cluster.getContainerId(),
                    cluster.getEngine(), cluster.getMasterUsername(), oldPassword, "replacement-password");
            verify(proxyManager).updateMasterPassword("rds-resource:" + cluster.getDbClusterArn(), "replacement-password");
            verify(proxyManager).updateMasterPassword("rds-resource:" + member.getDbInstanceArn(), "replacement-password");
        }
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,16.3,true", "aurora-mysql,8.0,true",
            "aurora-postgresql,16.3,false", "aurora-mysql,8.0,false"})
    void clusterOptOutWithoutSecretsManagerFailsBeforeChangingState(String engine, String version, boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        DbCluster cluster = rdsService.createDbCluster("missing-secrets", engine, version,
                "admin", "original-password", "dbname", false, null, null, null, false, "us-east-1");
        String arn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!missing-secrets";
        cluster.setMasterUserSecretArn(arn);
        cluster.setMasterUserSecretStatus("active");
        cluster.setMasterUserSecretKmsKeyId("managed-key");
        DbInstance member = rdsService.createDbInstance("missing-secrets-member", engine, version,
                null, null, "dbname", "db.r5.large", 20, false, null, null, "missing-secrets");
        clearInvocations(containerManager, proxyManager);

        AwsException error = assertThrows(AwsException.class, () -> rdsService.modifyDbCluster(
                "missing-secrets", "replacement-password", true, 0.5, 8.0, null,
                false, null, "us-east-1"));

        assertAll(
                () -> assertEquals("InvalidParameterCombination", error.getErrorCode()),
                () -> assertEquals(400, error.getHttpStatus()),
                () -> assertEquals("original-password", cluster.getMasterPassword()),
                () -> assertEquals("original-password", member.getMasterPassword()),
                () -> assertEquals(arn, cluster.getMasterUserSecretArn()),
                () -> assertEquals("active", cluster.getMasterUserSecretStatus()),
                () -> assertEquals("managed-key", cluster.getMasterUserSecretKmsKeyId()),
                () -> assertFalse(cluster.isIamDatabaseAuthenticationEnabled()),
                () -> assertNull(cluster.getServerlessV2MinCapacity()),
                () -> assertNull(cluster.getServerlessV2MaxCapacity()),
                () -> assertSame(cluster, rdsService.getDbCluster("missing-secrets", "us-east-1")),
                () -> verifyNoInteractions(containerManager, proxyManager));
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,16.3,true", "aurora-mysql,8.0,true",
            "aurora-postgresql,16.3,false", "aurora-mysql,8.0,false"})
    void unmanagedClusterPasswordChangeDoesNotRequireSecretsManager(String engine, String version, boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        DbCluster cluster = rdsService.createDbCluster("unmanaged-optout", engine, version,
                "admin", "original-password", "dbname", false, null, null, null, false, "us-east-1");
        clearInvocations(containerManager, proxyManager);

        rdsService.modifyDbCluster("unmanaged-optout", "replacement-password", true,
                null, null, null, false, null, "us-east-1");

        assertEquals("replacement-password", cluster.getMasterPassword());
        assertTrue(cluster.isIamDatabaseAuthenticationEnabled());
        assertNull(cluster.getMasterUserSecretArn());
        verify(containerManager, times(mockMode ? 0 : 1))
                .rotateMasterPassword(any(), any(), any(), any(), eq("original-password"), eq("replacement-password"));
    }

    private SecretsManagerService realSecretsForOptOut() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<Secret>create(eq("secretsmanager"), any(), any()))
                .thenReturn(AccountAwareStorageBackend.inMemory("123456789012"));
        EmulatorConfig.SecretsManagerServiceConfig secretsConfig = mock(EmulatorConfig.SecretsManagerServiceConfig.class);
        when(config.services().secretsmanager()).thenReturn(secretsConfig);
        when(secretsConfig.defaultRecoveryWindowDays()).thenReturn(30);
        return new SecretsManagerService(factory, config, regionResolver, null, JacksonConfig.jsonMapper(), null);
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,false", "aurora-postgresql,true",
            "aurora-mysql,false", "aurora-mysql,true"})
    void clusterMemberDoesNotCreateItsOwnManagedSecret(String engine, boolean mockMode) {
        when(config.services().rds().mock()).thenReturn(mockMode);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        Secret unexpected = new Secret();
        unexpected.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:unexpected-member");
        when(secrets.createSecret(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(unexpected);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secrets);
        service.createDbCluster("managed-member-cluster", engine, null,
                "clusteradmin", "ClusterPassword!", "dbname", false, null);
        clearInvocations(kmsService);
        DbInstance member = service.createDbInstance("managed-member", engine, null,
                null, null, "dbname", "db.r5.large", 20, false, null, null,
                "managed-member-cluster", true, null);
        assertEquals("clusteradmin", member.getMasterUsername());
        assertEquals("ClusterPassword!", member.getMasterPassword());
        assertNull(member.getMasterUserSecretArn());
        assertNull(member.getMasterUserSecretStatus());
        assertNull(member.getMasterUserSecretKmsKeyId());
        verifyNoInteractions(secrets, kmsService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"aurora-postgresql", "aurora-mysql"})
    void clusterMemberSecretFlagDoesNotRequireSecretsManager(String engine) {
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), (SecretsManagerService) null);
        service.createDbCluster("no-member-secrets", engine, null,
                "clusteradmin", "ClusterPassword!", "dbname", false, null);
        DbInstance member = assertDoesNotThrow(() -> service.createDbInstance("member-no-secrets", engine, null,
                null, null, "dbname", "db.r5.large", 20, false, null, null,
                "no-member-secrets", true, null));
        assertEquals("clusteradmin", member.getMasterUsername());
        assertEquals("ClusterPassword!", member.getMasterPassword());
        assertNull(member.getMasterUserSecretArn());
    }

    @Test
    void modifyDbClusterRekeysExistingManagedSecret() {
        when(config.services().rds().mock()).thenReturn(true);
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-RK";
        secret.setArn(secretArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq("kms-key-1"), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);
        service.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", null, "omni", false, null, null, null, false, "us-east-1",
                null, null, null, true, "kms-key-1");

        DbCluster cluster = service.modifyDbCluster("cluster1", null, null,
                null, null, null, true, "kms-key-2", "us-east-1");

        assertEquals("kms-key-2", cluster.getMasterUserSecretKmsKeyId());
        verify(secretsManager).updateSecret(eq(secretArn), any(), eq("kms-key-2"), eq("us-east-1"));
    }

    @Test
    void modifyDbClusterEnablingManagedMasterPasswordCreatesSecret() {
        when(config.services().rds().mock()).thenReturn(true);
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-MOD");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);
        service.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "omni", false, null);

        DbCluster cluster = service.modifyDbCluster("cluster1", null, null,
                null, null, null, true, null, "us-east-1");

        assertEquals("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-MOD",
                cluster.getMasterUserSecretArn());
        assertEquals("active", cluster.getMasterUserSecretStatus());
        verify(secretsManager).createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1"));
    }

    @Test
    void deleteDbClusterDeletesManagedMasterUserSecret() {
        when(config.services().rds().mock()).thenReturn(true);
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-DEL";
        secret.setArn(secretArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);
        service.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", null, "omni", false, null, null, null, false, "us-east-1",
                null, null, null, true, null);

        service.deleteDbCluster("cluster1", "us-east-1");

        verify(secretsManager).deleteSecret(eq(secretArn), any(), eq(true), eq("us-east-1"));
    }

    @Test
    void backfillMarksMasterUserSecretsOfPersistedClusters() {
        when(config.services().rds().mock()).thenReturn(true);
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-BF";
        secret.setArn(secretArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);
        service.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", null, "omni", false, null, null, null, false, "us-east-1",
                null, null, null, true, null);

        service.backfillManagedSecretOwnership();

        verify(secretsManager).markOwnedByService(secretArn, "rds");
    }

    @Test
    void backfillMarksMasterUserSecretsOfPersistedInstances() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        String secretArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!db-secret";
        secret.setArn(secretArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);

        service.createDbInstance("mydb", "postgres", "13",
                "admin", null, "dbname", "db.t3.micro",
                20, true, null, null, null, true, null);

        // An instance persisted by a floci that predates ownership tracking still names its
        // secret, which is what makes that secret managed — the name never is.
        service.backfillManagedSecretOwnership();

        verify(secretsManager).markOwnedByService(secretArn, "rds");
    }

    @Test
    void restorePersistedRuntimeRunsTheOwnershipBackfill() {
        // The lifecycle calls restorePersistedRuntime() after storageFactory.loadAll(), so the
        // backfill hangs off that rather than off its own StartupEvent observer, which would have
        // no ordering against the reload.
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret restored = new Secret();
        String restoredArn = "arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!db-secret";
        restored.setArn(restoredArn);
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(restored);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);

        DbInstance instance = service.createDbInstance("mydb", "postgres", "13",
                "admin", null, "dbname", "db.t3.micro",
                20, true, null, null, null, true, null);

        instance.setMasterUserSecretKmsKeyId(null);
        KmsKey key = new KmsKey();
        key.setArn("arn:aws:kms:us-east-1:123456789012:key/restored-default");
        when(secretsManager.describeSecret(restoredArn, "us-east-1")).thenReturn(restored);
        when(kmsService.describeKey("alias/aws/secretsmanager", "us-east-1"))
                .thenReturn(key);

        service.restorePersistedRuntime();

        assertEquals(key.getArn(), service.getDbInstance("mydb").getMasterUserSecretKmsKeyId());

        verify(secretsManager).markOwnedByService(restoredArn, "rds");
    }

    @Test
    void backfillDoesNotStopStartupWhenASecretCannotBeMarked() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!db-secret");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq(null), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        doThrow(new IllegalStateException("storage unavailable"))
                .when(secretsManager).markOwnedByService(any(), any());
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);

        service.createDbInstance("mydb", "postgres", "13",
                "admin", null, "dbname", "db.t3.micro",
                20, true, null, null, null, true, null);

        assertDoesNotThrow(() -> service.backfillManagedSecretOwnership());
    }

    @Test
    void backfillIgnoresInstancesWithoutAManagedSecret() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                secretsManager);

        service.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        service.backfillManagedSecretOwnership();

        verify(secretsManager, never()).markOwnedByService(any(), any());
    }

    @Test
    void createDbInstanceRejectsUnknownParameterGroup() {
        AwsException exception = assertThrows(AwsException.class, () -> rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, "does-not-exist", null, null));

        assertEquals("DBParameterGroupNotFound", exception.getErrorCode());
        assertEquals("DBParameterGroup not found: does-not-exist", exception.getMessage());
    }

    @Test
    void createDbInstanceRejectsIncompatibleParameterGroupFamily() {
        rdsService.createDbParameterGroup("pg1", "mysql8.0", "test group");

        AwsException exception = assertThrows(AwsException.class, () -> rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, "pg1", null, null));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
        assertEquals("Parameters that must not be used together were used together. Remove one of the conflicting parameters and try again.",
                exception.getMessage());
    }

    @Test
    void listDbInstancesIsCaseInsensitive() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        Collection<DbInstance> result = rdsService.listDbInstances("MYDB");
        assertEquals(1, result.size());
        assertEquals("mydb", result.iterator().next().getDbInstanceIdentifier());

        result = rdsService.listDbInstances("mydb");
        assertEquals(1, result.size());
    }

    @Test
    void listDbInstancesReturnsEmptyWhenNotFound() {
        Collection<DbInstance> result = rdsService.listDbInstances("nonexistent");
        assertTrue(result.isEmpty());
    }

    @Test
    void listDbInstancesMatchesByArn() {
        DbInstance created = rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        Collection<DbInstance> result = rdsService.listDbInstances(created.getDbInstanceArn());
        assertEquals(1, result.size());
        assertEquals("mydb", result.iterator().next().getDbInstanceIdentifier());
    }

    @Test
    void listDbClustersMatchesByArn() {
        DbCluster created = rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        Collection<DbCluster> result = rdsService.listDbClusters(created.getDbClusterArn());
        assertEquals(1, result.size());
        assertEquals("cluster1", result.iterator().next().getDbClusterIdentifier());
    }

    @Test
    void listDbInstancesDoesNotMatchForeignArn() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        assertTrue(rdsService.listDbInstances(
                "arn:aws:rds:us-east-1:999999999999:db:mydb").isEmpty(), "cross-account ARN must not match");
        assertTrue(rdsService.listDbInstances(
                "arn:aws:rds:eu-west-1:123456789012:db:mydb").isEmpty(), "cross-region ARN must not match");
    }

    @Test
    void listDbClustersDoesNotMatchForeignArn() {
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        assertTrue(rdsService.listDbClusters(
                "arn:aws:rds:us-east-1:999999999999:cluster:cluster1").isEmpty(), "cross-account ARN must not match");
        assertTrue(rdsService.listDbClusters(
                "arn:aws:rds:eu-west-1:123456789012:cluster:cluster1").isEmpty(), "cross-region ARN must not match");
    }

    @Test
    void listDbInstancesByDbiResourceIdsUsesExactOrMatching() {
        DbInstance instance = rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        Collection<DbInstance> result = rdsService.listDbInstancesByDbiResourceIds(
                List.of("db-missing", instance.getDbiResourceId()));

        assertEquals(1, result.size());
        assertEquals("mydb", result.iterator().next().getDbInstanceIdentifier());
        assertTrue(rdsService.listDbInstancesByDbiResourceIds(
                List.of(instance.getDbiResourceId().toLowerCase())).isEmpty());
    }

    /**
     * A point-in-time restore carrying a blank SourceDBInstanceIdentifier names a source by it, one matching no
     * existing instance ("Must match the identifier of an existing DB instance"): beside a SourceDbiResourceId it names
     * two and is refused, not restored from the instance of that resource ID, and alone it names no instance.
     */
    @Test
    void aBlankSourceIdentifierOfAPointInTimeRestoreNamesASource() {
        DbInstance source = rdsService.createDbInstance("pitr-blank", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.restoreDbInstanceToPointInTime(restoreLatest("restored", " ",
                        source.getDbiResourceId()), "us-east-1")).getErrorCode());
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.restoreDbInstanceToPointInTime(restoreLatest("restored", " ", null), "us-east-1"))
                .getErrorCode());
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.restoreDbInstanceToPointInTime(restoreLatest("restored", null, null), "us-east-1"))
                .getErrorCode());
    }

    /**
     * A DB instance named by its resource ID is the caller's instance of the Region holding it, live or kept by the
     * automated backup retained after its deletion, as a point-in-time restore reads its source; none for an ID no
     * instance holds, nor for one held in another Region.
     */
    @Test
    void aDbInstanceNamedByItsResourceIdIsTheOneHoldingItLiveOrRetained() {
        DbInstance live = rdsService.createDbInstance("live-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        String resourceId = live.getDbiResourceId();
        assertEquals(Optional.of(live.getDbInstanceArn()),
                rdsService.storedInstanceArnByResourceId(resourceId, "us-east-1"));
        assertEquals(Optional.of(live.getDbInstanceArn()),
                rdsService.storedInstanceArnByResourceId(resourceId.toLowerCase(), "us-east-1"));
        assertEquals(Optional.empty(), rdsService.storedInstanceArnByResourceId("db-NONE", "us-east-1"));
        assertEquals(Optional.empty(), rdsService.storedInstanceArnByResourceId(resourceId, "us-west-2"));
        assertEquals(Optional.empty(), rdsService.storedInstanceArnByResourceId("", "us-east-1"));
        rdsService.deleteDbInstance("live-db", "us-east-1", false);
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.getDbInstance("live-db")).getErrorCode());
        assertEquals(Optional.of(live.getDbInstanceArn()),
                rdsService.storedInstanceArnByResourceId(resourceId, "us-east-1"));
    }

    /**
     * The automated backup a request names by the resource ID of the DB instance or the DB cluster it was kept of is
     * the one the Region lists of that ID, whatever its case: a live instance's, and the one a deleted cluster keeps;
     * none for an ID the Region holds no backup of, nor in another Region.
     */
    @Test
    void anAutomatedBackupNamedByTheResourceIdOfItsSourceIsTheOneTheRegionListsOfIt() {
        DbInstance live = rdsService.createDbInstance("backed-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        String instanceId = live.getDbiResourceId();
        String instanceBackup = rdsService.describeDbInstanceAutomatedBackups("us-east-1", instanceId, null, null,
                List.of(), List.of(), List.of(), null, null).backups().getFirst().getDbInstanceAutomatedBackupsArn();
        assertEquals(Optional.of(instanceBackup),
                rdsService.findStoredArn("auto-backup", List.of(instanceId.toLowerCase()), "us-east-1"));
        assertEquals(Optional.empty(), rdsService.findStoredArn("auto-backup", List.of("db-NONE"), "us-east-1"));
        assertEquals(Optional.empty(), rdsService.findStoredArn("auto-backup", List.of(instanceId), "us-west-2"));

        DbCluster cluster = rdsService.createDbCluster("backed-cluster", "postgres", "17.5", "admin", "password",
                "dbname", false, null, null, null, false);
        String clusterId = cluster.getDbClusterResourceId();
        assertEquals(Optional.empty(),
                rdsService.findStoredArn("cluster-auto-backup", List.of(clusterId), "us-east-1"));
        rdsService.deleteDbCluster("backed-cluster", "us-east-1", false);
        String clusterBackup = rdsService.describeDbClusterAutomatedBackups("us-east-1", clusterId, null,
                List.of(), List.of(), List.of(), null, null).backups().getFirst().getDbClusterAutomatedBackupsArn();
        assertEquals(Optional.of(clusterBackup),
                rdsService.findStoredArn("cluster-auto-backup", List.of(clusterId.toLowerCase()), "us-east-1"));
        assertEquals(Optional.empty(),
                rdsService.findStoredArn("cluster-auto-backup", List.of(clusterId), "us-west-2"));
    }

    /**
     * The record of a DB instance named by its resource ID is the live instance's own, or, once it is deleted, the
     * automated backup retained of it, even where a live instance of its name holds its ARN now; none for an ID no
     * instance holds.
     */
    @Test
    void theRecordOfADbInstanceNamedByItsResourceIdIsOfTheOneHoldingThatId() {
        DbInstance first = rdsService.createDbInstance("named-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        String resourceId = first.getDbiResourceId();
        assertEquals(Optional.of(first.getDbInstanceArn()),
                rdsService.storedRecordArnByResourceId(resourceId, "us-east-1"));
        rdsService.deleteDbInstance("named-db", "us-east-1", false);
        DbInstance second = rdsService.createDbInstance("named-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.large",
                20, false, null, null, null, null, false);
        assertEquals(first.getDbInstanceArn(), second.getDbInstanceArn());
        String backup = rdsService.storedRecordArnByResourceId(resourceId, "us-east-1").orElseThrow();
        assertTrue(backup.contains(":auto-backup:"), backup);
        assertEquals("db.t3.micro", rdsService.storedBackupInstance(backup).orElseThrow().getDbInstanceClass());
        assertEquals(Optional.of(second.getDbInstanceArn()),
                rdsService.storedRecordArnByResourceId(second.getDbiResourceId(), "us-east-1"));
        assertEquals(Optional.empty(), rdsService.storedRecordArnByResourceId("db-NONE", "us-east-1"));
    }

    /**
     * The instance a backup replicated from another Region was kept of is its live source, as a restore from the
     * replica reads it, not the copy the replica holds, which keeps the class the source had when replication began.
     */
    @Test
    void theInstanceOfAReplicatedBackupIsItsLiveSource() {
        DbInstance source = rdsService.createDbInstance("replicated-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        DbInstanceAutomatedBackup replica = rdsService.startDbInstanceAutomatedBackupsReplication("us-west-2",
                source.getDbInstanceArn(), null, null);
        // A stored replica holds its own copy of the source, as kept when replication began.
        DbInstance copy = new DbInstance();
        copy.setDbInstanceIdentifier(source.getDbInstanceIdentifier());
        copy.setDbInstanceArn(source.getDbInstanceArn());
        copy.setDbiResourceId(source.getDbiResourceId());
        copy.setDbInstanceClass("db.t3.micro");
        replica.setInstance(copy);
        source.setDbInstanceClass("db.t3.large");
        String replicaArn = replica.getDbInstanceAutomatedBackupsArn();
        assertEquals("db.t3.large", rdsService.storedBackupInstance(replicaArn).orElseThrow().getDbInstanceClass());
        assertEquals(Optional.of(replicaArn),
                rdsService.storedRecordArnByResourceId(source.getDbiResourceId(), "us-west-2"));
    }

    @ParameterizedTest
    @CsvSource({"aurora-postgresql,false", "aurora-postgresql,true", "aurora-mysql,false", "aurora-mysql,true"})
    void memberPasswordModificationPreservesClusterPasswordAndOtherChanges(String engine, boolean mockMode) {
        when(config.services().rds().mock()).thenReturn(mockMode);
        DbCluster cluster = rdsService.createDbCluster("cluster-owner", engine, null,
                "admin", "ClusterPassword!", "dbname", false, null);
        DbInstance member = rdsService.createDbInstance("member-modify", engine, null,
                null, null, "dbname", "db.r5.large", 20, false, null, null, "cluster-owner");
        DbInstance sibling = rdsService.createDbInstance("member-sibling", engine, null,
                null, null, "dbname", "db.r5.large", 20, false, null, null, "cluster-owner");
        clearInvocations(containerManager, proxyManager);
        DbInstance modified = rdsService.modifyDbInstance("member-modify", "MemberOnlyPassword!", true, null);
        assertEquals("ClusterPassword!", modified.getMasterPassword());
        assertEquals("ClusterPassword!", rdsService.getDbInstance("member-modify").getMasterPassword());
        assertEquals("ClusterPassword!", cluster.getMasterPassword());
        assertEquals("ClusterPassword!", sibling.getMasterPassword());
        assertTrue(modified.isIamDatabaseAuthenticationEnabled());
        assertFalse(sibling.isIamDatabaseAuthenticationEnabled());
        verify(containerManager, never()).rotateMasterPassword(
                anyString(), anyString(), any(), anyString(), anyString(), anyString());
        verify(proxyManager, never()).updateMasterPassword(anyString(), anyString());
    }

    @Test
    void modifyDbInstanceBlankPasswordDoesNotOverwriteExistingPassword() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "original-password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        DbInstance modified = rdsService.modifyDbInstance("mydb", "   ", null, null);

        assertEquals("original-password", modified.getMasterPassword());
        assertFalse(modified.isIamDatabaseAuthenticationEnabled());
    }

    @Test
    void modifyDbInstancePasswordRotationPropagatesToBackendAndProxy() {
        DbInstance instance = rdsService.createDbInstance("mydb", "mysql", "8.0",
                "admin", "original-password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        instance.setContainerId("container-1");
        instance.setContainerHost("10.0.0.5");
        instance.setContainerPort(3306);
        instance.setDockerVolumeName("volume-1");

        DbInstance modified = rdsService.modifyDbInstance("mydb", "rotated-password", null, null);

        assertEquals("rotated-password", modified.getMasterPassword());
        // The backend learns the new credential while the old one is still known...
        verify(containerManager).rotateMasterPassword("volume-1", "container-1",
                DatabaseEngine.MYSQL, "admin", "original-password", "rotated-password");
        // ...and the running proxy's password snapshot is swapped in place, without a restart
        // (a stop/start would race the listener rebind and drop live connections).
        verify(proxyManager).updateMasterPassword(anyString(), eq("rotated-password"));
        verify(proxyManager, never()).stopProxy(anyString());
    }

    @Test
    void modifyDbInstanceSamePasswordDoesNotTouchBackendOrProxy() {
        DbInstance instance = rdsService.createDbInstance("mydb", "mysql", "8.0",
                "admin", "original-password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        instance.setContainerId("container-1");

        rdsService.modifyDbInstance("mydb", "original-password", null, null);

        verify(containerManager, never()).rotateMasterPassword(
                anyString(), anyString(), any(), anyString(), anyString(), anyString());
        verify(proxyManager, never()).updateMasterPassword(anyString(), anyString());
    }

    @Test
    void modifyDbInstancePasswordRotationSkipsBackendInMockMode() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbInstance("mydb", "mysql", "8.0",
                "admin", "original-password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        DbInstance modified = rdsService.modifyDbInstance("mydb", "rotated-password", null, null);

        assertEquals("rotated-password", modified.getMasterPassword());
        verify(containerManager, never()).rotateMasterPassword(
                anyString(), anyString(), any(), anyString(), anyString(), anyString());
        verify(proxyManager, never()).updateMasterPassword(anyString(), anyString());
    }

    @Test
    void modifyDbClusterPasswordRotationPropagatesToBackendAndEveryProxy() {
        DbCluster cluster = rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "original-password", "dbname", false, null);
        cluster.setContainerId("container-1");
        cluster.setDockerVolumeName("volume-1");
        DbInstance member = rdsService.createDbInstance("member-1", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.r5.large",
                20, false, null, null, "cluster1");

        DbCluster modified = rdsService.modifyDbCluster("cluster1", "rotated-password", null);

        assertEquals("rotated-password", modified.getMasterPassword());
        // The backend learns the new credential while the old one is still known...
        verify(containerManager).rotateMasterPassword("volume-1", "container-1",
                DatabaseEngine.POSTGRES, "admin", "original-password", "rotated-password");
        // ...and the cluster proxy AND every member endpoint's proxy swap their snapshots,
        // with the member's stored password updated so its validator accepts the new one.
        verify(proxyManager).updateMasterPassword(
                eq("rds-resource:" + cluster.getDbClusterArn()), eq("rotated-password"));
        verify(proxyManager).updateMasterPassword(
                eq("rds-resource:" + member.getDbInstanceArn()), eq("rotated-password"));
        assertEquals("rotated-password", member.getMasterPassword());
        verify(proxyManager, never()).stopProxy(anyString());
    }

    @Test
    void modifyDbClusterUpdatesPasswordAndIamTogetherForExistingMembers() {
        DbCluster cluster = rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "original-password", "dbname", false, null);
        cluster.setContainerId("container-1");
        cluster.setDockerVolumeName("volume-1");
        DbInstance member = rdsService.createDbInstance("member-1", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.r5.large",
                20, false, null, null, "cluster1");
        cluster.getDbClusterMembers().add("missing-member");
        cluster.getDbClusterMembers().clear();
        clearInvocations(proxyManager);

        rdsService.modifyDbCluster("cluster1", "rotated-password", true);

        DbInstance stored = rdsService.getDbInstance("member-1");
        assertEquals("rotated-password", stored.getMasterPassword());
        assertTrue(stored.isIamDatabaseAuthenticationEnabled());
        verify(proxyManager).updateMasterPassword("rds-resource:" + cluster.getDbClusterArn(), "rotated-password");
        verify(proxyManager).updateMasterPassword("rds-resource:" + member.getDbInstanceArn(), "rotated-password");
        verify(proxyManager).updateIamEnabled("rds-resource:" + cluster.getDbClusterArn(), true);
        verify(proxyManager).updateIamEnabled("rds-resource:" + member.getDbInstanceArn(), true);
        verifyNoMoreInteractions(proxyManager);
    }

    @Test
    void modifyDbClusterSamePasswordDoesNotTouchBackendOrProxy() {
        DbCluster cluster = rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "original-password", "dbname", false, null);
        cluster.setContainerId("container-1");

        rdsService.modifyDbCluster("cluster1", "original-password", null);

        verify(containerManager, never()).rotateMasterPassword(
                anyString(), anyString(), any(), anyString(), anyString(), anyString());
        verify(proxyManager, never()).updateMasterPassword(anyString(), anyString());
    }

    @Test
    void modifyDbClusterPasswordChangePublishesCredentialsWithoutBackendInMockMode() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "original-password", "dbname", false, null);

        DbCluster modified = rdsService.modifyDbCluster("cluster1", "rotated-password", null);

        assertEquals("rotated-password", modified.getMasterPassword());
        verify(containerManager, never()).rotateMasterPassword(
                anyString(), anyString(), any(), anyString(), anyString(), anyString());
        verify(proxyManager).updateMasterPassword("rds-resource:" + modified.getDbClusterArn(), "rotated-password");
    }

    @Test
    void modifyDbInstanceCanToggleIamWithoutChangingPassword() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "original-password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        DbInstance modified = rdsService.modifyDbInstance("mydb", null, true, null);

        assertEquals("original-password", modified.getMasterPassword());
        assertTrue(modified.isIamDatabaseAuthenticationEnabled());
        verify(proxyManager).updateIamEnabled(anyString(), eq(true));
        verify(proxyManager, never()).updateMasterPassword(anyString(), anyString());
        verify(proxyManager, never()).stopProxy(anyString());
    }

    @Test
    void modifyDbInstanceAppliesAutoMinorVersionUpgrade() {
        // #2420 review: ModifyDBInstance silently dropped this - created true (the AWS
        // default), an explicit modify to false must actually take effect and stick on a
        // later read, not just get echoed back unchanged.
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "original-password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        DbInstance modified = rdsService.modifyDbInstance(
                "mydb", null, null, null, List.of(), null, null, false);
        assertFalse(modified.isAutoMinorVersionUpgrade());

        DbInstance described = rdsService.getDbInstance("mydb");
        assertFalse(described.isAutoMinorVersionUpgrade());
    }

    @Test
    void modifyDbInstanceRejectsMissingDbSubnetGroup() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "original-password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.modifyDbInstance("mydb", null, null, "missing-subnet-group"));

        assertEquals("DBSubnetGroupNotFoundFault", exception.getErrorCode());
    }

    @Test
    void aSubnetGroupStoredWithAMixedCaseNameByAnOlderBuildIsFoundAndDeleted() {
        InMemoryStorage<String, DbSubnetGroup> storedGroups = new InMemoryStorage<>();
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), storedGroups);
        DbSubnetGroup legacy = new DbSubnetGroup("CaseGroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        legacy.setDbSubnetGroupArn(regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup"));
        storedGroups.put("us-east-1::CaseGroup", legacy);

        assertEquals("casegroup", service.getDbSubnetGroup("CaseGroup").getDbSubnetGroupName());
        assertEquals(List.of("casegroup"), service.listDbSubnetGroups("CaseGroup").stream()
                .map(DbSubnetGroup::getDbSubnetGroupName).filter(n -> !n.equals("default")).toList());
        assertEquals(regionResolver.buildArn("rds", "us-east-1", "subgrp:casegroup"),
                service.getDbSubnetGroup("casegroup").getDbSubnetGroupArn());

        service.deleteDbSubnetGroup("CaseGroup");
        assertThrows(AwsException.class, () -> service.getDbSubnetGroup("casegroup"));
        assertEquals(0, storedGroups.scan(k -> true).size());
    }

    private RdsService legacySubnetGroupService(InMemoryStorage<String, DbSubnetGroup> storedGroups,
                                                ResourceGroupsTaggingService tagging) {
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), storedGroups, null, null, null, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), tagging, null);
        DbSubnetGroup legacy = new DbSubnetGroup("CaseGroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        legacy.setDbSubnetGroupArn(regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup"));
        storedGroups.put("us-east-1::CaseGroup", legacy);
        return service;
    }

    @Test
    void aMigratedSubnetGroupIsNotReachedThroughItsOldMixedCaseArn() {
        InMemoryStorage<String, DbSubnetGroup> storedGroups = new InMemoryStorage<>();
        RdsService service = legacySubnetGroupService(storedGroups, null);
        service.getDbSubnetGroup("casegroup"); // renames the group; only its new ARN names it now

        AwsException e = assertThrows(AwsException.class, () -> service.addTagsToResource(
                regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup"), Map.of("k", "v")));
        assertEquals("DBSubnetGroupNotFoundFault", e.getErrorCode());
        assertEquals(Map.of(), service.getDbSubnetGroup("casegroup").getTags());
    }

    @Test
    void theBuiltInDefaultSubnetGroupStillTakesTagsThroughItsArn() {
        RdsService service = legacySubnetGroupService(new InMemoryStorage<>(), null);
        String arn = regionResolver.buildArn("rds", "us-east-1", "subgrp:default");

        service.addTagsToResource(arn, Map.of("k", "v"));

        assertEquals(Map.of("k", "v"), service.listTagsForResource(arn));
    }

    @Test
    void aLegacySubnetGroupKeepsTheTagsAppliedUnderItsOldArnWhenItIsRenamed() {
        ResourceGroupsTaggingService tagging = new ResourceGroupsTaggingService(null, regionResolver);
        String oldArn = regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup");
        String newArn = regionResolver.buildArn("rds", "us-east-1", "subgrp:casegroup");
        tagging.tagResources(List.of(oldArn), Map.of("k", "v"), "us-east-1");
        RdsService service = legacySubnetGroupService(new InMemoryStorage<>(), tagging);

        service.getDbSubnetGroup("CaseGroup");

        assertEquals(Map.of("k", "v"), tagging.getTagsForResource("us-east-1", newArn));
        assertEquals(Map.of(), tagging.getTagsForResource("us-east-1", oldArn));
    }

    @Test
    void readingStoredTagsOfALegacySubnetGroupDoesNotMigrateIt() {
        InMemoryStorage<String, DbSubnetGroup> storedGroups = new InMemoryStorage<>();
        RdsService service = legacySubnetGroupService(storedGroups, null);
        String oldArn = regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup");
        storedGroups.get("us-east-1::CaseGroup").orElseThrow().setTags(Map.of("k", "v"));

        assertEquals(Map.of("k", "v"), service.storedTags(oldArn));
        assertEquals(Map.of("k", "v"), service.storedTags(oldArn));
        assertEquals(List.of("us-east-1::CaseGroup"), List.copyOf(storedGroups.keys()));
    }

    @Test
    void aLegacySubnetGroupUnderABareKeyStaysDeletedAfterItsMigration() {
        InMemoryStorage<String, DbSubnetGroup> raw = new InMemoryStorage<>();
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new AccountAwareStorageBackend<>(raw, null, "123456789012"));
        DbSubnetGroup legacy = new DbSubnetGroup("CaseGroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        legacy.setDbSubnetGroupArn(regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup"));
        raw.put("CaseGroup", legacy);

        assertEquals("casegroup", service.getDbSubnetGroup("CaseGroup").getDbSubnetGroupName());
        service.deleteDbSubnetGroup("casegroup");

        assertEquals(List.of(), raw.scan(k -> true));
        assertThrows(AwsException.class, () -> service.getDbSubnetGroup("casegroup"));
    }

    @Test
    void aSubnetGroupUnderAnUnprefixedLegacyKeyWithAMixedCaseNameIsListedDescribedAndDeleted() {
        InMemoryStorage<String, DbSubnetGroup> raw = new InMemoryStorage<>();
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new AccountAwareStorageBackend<>(raw, null, "123456789012"));
        DbSubnetGroup legacy = new DbSubnetGroup("CaseGroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        legacy.setDbSubnetGroupArn(regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup"));
        raw.put("us-east-1::CaseGroup", legacy);

        assertEquals(List.of("casegroup"), service.listDbSubnetGroups(null).stream()
                .map(DbSubnetGroup::getDbSubnetGroupName).filter(n -> !n.equals("default")).toList());
        assertEquals("casegroup", service.getDbSubnetGroup("CaseGroup").getDbSubnetGroupName());
        service.deleteDbSubnetGroup("CaseGroup");
        assertEquals(List.of(), raw.scan(k -> true));
    }

    @Test
    void anUnprefixedMixedCaseSubnetGroupOfAnotherAccountIsLeftAloneByTheDefaultAccount() {
        InMemoryStorage<String, DbSubnetGroup> raw = new InMemoryStorage<>();
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new AccountAwareStorageBackend<>(raw, null, "123456789012"));
        DbSubnetGroup other = new DbSubnetGroup("CaseGroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        String foreignArn = regionResolver.buildArn("rds", "us-east-1", "999999999999", "subgrp:CaseGroup");
        other.setDbSubnetGroupArn(foreignArn);
        raw.put("us-east-1::CaseGroup", other);

        assertEquals(List.of(), service.listDbSubnetGroups(null).stream()
                .map(DbSubnetGroup::getDbSubnetGroupName).filter(n -> !n.equals("default")).toList());
        assertThrows(AwsException.class, () -> service.getDbSubnetGroup("CaseGroup"));
        assertThrows(AwsException.class, () -> service.deleteDbSubnetGroup("CaseGroup"));

        assertEquals(1, raw.scan(k -> true).size());
        assertEquals("CaseGroup", raw.get("us-east-1::CaseGroup").orElseThrow().getDbSubnetGroupName());
        assertEquals(foreignArn, raw.get("us-east-1::CaseGroup").orElseThrow().getDbSubnetGroupArn());
    }

    @Test
    void aFailedLegacySubnetGroupMigrationLeavesTheStoredRecordForARetry() {
        ResourceGroupsTaggingService tagging = mock(ResourceGroupsTaggingService.class);
        String oldArn = regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup");
        doThrow(new IllegalStateException("tag store down")).doNothing()
                .when(tagging).moveResourceTags(oldArn, regionResolver.buildArn("rds", "us-east-1", "subgrp:casegroup"),
                        "us-east-1");
        InMemoryStorage<String, DbSubnetGroup> storedGroups = new InMemoryStorage<>();
        RdsService service = legacySubnetGroupService(storedGroups, tagging);

        assertThrows(IllegalStateException.class, () -> service.getDbSubnetGroup("CaseGroup"));
        DbSubnetGroup untouched = storedGroups.get("us-east-1::CaseGroup").orElseThrow();
        assertEquals("CaseGroup", untouched.getDbSubnetGroupName());
        assertEquals(oldArn, untouched.getDbSubnetGroupArn());

        assertEquals("casegroup", service.getDbSubnetGroup("CaseGroup").getDbSubnetGroupName());
    }

    @Test
    void storedTagsOfAnotherAccountsSubnetGroupArnDoNotReadTheCurrentAccountsGroupOfTheSameName() {
        InMemoryStorage<String, DbSubnetGroup> raw = new InMemoryStorage<>();
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new AccountAwareStorageBackend<>(raw, null, "123456789012"));
        DbSubnetGroup mine = new DbSubnetGroup("casegroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        mine.setDbSubnetGroupArn(regionResolver.buildArn("rds", "us-east-1", "subgrp:casegroup"));
        mine.setTags(Map.of("owner", "mine"));
        raw.put("123456789012/us-east-1::casegroup", mine);
        DbSubnetGroup theirs = new DbSubnetGroup("CaseGroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        String theirArn = regionResolver.buildArn("rds", "us-east-1", "999999999999", "subgrp:CaseGroup");
        theirs.setDbSubnetGroupArn(theirArn);
        theirs.setTags(Map.of("owner", "theirs"));
        raw.put("999999999999/us-east-1::CaseGroup", theirs);

        assertEquals(Map.of("owner", "theirs"), service.storedTags(theirArn));
        assertEquals(Map.of("owner", "mine"), raw.get("123456789012/us-east-1::casegroup").orElseThrow().getTags());
        // A stored-only read migrates nothing.
        assertEquals(theirArn, raw.get("999999999999/us-east-1::CaseGroup").orElseThrow().getDbSubnetGroupArn());
    }

    @Test
    void aLegacySubnetGroupUnderAnAccountPrefixedBareKeyStaysDeletedAfterItsMigration() {
        InMemoryStorage<String, DbSubnetGroup> raw = new InMemoryStorage<>();
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new AccountAwareStorageBackend<>(raw, null, "123456789012"));
        DbSubnetGroup legacy = new DbSubnetGroup("CaseGroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        legacy.setDbSubnetGroupArn(regionResolver.buildArn("rds", "us-east-1", "subgrp:CaseGroup"));
        raw.put("123456789012/CaseGroup", legacy);

        assertEquals("casegroup", service.getDbSubnetGroup("CaseGroup").getDbSubnetGroupName());
        assertEquals(List.of("123456789012/us-east-1::casegroup"), List.copyOf(raw.keys()));
        service.deleteDbSubnetGroup("casegroup");

        assertEquals(List.of(), raw.scan(k -> true));
        assertThrows(AwsException.class, () -> service.getDbSubnetGroup("casegroup"));
    }

    @Test
    void deletingASubnetGroupAlsoDropsALegacyCopyAFailedMigrationLeftBehind() {
        InMemoryStorage<String, DbSubnetGroup> storedGroups = new InMemoryStorage<>();
        RdsService service = legacySubnetGroupService(storedGroups, null);
        DbSubnetGroup canonical = new DbSubnetGroup("casegroup", "d", "vpc-1", List.of("subnet-1"), Map.of());
        canonical.setDbSubnetGroupArn(regionResolver.buildArn("rds", "us-east-1", "subgrp:casegroup"));
        storedGroups.put("us-east-1::casegroup", canonical); // the write landed, the legacy delete did not

        service.deleteDbSubnetGroup("casegroup");

        assertEquals(List.of(), storedGroups.scan(k -> true));
        assertThrows(AwsException.class, () -> service.getDbSubnetGroup("casegroup"));
    }

    @Test
    void aLookupMissScansTheStoredSubnetGroupsOnlyWhileAMixedCaseNameCouldBeThere() {
        int[] scans = {0};
        InMemoryStorage<String, DbSubnetGroup> storedGroups = new InMemoryStorage<>() {
            @Override
            public List<DbSubnetGroup> scan(Predicate<String> keyFilter) {
                scans[0]++;
                return super.scan(keyFilter);
            }
        };
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), storedGroups);

        assertThrows(AwsException.class, () -> service.getDbSubnetGroup("ghost"));
        int afterFirstMiss = scans[0];
        assertThrows(AwsException.class, () -> service.getDbSubnetGroup("ghost"));
        assertThrows(AwsException.class, () -> service.getDbSubnetGroup("other"));

        assertEquals(afterFirstMiss, scans[0]);
    }

    @Test
    void listingSubnetGroupsRenamesALegacyMixedCaseGroup() {
        InMemoryStorage<String, DbSubnetGroup> storedGroups = new InMemoryStorage<>();
        RdsService service = legacySubnetGroupService(storedGroups, null);

        assertEquals(List.of("casegroup"), service.listDbSubnetGroups(null).stream()
                .map(DbSubnetGroup::getDbSubnetGroupName).filter(n -> !n.equals("default")).toList());
        assertEquals(List.of("casegroup"), storedGroups.scan(k -> true).stream()
                .map(DbSubnetGroup::getDbSubnetGroupName).toList());
        assertEquals(1, storedGroups.scan(k -> true).size());
    }

    @Test
    void dbSubnetGroupRoundTrip() {
        DbSubnetGroup group = rdsService.createDbSubnetGroup(
                "sample-db-subnets", "test", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));

        assertEquals("sample-db-subnets", group.getDbSubnetGroupName());
        assertEquals(List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")), group.getSubnetIds());
        assertEquals(1, rdsService.listDbSubnetGroups("sample-db-subnets").size());

        rdsService.deleteDbSubnetGroup("sample-db-subnets");
        AwsException missing = assertThrows(AwsException.class,
                () -> rdsService.listDbSubnetGroups("sample-db-subnets"));
        assertEquals("DBSubnetGroupNotFoundFault", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    void missingDbSubnetGroupMessageFollowsTheCall() {
        // Describe reports the group; Delete and Modify act on it, and AWS words the fault differently.
        assertEquals("DB Subnet group 'ghost' not found.", assertThrows(AwsException.class,
                () -> rdsService.listDbSubnetGroups("ghost")).getMessage());
        assertEquals("DB subnet group 'ghost' does not exist.", assertThrows(AwsException.class,
                () -> rdsService.deleteDbSubnetGroup("ghost")).getMessage());
        assertEquals("DB subnet group 'ghost' does not exist.", assertThrows(AwsException.class,
                () -> rdsService.modifyDbSubnetGroup("ghost", List.of("subnet-1"))).getMessage());
        assertEquals("DBSubnetGroup 'ghost' not found.", assertThrows(AwsException.class,
                () -> rdsService.createDbInstance("placed", "postgres", "13",
                        "admin", "password", "dbname", "db.t3.micro",
                        20, false, null, "ghost", null)).getMessage());
        assertEquals("DB subnet group 'ghost' does not exist.", assertThrows(AwsException.class,
                () -> rdsService.createDbCluster("placed-cluster", "aurora-postgresql", null,
                        "admin", "password", "dbname", false, null, "ghost", null, false)).getMessage());

        // Lookups fold the name first, so every wording echoes the lower-case name.
        assertEquals("DB Subnet group 'ghost' not found.", assertThrows(AwsException.class,
                () -> rdsService.listDbSubnetGroups("GHOST")).getMessage());
        assertEquals("DB subnet group 'ghost' does not exist.", assertThrows(AwsException.class,
                () -> rdsService.deleteDbSubnetGroup("GHOST")).getMessage());
        assertEquals("DBSubnetGroup 'ghost' not found.", assertThrows(AwsException.class,
                () -> rdsService.createDbInstance("placed", "postgres", "13",
                        "admin", "password", "dbname", "db.t3.micro",
                        20, false, null, "GHOST", null)).getMessage());
    }

    @Test
    void listDbSubnetGroupsFaultsForMissingName() {
        AwsException missing = assertThrows(AwsException.class,
                () -> rdsService.listDbSubnetGroups("does-not-exist"));
        assertEquals("DBSubnetGroupNotFoundFault", missing.getErrorCode());
        assertEquals(404, missing.getHttpStatus());
    }

    @Test
    void listDbSubnetGroupsStillResolvesSyntheticDefault() {
        Collection<DbSubnetGroup> groups = rdsService.listDbSubnetGroups("default");
        assertEquals(1, groups.size());
        assertEquals("default", groups.iterator().next().getDbSubnetGroupName());
    }

    @Test
    void dbSubnetGroupTagsRoundTripAndMutateByArn() {
        rdsService.createDbSubnetGroup(
                "sample-db-subnets", "test", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));
        String arn = "arn:aws:rds:us-east-1:123456789012:subgrp:sample-db-subnets";

        // A subnet group with no tags must list cleanly — previously this threw DBInstanceNotFound (404)
        // because every ResourceName was resolved as a DB instance.
        assertEquals(Map.of(), rdsService.listTagsForResource(arn));

        rdsService.addTagsToResource(arn, Map.of("Name", "sample-db-subnets"));
        assertEquals(Map.of("Name", "sample-db-subnets"),
                rdsService.listTagsForResource(arn));

        rdsService.removeTagsFromResource(arn, List.of("Name"));
        assertEquals(Map.of(), rdsService.listTagsForResource(arn));
    }

    @Test
    void dbSubnetGroupTagsSurviveModify() {
        rdsService.createDbSubnetGroup(
                "sample-db-subnets", "test", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));
        String arn = "arn:aws:rds:us-east-1:123456789012:subgrp:sample-db-subnets";
        rdsService.addTagsToResource(arn, Map.of("Name", "sample-db-subnets"));

        rdsService.modifyDbSubnetGroup("sample-db-subnets", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000")));

        assertEquals(Map.of("Name", "sample-db-subnets"),
                rdsService.listTagsForResource(arn));
    }

    @Test
    void sameNamedSubnetGroupsAreRegionScopedIncludingTagsAndDeletion() {
        List<String> westSubnetIds = List.of("subnet-west-a", "subnet-west-b");
        when(ec2Service.describeSubnets(eq("us-west-2"), eq(westSubnetIds), eq(Map.of())))
                .thenReturn(List.of(
                        subnet("subnet-west-a", "vpc-west", "us-west-2a"),
                        subnet("subnet-west-b", "vpc-west", "us-west-2b")));

        DbSubnetGroup east = rdsService.createDbSubnetGroup(
                "regional-subnets", "east", PROXY_SUBNET_IDS, "us-east-1");
        DbSubnetGroup west = rdsService.createDbSubnetGroup(
                "regional-subnets", "west", westSubnetIds, "us-west-2");

        rdsService.addTagsToResource(
                east.getDbSubnetGroupArn(), Map.of("region", "east"), "us-east-1");
        rdsService.addTagsToResource(
                west.getDbSubnetGroupArn(), Map.of("region", "west"), "us-west-2");

        assertEquals("vpc-default", rdsService.getDbSubnetGroup(
                "regional-subnets", "us-east-1").getVpcId());
        assertEquals("vpc-west", rdsService.getDbSubnetGroup(
                "regional-subnets", "us-west-2").getVpcId());
        assertEquals(Map.of("region", "east"), rdsService.listTagsForResource(
                east.getDbSubnetGroupArn(), "us-east-1"));
        assertEquals(Map.of("region", "west"), rdsService.listTagsForResource(
                west.getDbSubnetGroupArn(), "us-west-2"));

        rdsService.deleteDbSubnetGroup("regional-subnets", "us-west-2");

        assertEquals(east.getDbSubnetGroupArn(), rdsService.getDbSubnetGroup(
                "regional-subnets", "us-east-1").getDbSubnetGroupArn());
        AwsException missingWest = assertThrows(AwsException.class, () ->
                rdsService.getDbSubnetGroup("regional-subnets", "us-west-2"));
        assertEquals("DBSubnetGroupNotFoundFault", missingWest.getErrorCode());
    }

    @Test
    void listTagsForMissingSubnetGroupReturnsSubnetGroupNotFound() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.listTagsForResource("arn:aws:rds:us-east-1:123456789012:subgrp:missing"));

        assertEquals("DBSubnetGroupNotFoundFault", exception.getErrorCode());
    }

    @Test
    void dbClusterTagsRoundTripByArn() {
        DbCluster cluster = rdsService.createDbCluster("cluster1", "postgres", "13",
                "admin", "password", "dbname", false, null);

        assertEquals(Map.of(), rdsService.listTagsForResource(cluster.getDbClusterArn()));

        rdsService.addTagsToResource(cluster.getDbClusterArn(), Map.of("env", "test"));
        assertEquals(Map.of("env", "test"),
                rdsService.listTagsForResource(cluster.getDbClusterArn()));
    }

    @Test
    void dbProxyTargetGroupTagsRoundTripByArn() {
        rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        String targetGroupArn = rdsService.describeDbProxyTargetGroups("app-proxy")
                .iterator().next().getTargetGroupArn();

        assertEquals(Map.of(), rdsService.listTagsForResource(targetGroupArn));

        rdsService.addTagsToResource(targetGroupArn, Map.of("env", "test"));
        assertEquals(Map.of("env", "test"),
                rdsService.listTagsForResource(targetGroupArn));

        rdsService.removeTagsFromResource(targetGroupArn, List.of("env"));
        assertEquals(Map.of(), rdsService.listTagsForResource(targetGroupArn));
    }

    @Test
    void chinaDbProxyTargetGroupTagsRoundTripByArn() {
        regionResolver = new RegionResolver("cn-north-1", "123456789012");
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        String targetGroupArn = rdsService.describeDbProxyTargetGroups("app-proxy")
                .iterator().next().getTargetGroupArn();
        assertTrue(targetGroupArn.startsWith("arn:aws-cn:rds:cn-north-1:"), targetGroupArn);

        rdsService.addTagsToResource(targetGroupArn, Map.of("env", "test"));
        assertEquals(Map.of("env", "test"), rdsService.listTagsForResource(targetGroupArn));
    }

    @Test
    void tagOperationsUseDeploymentPartitionForUnknownRegions() {
        regionResolver = new RegionResolver("cn-north-1", "123456789012");
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        String region = "xx-nowhere-9";
        DbParameterGroup group = rdsService.createDbParameterGroup(
                "custom-region-parameters", "postgres16", "test", region);
        String arn = group.getDbParameterGroupArn();
        assertEquals("arn:aws-cn:rds:xx-nowhere-9:123456789012:pg:custom-region-parameters", arn);
        assertEquals(arn, rdsService.getDbParameterGroup("custom-region-parameters", region)
                .getDbParameterGroupArn());

        rdsService.addTagsToResource(arn, Map.of("env", "original"), region);
        assertEquals(Map.of("env", "original"), rdsService.listTagsForResource(arn, region));
        String wrongPartition = arn.replace("arn:aws-cn:", "arn:aws:");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.listTagsForResource(wrongPartition, region)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.addTagsToResource(wrongPartition, Map.of("env", "changed"), region)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.removeTagsFromResource(wrongPartition, List.of("env"), region)).getErrorCode());
        assertEquals(Map.of("env", "original"), rdsService.listTagsForResource(arn, region));
        rdsService.removeTagsFromResource(arn, List.of("env"), region);
        assertEquals(Map.of(), rdsService.listTagsForResource(arn, region));
    }

    @ParameterizedTest
    @CsvSource({"cn-north-1", "xx-nowhere-9"})
    void chinaEventSubscriptionTagsUseTheDeploymentPartition(String region) {
        regionResolver = new RegionResolver("cn-north-1", "123456789012");
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        String arn = rdsService.createEventSubscription(region, "events",
                regionResolver.buildArn("sns", region, "rds-events"), null,
                List.of(), List.of(), true, Map.of("env", "original")).getEventSubscriptionArn();
        assertEquals("arn:aws-cn:rds:" + region + ":123456789012:es:events", arn);
        assertEquals(Map.of("env", "original"), rdsService.listTagsForResource(arn, region));
        assertEquals(Map.of("env", "original"), rdsService.storedTags(arn));
        rdsService.addTagsToResource(arn, Map.of("env", "changed"), region);
        assertEquals(Map.of("env", "changed"), rdsService.listTagsForResource(arn, region));
        String wrongPartition = arn.replace("arn:aws-cn:", "arn:aws:");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.listTagsForResource(wrongPartition, region)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.addTagsToResource(wrongPartition, Map.of("env", "wrong"), region)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.removeTagsFromResource(wrongPartition, List.of("env"), region)).getErrorCode());
        assertEquals(Map.of("env", "changed"), rdsService.listTagsForResource(arn, region));
        rdsService.removeTagsFromResource(arn, List.of("env"), region);
        assertEquals(Map.of(), rdsService.listTagsForResource(arn, region));
        assertEquals(Map.of(), rdsService.storedTags(arn));
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void describeRepairsLegacyCustomRegionSubscriptionArns(boolean named) {
        regionResolver = new RegionResolver("cn-north-1", "222222222222");
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        String region = "xx-nowhere-9";
        String arn = rdsService.createEventSubscription(region, "legacy-events",
                regionResolver.buildArn("sns", region, "rds-events"), null,
                List.of(), List.of(), true, Map.of("env", "original")).getEventSubscriptionArn();
        rdsService.describeEventSubscriptions(region, "legacy-events", null, null)
                .subscriptions().getFirst().setEventSubscriptionArn(arn.replace("arn:aws-cn:", "arn:aws:"));

        String restoredArn = rdsService.describeEventSubscriptions(
                region, named ? "legacy-events" : null, null, null)
                .subscriptions().getFirst().getEventSubscriptionArn();

        assertEquals("arn:aws-cn:rds:xx-nowhere-9:222222222222:es:legacy-events", restoredArn);
        assertEquals(Map.of("env", "original"), rdsService.listTagsForResource(restoredArn, region));
        rdsService.addTagsToResource(restoredArn, Map.of("env", "changed"), region);
        assertEquals(Map.of("env", "changed"), rdsService.listTagsForResource(restoredArn, region));
        rdsService.removeTagsFromResource(restoredArn, List.of("env"), region);
        assertEquals(Map.of(), rdsService.listTagsForResource(restoredArn, region));
        String legacyArn = restoredArn.replace("arn:aws-cn:", "arn:aws:");
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.listTagsForResource(legacyArn, region)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.addTagsToResource(legacyArn, Map.of("env", "wrong"), region)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.removeTagsFromResource(legacyArn, List.of("env"), region)).getErrorCode());
        assertEquals(Map.of(), rdsService.listTagsForResource(restoredArn, region));
        String unrelatedArn = legacyArn.replace(":es:legacy-events", ":es:other-events");
        rdsService.describeEventSubscriptions(region, "legacy-events", null, null)
                .subscriptions().getFirst().setEventSubscriptionArn(unrelatedArn);
        assertEquals(unrelatedArn, rdsService.describeEventSubscriptions(
                region, named ? "legacy-events" : null, null, null)
                .subscriptions().getFirst().getEventSubscriptionArn());
    }

    @Test
    void dbProxyTargetGroupTagOperationsRejectMissingTargetGroup() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.listTagsForResource(
                        "arn:aws:rds:us-east-1:123456789012:target-group:prx-tg-missing"));

        assertEquals("DBProxyTargetGroupNotFoundFault", exception.getErrorCode());
    }

    @Test
    void tagOperationsRejectUnsupportedResourceArn() {
        // Parameter groups are tagged now, so an absent one is a missing resource rather than a
        // missing feature. A type Floci still does not model keeps the limitation message.
        AwsException absentGroup = assertThrows(AwsException.class, () ->
                rdsService.listTagsForResource("arn:aws:rds:us-east-1:123456789012:pg:some-parameter-group"));
        assertEquals("DBParameterGroupNotFound", absentGroup.getErrorCode());

        // Snapshots are tagged now too, so an absent one is a missing resource as well.
        AwsException absentSnapshot = assertThrows(AwsException.class, () ->
                rdsService.listTagsForResource("arn:aws:rds:us-east-1:123456789012:snapshot:some-snapshot"));
        assertEquals("DBSnapshotNotFound", absentSnapshot.getErrorCode());

        AwsException unsupportedType = assertThrows(AwsException.class, () ->
                rdsService.listTagsForResource("arn:aws:rds:us-east-1:123456789012:ri:some-reserved-instance"));
        assertEquals("InvalidParameterValue", unsupportedType.getErrorCode());
        // The type is valid on real AWS; the message must present this as a Floci limitation.
        assertTrue(unsupportedType.getMessage().contains("not yet implemented by Floci"));
    }

    @Test
    void tagOperationsRejectWrongPartitionWithoutChangingResources() {
        DbInstance instance = rdsService.createDbInstance("partition-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro", 20, false, null, null, null);
        DbCluster cluster = rdsService.createDbCluster("partition-cluster", "postgres", "13",
                "admin", "password", "dbname", false, null);
        DbSubnetGroup subnetGroup = rdsService.createDbSubnetGroup(
                "partition-subnets", "test", PROXY_SUBNET_IDS, "us-east-1");
        DbParameterGroup parameterGroup = rdsService.createDbParameterGroup(
                "partition-parameters", "postgres16", "test");
        for (String arn : List.of(instance.getDbInstanceArn(), cluster.getDbClusterArn(),
                subnetGroup.getDbSubnetGroupArn(), parameterGroup.getDbParameterGroupArn())) {
            rdsService.addTagsToResource(arn, Map.of("env", "original"));
            String wrongPartition = arn.replace("arn:aws:", "arn:aws-cn:");
            assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                    () -> rdsService.listTagsForResource(wrongPartition)).getErrorCode());
            assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                    () -> rdsService.addTagsToResource(wrongPartition, Map.of("env", "changed"))).getErrorCode());
            assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                    () -> rdsService.removeTagsFromResource(wrongPartition, List.of("env"))).getErrorCode());
            assertEquals(Map.of("env", "original"), rdsService.listTagsForResource(arn));
        }
    }

    @Test
    void tagOperationsRejectTypelessRdsArn() {
        // Real AWS rejects an RDS ARN whose resource part is not <type>:<id> with InvalidParameterValue;
        // previously this fell back to a DB-instance lookup and returned DBInstanceNotFound.
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.listTagsForResource("arn:aws:rds:us-east-1:123456789012:mydb"));

        assertEquals("InvalidParameterValue", exception.getErrorCode());
    }

    @Test
    void tagOperationsRejectNonRdsArn() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.listTagsForResource("arn:aws:s3:::some-bucket"));

        assertEquals("InvalidParameterValue", exception.getErrorCode());
    }

    @Test
    void tagOperationsRejectMalformedArn() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.listTagsForResource("arn:aws:rds:incomplete"));

        assertEquals("InvalidParameterValue", exception.getErrorCode());
    }

    @Test
    void createDbInstanceRejectsMissingDbSubnetGroupBeforeStartingRuntime() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("mydb", "postgres", "13",
                        "admin", "password", "dbname", "db.t3.micro",
                        20, false, null, "missing-subnet-group", null));

        assertEquals("DBSubnetGroupNotFoundFault", exception.getErrorCode());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(proxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(),
                any(), anyInt(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void engineCatalogueFamiliesMatchTheFamilyCreateComputes() {
        for (RdsEngineCatalog.EngineVersion version : RdsEngineCatalog.VERSIONS) {
            assertEquals(rdsService.expectedClusterParameterGroupFamily(version.engine(), version.version()),
                    version.family(), version.engine() + " " + version.version());
        }
    }

    @Test
    void engineCatalogueOffersEveryOrderableVersionAndOneDefaultPerEngine() {
        for (Map<String, String> option : rdsService.describeOrderableDbInstanceOptions(null, null, null)) {
            assertEquals(1, rdsService.describeDbEngineVersions(option.get("engine"), option.get("engineVersion"),
                    null, false, Map.of(), null, null).versions().stream()
                    .filter(v -> v.version().equals(option.get("engineVersion"))).count());
        }
        Map<String, Long> defaults = RdsEngineCatalog.VERSIONS.stream()
                .filter(RdsEngineCatalog.EngineVersion::isDefault)
                .collect(Collectors.groupingBy(RdsEngineCatalog.EngineVersion::engine, Collectors.counting()));
        RdsEngineCatalog.VERSIONS.forEach(v -> assertEquals(1L, defaults.get(v.engine()), v.engine()));
    }

    @Test
    void supportedFeatureNamesResolveEngineAliases() {
        assertEquals(List.of("S3_INTEGRATION"), RdsEngineCatalog.featureNamesForEngine("sqlserver-ee"));
        assertEquals(List.of("S3_INTEGRATION"), RdsEngineCatalog.featureNamesForEngine("SQLSERVER"));
        assertEquals(List.of(), RdsEngineCatalog.featureNamesForEngine("aurora"));
        assertEquals(List.of("s3Import", "s3Export", "Lambda"), RdsEngineCatalog.featureNamesForEngine("POSTGRES"));
        // An engine the catalogue does not list is not judged.
        assertNull(RdsEngineCatalog.featureNamesForEngine("oracle-ee"));
        assertNull(RdsEngineCatalog.featureNamesForEngine(null));
    }

    @Test
    void theDataApiTakesOnlyTheAuroraEngines() {
        RdsService.requireDataApiEngine("aurora-postgresql");
        RdsService.requireDataApiEngine("AURORA-MYSQL");
        for (String engine : new String[] {"aurora", "aurora-serverless", "aurora-postgresql-limitless", "postgres", null}) {
            AwsException refused = assertThrows(AwsException.class, () -> RdsService.requireDataApiEngine(engine));
            assertEquals("InvalidParameterCombination", refused.getErrorCode(), String.valueOf(engine));
        }
    }

    @Test
    void engineVersionsSortNumericallyForUpgradeTargets() {
        RdsEngineCatalog.EngineVersion pg163 = RdsEngineCatalog.VERSIONS.stream()
                .filter(v -> v.engine().equals("postgres") && v.version().equals("16.3")).findFirst().orElseThrow();
        assertEquals(List.of("16.14", "17.4", "18.1", "18.4"),
                RdsEngineCatalog.upgradeTargets(pg163).stream().map(RdsEngineCatalog.EngineVersion::version).toList());
    }

    @Test
    void describeOrderableDbInstanceOptionsFiltersByEngineVersionAndClass() {
        List<Map<String, String>> result = rdsService.describeOrderableDbInstanceOptions(
                "postgres", "18.1", "db.t3.micro");

        assertEquals(1, result.size());
        assertEquals("postgres", result.getFirst().get("engine"));
        assertEquals("18.1", result.getFirst().get("engineVersion"));
        assertEquals("db.t3.micro", result.getFirst().get("dbInstanceClass"));
    }

    @Test
    void describeOrderableDbInstanceOptionsIncludesModernGravitonPostgresClasses() {
        List<Map<String, String>> flociPinned = rdsService.describeOrderableDbInstanceOptions(
                "postgres", "18.1", "db.m8g.large");
        List<Map<String, String>> awsEquivalent = rdsService.describeOrderableDbInstanceOptions(
                "postgres", "18.4", "db.m8g.large");

        assertEquals(1, flociPinned.size());
        assertEquals("db.m8g.large", flociPinned.getFirst().get("dbInstanceClass"));
        assertEquals("18.1", flociPinned.getFirst().get("engineVersion"));
        assertEquals(1, awsEquivalent.size());
        assertEquals("db.m8g.large", awsEquivalent.getFirst().get("dbInstanceClass"));
        assertEquals("18.4", awsEquivalent.getFirst().get("engineVersion"));
    }

    @Test
    void describeOrderableDbInstanceOptionsIncludesCurrentSmallGravitonPostgresClass() {
        List<Map<String, String>> result = rdsService.describeOrderableDbInstanceOptions(
                "postgres", "16.14", "db.t4g.small");

        assertEquals(1, result.size());
        assertEquals("db.t4g.small", result.getFirst().get("dbInstanceClass"));
        assertEquals("16.14", result.getFirst().get("engineVersion"));
    }

    @Test
    void describeOrderableDbInstanceOptionsListsAuroraEngines() {
        List<String> auroraClasses = List.of("db.t3.medium", "db.t4g.medium", "db.r5.large", "db.r6g.large");

        List<Map<String, String>> mysql = rdsService.describeOrderableDbInstanceOptions("aurora-mysql", null, null);
        List<Map<String, String>> postgres = rdsService.describeOrderableDbInstanceOptions("aurora-postgresql", null, null);

        assertEquals(auroraClasses, mysql.stream().map(o -> o.get("dbInstanceClass")).toList());
        assertTrue(mysql.stream().allMatch(o -> "aurora-mysql".equals(o.get("engine"))
                && "8.0.mysql_aurora.3.05.2".equals(o.get("engineVersion"))));
        assertEquals(auroraClasses, postgres.stream().map(o -> o.get("dbInstanceClass")).toList());
        assertTrue(postgres.stream().allMatch(o -> "aurora-postgresql".equals(o.get("engine"))
                && "16.3".equals(o.get("engineVersion"))));
        assertEquals(1, rdsService.describeOrderableDbInstanceOptions(
                "aurora-postgresql", "16.3", "db.r6g.large").size());
    }

    @Test
    void deleteDbClusterFailsWhenMembersRemain() {
        DbCluster cluster = rdsService.createDbCluster("cluster1", "postgres", "13",
                "admin", "password", "dbname", false, null, null, null, false);
        cluster.getDbClusterMembers().add("instance-1");

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.deleteDbCluster("cluster1"));

        assertEquals("InvalidDBClusterStateFault", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("still has DB instances"));
    }

    @Test
    void mockModeCreatesClusterAvailableWithoutContainerOrProxy() {
        when(config.services().rds().mock()).thenReturn(true);

        DbCluster cluster = rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        assertEquals(DbInstanceStatus.AVAILABLE, cluster.getStatus());
        assertEquals("localhost", cluster.getEndpoint().address());
        assertTrue(cluster.getEndpoint().port() > 0);
        assertNull(cluster.getContainerId());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(proxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void createDbClusterAppliesServerlessV2Scaling() {
        when(config.services().rds().mock()).thenReturn(true);

        DbCluster cluster = rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null, null, null, false, "us-east-1",
                0.0, 16.0, 600);

        assertEquals(0.0, cluster.getServerlessV2MinCapacity());
        assertEquals(16.0, cluster.getServerlessV2MaxCapacity());
        assertEquals(600, cluster.getServerlessV2SecondsUntilAutoPause());
    }

    @Test
    void createDbClusterRejectsServerlessV2ScalingForNonAuroraEngines() {
        when(config.services().rds().mock()).thenReturn(true);

        for (String engine : List.of("postgres", "mysql", "mariadb")) {
            String clusterId = "cluster-" + engine;
            AwsException exception = assertThrows(AwsException.class,
                    () -> rdsService.createDbCluster(
                            clusterId, engine, null, "admin", "password", "dbname",
                            false, null, null, null, false, "us-east-1",
                            0.5, 16.0, null));

            assertEquals("InvalidParameterCombination", exception.getErrorCode());
            assertEquals(400, exception.getHttpStatus());
            assertEquals(
                    "Parameters that must not be used together were used together. "
                            + "Remove one of the conflicting parameters and try again.",
                    exception.getMessage());
            assertTrue(rdsService.listDbClusters(clusterId).isEmpty());
        }
    }

    @Test
    void createDbClusterDefaultsAndClearsServerlessV2AutoPauseInterval() {
        when(config.services().rds().mock()).thenReturn(true);

        DbCluster autoPauseCluster = rdsService.createDbCluster(
                "auto-pause", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null, null, null, false, "us-east-1",
                0.0, 16.0);
        DbCluster alwaysActiveCluster = rdsService.createDbCluster(
                "always-active", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null, null, null, false, "us-east-1",
                0.5, 16.0, 600);

        assertEquals(300, autoPauseCluster.getServerlessV2SecondsUntilAutoPause());
        assertNull(alwaysActiveCluster.getServerlessV2SecondsUntilAutoPause());
    }

    @Test
    void modifyDbClusterAppliesServerlessV2ScalingConfiguration() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null, null, null, false, "us-east-1",
                0.0, 16.0, 600);

        DbCluster widerRange = rdsService.modifyDbCluster(
                "cluster1", null, null, null, 32.0, null);

        assertEquals(0.0, widerRange.getServerlessV2MinCapacity());
        assertEquals(32.0, widerRange.getServerlessV2MaxCapacity());
        assertEquals(600, widerRange.getServerlessV2SecondsUntilAutoPause());

        DbCluster longerAutoPause = rdsService.modifyDbCluster(
                "cluster1", null, null, null, null, 900);

        assertEquals(0.0, longerAutoPause.getServerlessV2MinCapacity());
        assertEquals(32.0, longerAutoPause.getServerlessV2MaxCapacity());
        assertEquals(900, longerAutoPause.getServerlessV2SecondsUntilAutoPause());

        DbCluster alwaysActiveCluster = rdsService.modifyDbCluster(
                "cluster1", null, null, 0.5, null, null);
        assertEquals(0.5, alwaysActiveCluster.getServerlessV2MinCapacity());
        assertEquals(32.0, alwaysActiveCluster.getServerlessV2MaxCapacity());
        assertNull(alwaysActiveCluster.getServerlessV2SecondsUntilAutoPause());

        DbCluster autoPauseAgain = rdsService.modifyDbCluster(
                "cluster1", null, null, 0.0, null, null);
        assertEquals(300, autoPauseAgain.getServerlessV2SecondsUntilAutoPause());

        DbCluster passwordOnlyChange = rdsService.modifyDbCluster(
                "cluster1", "new-password", null);
        assertEquals(0.0, passwordOnlyChange.getServerlessV2MinCapacity());
        assertEquals(32.0, passwordOnlyChange.getServerlessV2MaxCapacity());
        assertEquals(300, passwordOnlyChange.getServerlessV2SecondsUntilAutoPause());
    }

    @Test
    void auroraClusterHandsItsAutoPauseIntervalToItsContainer() {
        DbCluster cluster = createAutoPauseCluster(rdsService, "paused", 600);

        verify(containerManager).configureAutoPause(eq(cluster.getDbClusterArn()), eq(600), any());

        rdsService.modifyDbCluster("paused", null, null, 0.5, null, null);
        verify(containerManager).configureAutoPause(eq(cluster.getDbClusterArn()), isNull(), any());
    }

    @Test
    void auroraClusterMayAutoPauseOnlyWithServerlessInstancesAndNothingHoldingItAwake() {
        DbCluster cluster = createAutoPauseCluster(rdsService, "paused", 300);
        AutoPauseListener listener = capturedAutoPauseListener(cluster);
        assertFalse(listener.mayPause(), "a cluster without instances has nothing to pause");

        createMember(rdsService, "paused-1", "db.serverless", "paused");
        assertTrue(listener.mayPause());

        createMember(rdsService, "paused-2", "db.r6g.large", "paused");
        assertFalse(listener.mayPause(), "a provisioned instance keeps the cluster awake");
        rdsService.deleteDbInstance("paused-2");
        assertTrue(listener.mayPause());

        rdsService.modifyDbCluster("paused", null, null, 0.5, null, null);
        assertFalse(listener.mayPause(), "a nonzero MinCapacity never pauses");
        rdsService.modifyDbCluster("paused", null, null, 0.0, null, null);
        assertTrue(listener.mayPause());

        rdsService.createGlobalCluster("global-1", "paused", null, null, null, null, null,
                Map.of(), "us-east-1");
        assertFalse(listener.mayPause(), "a global database keeps its primary awake");
    }

    @Test
    void auroraClusterBehindAnRdsProxyDoesNotAutoPause() {
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        RdsService service = proxyStoreService(regionResolver, config, new InMemoryStorage<>(),
                targetGroups, new InMemoryStorage<>(), new InMemoryStorage<>());
        DbCluster cluster = createAutoPauseCluster(service, "paused", 300);
        createMember(service, "paused-1", "db.serverless", "paused");
        AutoPauseListener listener = capturedAutoPauseListener(cluster);
        assertTrue(listener.mayPause());

        DbProxyTargetGroup targetGroup = persistedTargetGroup("app-proxy", "us-east-1", "123456789012", "abc");
        targetGroup.setTargets(List.of(new DbProxyTarget("TRACKED_CLUSTER", "paused",
                cluster.getDbClusterArn(), "localhost", 5432)));
        targetGroups.put("us-east-1::app-proxy", targetGroup);

        assertFalse(listener.mayPause(), "an RDS Proxy holds connections open to its targets");
    }

    @Test
    void autoPauseStepsAreRecordedAsEventsOfEachServerlessInstance() {
        DbCluster cluster = createAutoPauseCluster(rdsService, "paused", 300);
        DbInstance member = createMember(rdsService, "paused-1", "db.serverless", "paused");
        AutoPauseListener listener = capturedAutoPauseListener(cluster);
        Instant start = Instant.now();

        listener.onAutoPause(AutoPauseListener.Event.PAUSE_INITIATED, start);
        listener.onAutoPause(AutoPauseListener.Event.PAUSED, start.plusSeconds(1));
        listener.onAutoPause(AutoPauseListener.Event.STILL_PAUSED, start.plusSeconds(61));
        listener.onAutoPause(AutoPauseListener.Event.RESUME_INITIATED, start.plusSeconds(90));
        listener.onAutoPause(AutoPauseListener.Event.RESUMED, start.plusSeconds(91));

        List<RdsEvent> events = rdsService.describeEvents(
                "us-east-1", "paused-1", "db-instance", start.minusSeconds(1), start.plusSeconds(120), null);
        assertEquals(List.of(
                        "Initiated pause for the DB instance.",
                        "Successfully paused the DB instance.",
                        "Initiated resume for the DB instance.",
                        "Successfully resumed the DB instance."),
                events.stream().map(RdsEvent::message).toList());
        RdsEvent paused = events.get(1);
        assertEquals(List.of("notification", "serverless"), paused.eventCategories());
        assertEquals(member.getDbInstanceArn(), paused.sourceArn());
        assertEquals(start.plusSeconds(1), paused.date());
    }

    private static DbCluster createAutoPauseCluster(RdsService service, String id, int secondsUntilAutoPause) {
        return service.createDbCluster(id, "aurora-postgresql", "16.3", "admin", "password", "dbname",
                false, null, null, null, false, "us-east-1", 0.0, 4.0, secondsUntilAutoPause);
    }

    private static DbInstance createMember(RdsService service, String id, String instanceClass, String clusterId) {
        return service.createDbInstance(id, "aurora-postgresql", "16.3", null, null, "dbname",
                instanceClass, 20, false, null, null, clusterId);
    }

    private AutoPauseListener capturedAutoPauseListener(DbCluster cluster) {
        ArgumentCaptor<AutoPauseListener> listener = ArgumentCaptor.forClass(AutoPauseListener.class);
        verify(containerManager, atLeastOnce())
                .configureAutoPause(eq(cluster.getDbClusterArn()), any(), listener.capture());
        return listener.getValue();
    }

    @Test
    void modifyDbClusterRejectsServerlessV2ScalingForNonAuroraCluster() {
        when(config.services().rds().mock()).thenReturn(true);
        DbCluster cluster = rdsService.createDbCluster(
                "cluster1", "postgres", "16.3", "admin", "original-password",
                "dbname", false, null);

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.modifyDbCluster(
                        "cluster1", "new-password", true, 0.5, 16.0, null));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
        assertEquals(
                "Parameters that must not be used together were used together. "
                        + "Remove one of the conflicting parameters and try again.",
                exception.getMessage());
        assertEquals("original-password", cluster.getMasterPassword());
        assertFalse(cluster.isIamDatabaseAuthenticationEnabled());
        assertNull(cluster.getServerlessV2MinCapacity());
        assertNull(cluster.getServerlessV2MaxCapacity());
    }

    @Test
    void modifyDbClusterCanAddServerlessV2ScalingToExistingAuroraCluster() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        DbCluster cluster = rdsService.modifyDbCluster(
                "cluster1", null, null, 0.5, 16.0, null);

        assertEquals("aurora-postgresql", cluster.getEngineIdentifier());
        assertEquals(0.5, cluster.getServerlessV2MinCapacity());
        assertEquals(16.0, cluster.getServerlessV2MaxCapacity());
    }

    @Test
    void modifyDbClusterRejectsScalingWhenPersistedEngineIdentityIsMissing() {
        when(config.services().rds().mock()).thenReturn(true);
        DbCluster cluster = rdsService.createDbCluster(
                "cluster1", "aurora-postgresql", "16.3", "admin", "password",
                "dbname", false, null);
        cluster.setEngineIdentifier(null);

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.modifyDbCluster(
                        "cluster1", null, null, 0.5, 16.0, null));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
        assertNull(cluster.getServerlessV2MinCapacity());
        assertNull(cluster.getServerlessV2MaxCapacity());
    }

    @Test
    void modifyDbClusterRejectsPartialScalingWithoutAnExistingConfiguration() {
        when(config.services().rds().mock()).thenReturn(true);
        DbCluster cluster = rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "original-password", "dbname", false, null);

        assertThrows(AwsException.class, () -> rdsService.modifyDbCluster(
                "cluster1", "new-password", true, null, 16.0, null));

        assertEquals("original-password", cluster.getMasterPassword());
        assertFalse(cluster.isIamDatabaseAuthenticationEnabled());
        assertNull(cluster.getServerlessV2MinCapacity());
        assertNull(cluster.getServerlessV2MaxCapacity());
    }

    @Test
    void modifyDbClusterValidatesScalingBeforeApplyingOtherChanges() {
        when(config.services().rds().mock()).thenReturn(true);
        DbCluster cluster = rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "original-password", "dbname", false, null);

        assertThrows(AwsException.class, () -> rdsService.modifyDbCluster(
                "cluster1", "new-password", true, 0.0, 16.0, 299));

        assertEquals("original-password", cluster.getMasterPassword());
        assertFalse(cluster.isIamDatabaseAuthenticationEnabled());
        assertNull(cluster.getServerlessV2MinCapacity());
        assertNull(cluster.getServerlessV2MaxCapacity());
    }

    @Test
    void serverlessV2CapacityValidationEnforcesAcuConstraints() {
        // Non-half-step increment.
        assertThrows(AwsException.class, () -> rdsService.validateServerlessV2Capacity(0.3, 16.0));
        // Above the 256-ACU ceiling.
        assertThrows(AwsException.class, () -> rdsService.validateServerlessV2Capacity(0.5, 300.0));
        // AWS requires MaxCapacity to be greater than 0.5 ACUs.
        assertThrows(AwsException.class, () -> rdsService.validateServerlessV2Capacity(0.0, 0.5));
        // Non-finite values are not valid AWS Query numbers.
        assertThrows(AwsException.class, () -> rdsService.validateServerlessV2Capacity(Double.NaN, 16.0));
        assertThrows(AwsException.class, () -> rdsService.validateServerlessV2Capacity(0.5, Double.NaN));
        assertThrows(AwsException.class,
                () -> rdsService.validateServerlessV2Capacity(0.5, Double.POSITIVE_INFINITY));
        assertThrows(AwsException.class,
                () -> rdsService.validateServerlessV2Capacity(Double.NEGATIVE_INFINITY, 16.0));
        // MaxCapacity below MinCapacity.
        assertThrows(AwsException.class, () -> rdsService.validateServerlessV2Capacity(16.0, 8.0));
        // Valid: 0 (auto-pause), the 256 ceiling, and half-step values.
        assertDoesNotThrow(() -> rdsService.validateServerlessV2Capacity(0.0, 256.0));
        assertDoesNotThrow(() -> rdsService.validateServerlessV2Capacity(0.5, 128.0));
        // Both null is a no-op (not a Serverless v2 cluster).
        assertDoesNotThrow(() -> rdsService.validateServerlessV2Capacity(null, null));
        // A create-time or otherwise incomplete effective configuration requires both bounds.
        assertThrows(AwsException.class, () -> rdsService.validateServerlessV2Capacity(0.5, null));
        assertThrows(AwsException.class, () -> rdsService.validateServerlessV2Capacity(null, 16.0));
        assertThrows(AwsException.class,
                () -> rdsService.validateServerlessV2ScalingConfiguration(0.0, 16.0, 299));
        assertThrows(AwsException.class,
                () -> rdsService.validateServerlessV2ScalingConfiguration(0.0, 16.0, 86_401));
        assertThrows(AwsException.class,
                () -> rdsService.validateServerlessV2ScalingConfiguration(null, null, 300));
        assertEquals(300,
                rdsService.validateServerlessV2ScalingConfiguration(0.0, 16.0, null));
        assertEquals(86_400,
                rdsService.validateServerlessV2ScalingConfiguration(0.0, 16.0, 86_400));
        assertNull(rdsService.validateServerlessV2ScalingConfiguration(0.5, 16.0, 600));
    }

    @Test
    void mockModeCreatesClusterInstanceAvailableWithoutContainer() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        DbInstance instance = rdsService.createDbInstance("inst1", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless",
                0, false, null, null, "cluster1");

        assertEquals(DbInstanceStatus.AVAILABLE, instance.getStatus());
        assertEquals("localhost", instance.getEndpoint().address());
        // No Docker volume name may be persisted: the mock cluster has a null volume id, so the
        // fallback would fabricate a name that a later non-mock restore could try to reference.
        assertNull(instance.getDockerVolumeName());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(proxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------
    // No Docker daemon reachable (Floci inside Docker with no mounted socket)
    // ------------------------------------------------------------

    @Test
    void createDbInstanceSucceedsAsMetadataWhenNoDockerDaemonIsReachable() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);

        DbInstance instance = rdsService.createDbInstance("probe-db", "postgres", "16.3",
                "probeadmin", "ProbePassw0rd!", "dbname", "db.t3.micro",
                20, false, null, null, null, false, null,
                Map.of("team", "probe1"));

        assertEquals(DbInstanceStatus.AVAILABLE, instance.getStatus());
        assertEquals("arn:aws:rds:us-east-1:123456789012:db:probe-db", instance.getDbInstanceArn());
        assertNotNull(instance.getEndpoint());
        assertEquals("probe1", instance.getTags().get("team"));
        // Nothing was started, so no runtime is claimed; the storage identity is kept for the retry.
        assertNull(instance.getContainerId());
        assertNull(instance.getContainerHost());
        assertEquals(0, instance.getContainerPort());
        assertNotNull(instance.getVolumeId());
        verify(proxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void instanceMetadataCrudWorksWhenNoDockerDaemonIsReachable() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);

        DbInstance created = rdsService.createDbInstance("probe-db", "postgres", "16.3",
                "probeadmin", "ProbePassw0rd!", "dbname", "db.t3.micro",
                20, false, null, null, null, false, null,
                Map.of("team", "probe1"));

        assertEquals(1, rdsService.listDbInstances("probe-db").size());
        assertEquals("probe1", rdsService.listTagsForResource(created.getDbInstanceArn()).get("team"));

        rdsService.addTagsToResource(created.getDbInstanceArn(), Map.of("Name", "probe-db"), "us-east-1");
        assertEquals("probe-db", rdsService.listTagsForResource(created.getDbInstanceArn()).get("Name"));

        assertEquals(DbInstanceStatus.AVAILABLE,
                rdsService.modifyDbInstance("probe-db", "NewPassw0rd!", null, null).getStatus());
        verify(containerManager, never()).rotateMasterPassword(any(), any(), any(), any(), any(), any());

        rdsService.deleteDbInstance("probe-db");
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("probe-db"));
        // Cleanup must not reach for a container or volume that was never created.
        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).stopByRuntimeId(any());
        verify(containerManager, never()).removeVolume(any(), any(), any());
    }

    @Test
    void deleteStillRemovesTheVolumeWhenADaemonIsReachableAgain() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        DbInstance created = rdsService.createDbInstance("probe-db", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        // The daemon is back, so whatever Docker holds for this record is cleaned up as before.
        when(containerManager.isDockerReachable()).thenReturn(true);
        rdsService.deleteDbInstance("probe-db");

        verify(containerManager, never()).stop(any());
        verify(containerManager).stopByRuntimeId(created.getDbInstanceArn());
        verify(containerManager).removeVolume(
                eq(created.getDbInstanceArn()), any(), eq(created.getDockerVolumeName()));
    }

    @Test
    void createDbClusterAndMemberSucceedAsMetadataWhenNoDockerDaemonIsReachable() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);

        DbCluster cluster = rdsService.createDbCluster("probe-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        DbInstance member = rdsService.createDbInstance("probe-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless",
                0, false, null, null, "probe-cluster");

        assertEquals(DbInstanceStatus.AVAILABLE, cluster.getStatus());
        assertNull(cluster.getContainerId());
        assertNotNull(cluster.getVolumeId());
        assertEquals(DbInstanceStatus.AVAILABLE, member.getStatus());
        assertNull(member.getContainerId());
        verify(proxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());

        rdsService.deleteDbInstance("probe-member");
        rdsService.deleteDbCluster("probe-cluster");
        assertThrows(AwsException.class, () -> rdsService.getDbCluster("probe-cluster"));
        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).removeVolume(any(), any(), any());
    }

    @Test
    void backendIsRetriedOncePerCallSoTheContainerStartsWhenADaemonAppears() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        DbInstance created = rdsService.createDbInstance("probe-db", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        assertNull(rdsService.ensureInstanceBackend("probe-db", "us-east-1").getContainerId());
        created.setStatus(DbInstanceStatus.FAILED);

        // A Docker daemon appears.
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("late-container", created.getDbInstanceArn(),
                        "probe-db", "127.0.0.1", 15432));

        DbInstance started = rdsService.ensureInstanceBackend("probe-db", "us-east-1");
        assertEquals(DbInstanceStatus.AVAILABLE, started.getStatus());
        assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbInstance("probe-db").getStatus());
        assertEquals("late-container", started.getContainerId());
        assertEquals("127.0.0.1", started.getContainerHost());
        assertEquals(15432, started.getContainerPort());
        assertEquals(created.getDockerVolumeName(), started.getDockerVolumeName());
        // The create and both retries use the record's own storage identity.
        verify(containerManager, times(3)).tryStart(
                eq(created.getDbInstanceArn()), eq("probe-db"),
                eq(created.getContainerStorageResourceId()), eq(created.getDockerVolumeName()),
                eq(DatabaseEngine.POSTGRES), eq("postgres:16.3-alpine"),
                eq("admin"), eq("password"), eq("dbname"), any());
        verify(proxyManager).startProxy(
                eq("rds-resource:" + created.getDbInstanceArn()), eq(created.getDbInstanceArn()),
                eq(DatabaseEngine.POSTGRES), eq(false), eq(created.getProxyPort()),
                eq("127.0.0.1"), eq(15432), any(),
                eq("admin"), eq("password"), eq("dbname"), any(), any());

        // Already backed, so a further call is a no-op rather than a second container. Three
        // calls in total: the create, the retry that found no daemon, and the retry that started it.
        rdsService.ensureInstanceBackend("probe-db", "us-east-1");
        verify(containerManager, times(3))
                .tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void retryLeavesTheRecordWithoutABackendWhenTheProxyDoesNotStart() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        DbInstance created = rdsService.createDbInstance("probe-db", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);
        RdsContainerHandle late = new RdsContainerHandle("late-container", created.getDbInstanceArn(),
                "probe-db", "127.0.0.1", 15432);
        created.setStatus(DbInstanceStatus.FAILED);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(late);
        doThrow(new IllegalStateException("port in use")).doNothing()
                .when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());

        assertThrows(IllegalStateException.class,
                () -> rdsService.ensureInstanceBackend("probe-db", "us-east-1"));

        // The container is stopped and the record still says it has no backend, so the next
        // call retries both halves instead of returning a container nothing listens on.
        verify(containerManager).stop(late);
        assertNull(rdsService.getDbInstance("probe-db").getContainerId());
        assertEquals(DbInstanceStatus.FAILED, rdsService.getDbInstance("probe-db").getStatus());

        DbInstance started = rdsService.ensureInstanceBackend("probe-db", "us-east-1");
        assertEquals(DbInstanceStatus.AVAILABLE, started.getStatus());
        assertEquals("late-container", started.getContainerId());
        verify(containerManager, times(3))
                .tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void clusterMemberBackendIsRetriedThroughItsCluster() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        DbCluster cluster = rdsService.createDbCluster("probe-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        DbInstance member = rdsService.createDbInstance("probe-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless",
                0, false, null, null, "probe-cluster");

        cluster.setStatus(DbInstanceStatus.FAILED);
        member.setStatus(DbInstanceStatus.FAILED);

        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("late-cluster-container", cluster.getDbClusterArn(),
                        "probe-cluster", "127.0.0.1", 15432));

        DbInstance started = rdsService.ensureInstanceBackend("probe-member", "us-east-1");

        assertEquals(DbInstanceStatus.AVAILABLE, started.getStatus());
        assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbCluster("probe-cluster").getStatus());

        assertEquals("late-cluster-container", started.getContainerId());
        assertEquals("late-cluster-container",
                rdsService.getDbCluster("probe-cluster").getContainerId());
        verify(containerManager, times(2)).tryStart(
                eq(cluster.getDbClusterArn()), eq("probe-cluster"), any(), any(),
                eq(DatabaseEngine.POSTGRES), any(), eq("admin"), eq("password"), eq("dbname"), any());
        verify(proxyManager).startProxy(
                eq("rds-resource:" + cluster.getDbClusterArn()), eq(cluster.getDbClusterArn()),
                any(), anyBoolean(), eq(cluster.getProxyPort()), eq("127.0.0.1"), eq(15432),
                any(), any(), any(), any(), any(), any());
        verify(proxyManager).startProxy(
                eq("rds-resource:" + member.getDbInstanceArn()), eq(cluster.getDbClusterArn()),
                any(), anyBoolean(), eq(member.getProxyPort()), eq("127.0.0.1"), eq(15432),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void rebootRetriesTheBackendForAnInstanceCreatedWithoutADaemon() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        DbInstance created = rdsService.createDbInstance("probe-db", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("late-container", created.getDbInstanceArn(),
                        "probe-db", "127.0.0.1", 15432));

        DbInstance rebooted = rdsService.rebootDbInstance("probe-db");

        assertEquals(DbInstanceStatus.AVAILABLE, rebooted.getStatus());
        assertEquals("late-container", rebooted.getContainerId());
        // There was no container to stop, only one to start.
        verify(containerManager, never()).stop(any());
        verify(proxyManager).startProxy(
                eq("rds-resource:" + created.getDbInstanceArn()), eq(created.getDbInstanceArn()),
                any(), anyBoolean(), eq(created.getProxyPort()), eq("127.0.0.1"), eq(15432),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void restoreKeepsInstanceAvailableWhenNoDockerDaemonIsReachable() {
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();

        RdsService initialService = newService(containerManager, proxyManager,
                instances, clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        DbInstance created = initialService.createDbInstance("mydb", "postgres", "16.3",
                "admin", "secret", "app", "db.t3.micro",
                20, false, null, null, null, null, false);

        RdsContainerManager daemonlessContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager daemonlessProxyManager = mock(RdsProxyManager.class);
        when(daemonlessContainerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);

        RdsService restoredService = newService(daemonlessContainerManager, daemonlessProxyManager,
                instances, clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        restoredService.restorePersistedRuntime();

        DbInstance restored = restoredService.getDbInstance("mydb");
        assertEquals(DbInstanceStatus.AVAILABLE, restored.getStatus());
        assertEquals(created.getProxyPort(), restored.getProxyPort());
        assertEquals(created.getProxyPort(), restored.getEndpoint().port());
        assertNull(restored.getContainerId());
        verify(daemonlessProxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(),
                any(), anyInt(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void restoreKeepsClusterAndMemberAvailableWhenNoDockerDaemonIsReachable() {
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();

        RdsService initialService = newService(containerManager, proxyManager,
                instances, clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        initialService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null, null, null, false);
        initialService.createDbInstance("member1", "aurora-postgresql", "16.3",
                null, null, "app", "db.t3.medium",
                20, false, null, null, "cluster1", null, false);

        RdsContainerManager daemonlessContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager daemonlessProxyManager = mock(RdsProxyManager.class);
        when(daemonlessContainerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);

        RdsService restoredService = newService(daemonlessContainerManager, daemonlessProxyManager,
                instances, clusters, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        restoredService.restorePersistedRuntime();

        assertEquals(DbInstanceStatus.AVAILABLE, restoredService.getDbCluster("cluster1").getStatus());
        DbInstance restoredMember = restoredService.getDbInstance("member1");
        assertEquals(DbInstanceStatus.AVAILABLE, restoredMember.getStatus());
        assertNull(restoredMember.getContainerId());
        verify(daemonlessProxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(),
                any(), anyInt(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void mockModeCreatesStandaloneInstanceAvailableWithoutContainer() {
        when(config.services().rds().mock()).thenReturn(true);

        DbInstance instance = rdsService.createDbInstance("standalone", "postgres", "16",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        assertEquals(DbInstanceStatus.AVAILABLE, instance.getStatus());
        assertNull(instance.getContainerId());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void mockModeDeleteClusterSkipsDockerCleanup() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        rdsService.deleteDbCluster("cluster1");

        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).removeVolume(any(), any(), any());
    }

    @Test
    void mockModeDeleteStandaloneInstanceSkipsDockerCleanup() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbInstance("standalone", "postgres", "16",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        rdsService.deleteDbInstance("standalone");

        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).removeVolume(any(), any(), any());
    }

    @Test
    void mockModeAssignsDistinctEndpointPorts() {
        when(config.services().rds().mock()).thenReturn(true);

        DbCluster a = rdsService.createDbCluster("cluster-a", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        DbCluster b = rdsService.createDbCluster("cluster-b", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);

        assertNotEquals(a.getEndpoint().port(), b.getEndpoint().port());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedStopsDoNotPublishSuccessfulLifecycleEvents(boolean cluster) {
        String id = "failed-stop";
        createLifecycleResource(id, cluster);
        doThrow(new IllegalStateException("backend stop failed")).when(containerManager).stop(any());
        assertThrows(IllegalStateException.class, () -> stopLifecycleResource(id, cluster));
        verifyNoInteractions(eventBridgeService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedStartsDoNotPublishSuccessfulLifecycleEvents(boolean cluster) {
        String id = "failed-start";
        createLifecycleResource(id, cluster);
        stopLifecycleResource(id, cluster);
        clearInvocations(eventBridgeService);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("backend start failed"));
        assertThrows(IllegalStateException.class, () -> {
            if (cluster) {
                rdsService.startDbCluster(id, "us-east-1");
            } else {
                rdsService.startDbInstance(id);
            }
        });
        verifyNoInteractions(eventBridgeService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lifecycleDeliveryRunsAfterReleasingResourceAndServiceLocks(boolean cluster) {
        String id = "unlocked-delivery";
        createLifecycleResource(id, cluster);
        Object resource = cluster ? rdsService.getDbCluster(id, "us-east-1") : rdsService.getDbInstance(id);
        doAnswer(invocation -> {
            assertFalse(Thread.holdsLock(rdsService));
            assertFalse(Thread.holdsLock(resource));
            return null;
        }).when(eventBridgeService).publishServiceEvent(anyString(), anyString(), anyString(), anyString(), anyString());
        stopLifecycleResource(id, cluster);
        verify(eventBridgeService, times(cluster ? 2 : 1))
                .publishServiceEvent(eq("aws.rds"), anyString(), anyString(), anyString(), eq("us-east-1"));
    }

    private void createLifecycleResource(String id, boolean cluster) {
        if (cluster) {
            rdsService.createDbCluster(id, "aurora-postgresql", "16.3",
                    "admin", "password", "dbname", false, null);
            rdsService.createDbInstance(id + "-member", "aurora-postgresql", "16.3",
                    null, null, null, "db.r6g.large", 20, false, null, null, id);
        } else {
            rdsService.createDbInstance(id, "postgres", "16", "admin", "password", "dbname",
                    "db.t3.micro", 20, false, null, null, null);
        }
    }

    private void stopLifecycleResource(String id, boolean cluster) {
        if (cluster) {
            rdsService.stopDbCluster(id, "us-east-1");
        } else {
            rdsService.stopDbInstance(id, null);
        }
    }

    @Test
    void stopAndStartDbInstanceReleaseAndRestoreTheContainerOnTheSameVolume() {
        DbInstance created = rdsService.createDbInstance("standalone", "postgres", "16",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);
        String volume = created.getDockerVolumeName();
        int port = created.getEndpoint().port();

        DbInstance stopping = rdsService.stopDbInstance("standalone", null);
        assertEquals(DbInstanceStatus.STOPPING, stopping.getStatus());
        DbInstance stopped = rdsService.getDbInstance("standalone");
        assertEquals(DbInstanceStatus.STOPPED, stopped.getStatus());
        assertNull(stopped.getContainerId());
        assertEquals(volume, stopped.getDockerVolumeName());
        assertEquals(port, stopped.getEndpoint().port());
        verify(containerManager).stop(any());
        verify(proxyManager).stopProxy(any());

        assertEquals("InvalidDBInstanceState", assertThrows(AwsException.class,
                () -> rdsService.stopDbInstance("standalone", null)).getErrorCode());
        assertEquals("InvalidDBInstanceState", assertThrows(AwsException.class,
                () -> rdsService.modifyDbInstance("standalone", "new-password", null, null, null, null, null)).getErrorCode());

        DbInstance starting = rdsService.startDbInstance("standalone");
        assertEquals(DbInstanceStatus.STARTING, starting.getStatus());
        DbInstance started = rdsService.getDbInstance("standalone");
        assertEquals(DbInstanceStatus.AVAILABLE, started.getStatus());
        assertEquals("cont-id", started.getContainerId());
        assertEquals(port, started.getEndpoint().port());
        verify(containerManager, times(2)).tryStart(any(), any(), any(), eq(volume), any(), any(), any(), any(), any(), any());
        verify(proxyManager, times(2)).startProxy(any(), any(), any(), anyBoolean(), eq(port), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        assertEquals("InvalidDBInstanceState", assertThrows(AwsException.class,
                () -> rdsService.startDbInstance("standalone")).getErrorCode());
    }

    @Test
    void pointInTimeRestoreFailsAndCleansUpWhenTheTargetContainerDidNotStart() {
        rdsService.createDbInstance("pitr-source", "postgres", "16",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);
        rdsService.createDbCluster("pitr-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        // The target's container fails to start, so there is nothing to copy the source into.
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);

        AwsException instanceFault = assertThrows(AwsException.class, () -> rdsService.restoreDbInstanceToPointInTime(
                new PointInTimeRestoreRequest("pitr-target", "pitr-source", null, null, null, true,
                        null, null, null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, Map.of()),
                "us-east-1"));
        assertEquals("InvalidDBInstanceState", instanceFault.getErrorCode());
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.getDbInstance("pitr-target")).getErrorCode());

        AwsException clusterFault = assertThrows(AwsException.class, () -> rdsService.restoreDbClusterToPointInTime(
                "pitr-cluster-target", "pitr-cluster", null, null, null, true,
                null, null, null, null, null, false, Map.of(), "us-east-1"));
        assertEquals("InvalidDBClusterStateFault", clusterFault.getErrorCode());
        assertEquals("DBClusterNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.getDbCluster("pitr-cluster-target")).getErrorCode());
        verify(containerManager, never()).createPostgresSnapshot(any(), any());
    }

    @Test
    void stopDbInstanceTakesTheRequestedSnapshotFirst() {
        rdsService.createDbInstance("standalone", "postgres", "16",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");

        rdsService.stopDbInstance("standalone", "before-stop");

        assertEquals("available", rdsService.describeDbSnapshots("before-stop", null).iterator().next().getStatus());
        assertEquals(DbInstanceStatus.STOPPED, rdsService.getDbInstance("standalone").getStatus());
    }

    @Test
    void stopDbInstanceRefusesClusterMembersAndReplicas() {
        rdsService.createDbCluster("aurora-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        rdsService.createDbInstance("aurora-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.r6g.large",
                20, false, null, null, "aurora-cluster", null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());
        AwsException member = assertThrows(AwsException.class, () -> rdsService.stopDbInstance("aurora-member", null));
        assertEquals("InvalidDBClusterStateFault", member.getErrorCode());
        assertTrue(member.getMessage().contains("StopDBCluster"));
        // A stopped cluster's member cannot be started on its own either.
        rdsService.stopDbCluster("aurora-cluster", "us-east-1");
        AwsException startMember = assertThrows(AwsException.class, () -> rdsService.startDbInstance("aurora-member"));
        assertEquals("InvalidDBClusterStateFault", startMember.getErrorCode());
        assertTrue(startMember.getMessage().contains("StartDBCluster"));
        assertEquals(DbInstanceStatus.STOPPED, rdsService.getDbInstance("aurora-member").getStatus());
        rdsService.startDbCluster("aurora-cluster", "us-east-1");

        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> new RdsContainerHandle(
                        "cont-" + invocation.getArgument(1), invocation.getArgument(1), "localhost", 5432));
        createPostgresSource("primary");
        when(containerManager.createPostgresSnapshot("cont-primary", "admin")).thenReturn("DUMP");
        rdsService.createDbInstanceReadReplica(replicaRequest("primary-replica", "primary"), null);
        assertEquals("InvalidDBInstanceState", assertThrows(AwsException.class,
                () -> rdsService.stopDbInstance("primary", null)).getErrorCode());
        assertEquals("InvalidDBInstanceState", assertThrows(AwsException.class,
                () -> rdsService.stopDbInstance("primary-replica", null)).getErrorCode());
    }

    @Test
    void stopStartAndRebootDbClusterCarryTheMembersAlong() {
        DbCluster created = rdsService.createDbCluster("aurora-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        rdsService.createDbInstance("aurora-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.r6g.large",
                20, false, null, null, "aurora-cluster", null, false, false, null,
                Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());
        int port = created.getEndpoint().port();

        DbCluster stopping = rdsService.stopDbCluster("aurora-cluster", "us-east-1");
        assertEquals(DbInstanceStatus.STOPPING, stopping.getStatus());
        assertEquals(DbInstanceStatus.STOPPED, rdsService.getDbCluster("aurora-cluster").getStatus());
        assertEquals(DbInstanceStatus.STOPPED, rdsService.getDbInstance("aurora-member").getStatus());
        assertNull(rdsService.getDbCluster("aurora-cluster").getContainerId());
        assertEquals("InvalidDBClusterStateFault", assertThrows(AwsException.class,
                () -> rdsService.stopDbCluster("aurora-cluster", "us-east-1")).getErrorCode());
        assertEquals("InvalidDBClusterStateFault", assertThrows(AwsException.class,
                () -> rdsService.rebootDbCluster("aurora-cluster", "us-east-1")).getErrorCode());

        DbCluster starting = rdsService.startDbCluster("aurora-cluster", "us-east-1");
        assertEquals(DbInstanceStatus.STARTING, starting.getStatus());
        DbCluster started = rdsService.getDbCluster("aurora-cluster");
        assertEquals(DbInstanceStatus.AVAILABLE, started.getStatus());
        assertEquals(port, started.getEndpoint().port());
        assertEquals("cont-id", started.getContainerId());
        assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbInstance("aurora-member").getStatus());
        assertEquals("InvalidDBClusterStateFault", assertThrows(AwsException.class,
                () -> rdsService.startDbCluster("aurora-cluster", "us-east-1")).getErrorCode());

        DbCluster rebooting = rdsService.rebootDbCluster("aurora-cluster", "us-east-1");
        assertEquals(DbInstanceStatus.REBOOTING, rebooting.getStatus());
        assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbCluster("aurora-cluster").getStatus());
        assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbInstance("aurora-member").getStatus());
        // create, start and reboot each brought the cluster container up once.
        verify(containerManager, times(3)).tryStart(eq(created.getDbClusterArn()), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals("DBClusterNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.stopDbCluster("absent", "us-east-1")).getErrorCode());
    }

    @Test
    void mockModeStopAndStartTouchNoContainerOrProxy() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbInstance("standalone", "postgres", "16",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        rdsService.stopDbInstance("standalone", null);
        assertEquals(DbInstanceStatus.STOPPED, rdsService.getDbInstance("standalone").getStatus());
        rdsService.startDbInstance("standalone");
        assertEquals(DbInstanceStatus.AVAILABLE, rdsService.getDbInstance("standalone").getStatus());
        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(proxyManager, never()).stopProxy(any());
    }

    @Test
    void mockModeRebootSkipsContainerAndProxy() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbInstance("standalone", "postgres", "16",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null);

        DbInstance rebooted = rdsService.rebootDbInstance("standalone");

        assertEquals(DbInstanceStatus.AVAILABLE, rebooted.getStatus());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(containerManager, never()).stop(any());
        verify(proxyManager, never()).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void rebootStopsBeforeRestartAndPersistsFailedStatusWhenCleanupFails() {
        DbInstance instance = rdsService.createDbInstance(
                "standalone", "postgres", "16", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null);
        doThrow(new IllegalStateException("Docker cleanup failed"))
                .when(containerManager).stop(any());

        assertThrows(IllegalStateException.class, () ->
                rdsService.rebootDbInstance("standalone"));

        DbInstance failed = rdsService.getDbInstance("standalone");
        assertEquals(DbInstanceStatus.FAILED, failed.getStatus());
        assertEquals(instance.getContainerId(), failed.getContainerId());
        verify(containerManager, times(1)).tryStart(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(proxyManager).stopProxy("rds-resource:" + instance.getDbInstanceArn());
    }

    @Test
    void createDbClusterRejectsUnknownClusterParameterGroup() {
        AwsException exception = assertThrows(AwsException.class, () -> rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, "does-not-exist"));

        assertEquals("DBClusterParameterGroupNotFound", exception.getErrorCode());
        assertEquals("DBClusterParameterGroupName doesn't refer to an existing DB cluster parameter group.", exception.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
            "aurora-mysql, 5.7.mysql_aurora.2.12.4, aurora-mysql5.7",
            "aurora-mysql, 8.0.mysql_aurora.3.10.0, aurora-mysql8.0",
            "aurora-mysql, 8.4.mysql_aurora.8.4.7, aurora-mysql8.4",
            "aurora-postgresql, 11.21, aurora-postgresql11",
            "aurora-postgresql, 12.22, aurora-postgresql12",
            "aurora-postgresql, 13.18, aurora-postgresql13",
            "aurora-postgresql, 14.15, aurora-postgresql14",
            "aurora-postgresql, 15.10, aurora-postgresql15",
            "aurora-postgresql, 16.4, aurora-postgresql16",
            "aurora-postgresql, 17.4, aurora-postgresql17",
            "aurora-postgresql, 18.3, aurora-postgresql18",
            "mysql, 8.0.36, mysql8.0",
            "mysql, 8.4.7, mysql8.4",
            "postgres, 13.20, postgres13",
            "postgres, 14.17, postgres14",
            "postgres, 15.12, postgres15",
            "postgres, 16.8, postgres16",
            "postgres, 17.4, postgres17",
            "postgres, 18.1, postgres18"
    })
    void createDbClusterAcceptsCurrentAwsDefaultClusterParameterGroups(
            String engine, String engineVersion, String family) {
        String groupName = "default." + family;

        DbCluster cluster = rdsService.createDbCluster("cluster", engine, engineVersion,
                "admin", "password", "coredb", false, groupName);

        assertEquals("cluster", cluster.getDbClusterIdentifier());
        assertEquals(family, rdsService.getDbClusterParameterGroup(groupName).getDbParameterGroupFamily());
    }

    @Test
    void createDbClusterRejectsUnsupportedAwsDefaultClusterParameterGroup() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbCluster("aurora-cluster", "aurora-postgresql", "16.4",
                        "admin", "password", "coredb", false,
                        "default.aurora-postgresql999"));

        assertEquals("DBClusterParameterGroupNotFound", exception.getErrorCode());
    }

    @Test
    void listDbClusterParameterGroupsAlwaysIncludesStableManagedDefaults() {
        List<String> before = rdsService.listDbClusterParameterGroups(null).stream()
                .map(group -> group.getDbClusterParameterGroupName()
                        + ":" + group.getDbParameterGroupFamily())
                .toList();

        Collection<DbClusterParameterGroup> groups =
                rdsService.listDbClusterParameterGroups("default.aurora-postgresql16");

        assertEquals(1, groups.size());
        DbClusterParameterGroup group = groups.iterator().next();
        assertEquals("default.aurora-postgresql16", group.getDbClusterParameterGroupName());
        assertEquals("aurora-postgresql16", group.getDbParameterGroupFamily());
        assertEquals("Default cluster parameter group", group.getDescription());
        List<String> after = rdsService.listDbClusterParameterGroups(null).stream()
                .map(item -> item.getDbClusterParameterGroupName()
                        + ":" + item.getDbParameterGroupFamily())
                .toList();
        assertEquals(CURRENT_MANAGED_CLUSTER_PARAMETER_GROUP_FAMILIES.stream()
                .map(family -> "default." + family + ":" + family)
                .toList(), before);
        assertEquals(before, after);
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "eu-west-2,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void managedClusterParameterGroupsCarryRegionAndPartitionScopedArns(String region, String partition) {
        for (DbClusterParameterGroup group : rdsService.listDbClusterParameterGroups(null, region)) {
            String name = group.getDbClusterParameterGroupName();
            String expectedArn = "arn:" + partition + ":rds:" + region + ":123456789012:cluster-pg:" + name;
            assertEquals(expectedArn, group.getDbClusterParameterGroupArn());
            assertEquals(expectedArn, rdsService.getDbClusterParameterGroup(name, region).getDbClusterParameterGroupArn());
        }
    }

    @Test
    void unsupportedManagedDefaultNamesAreNotFabricatedByReads() {
        List<String> before = rdsService.listDbClusterParameterGroups(null).stream()
                .map(DbClusterParameterGroup::getDbClusterParameterGroupName)
                .toList();

        for (String name : List.of("default.", "default.not-a-real-family",
                "default.aurora-postgresql999", "default.mariadb11.2")) {
            AwsException exception = assertThrows(
                    AwsException.class, () -> rdsService.getDbClusterParameterGroup(name));
            assertEquals("DBClusterParameterGroupNotFound", exception.getErrorCode());
        }

        assertEquals(before, rdsService.listDbClusterParameterGroups(null).stream()
                .map(DbClusterParameterGroup::getDbClusterParameterGroupName)
                .toList());
    }

    @Test
    void namedClusterParameterGroupListingUsesAwsNotFoundCode() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.listDbClusterParameterGroups("default.not-a-real-family"));

        assertEquals("DBParameterGroupNotFound", exception.getErrorCode());
        assertEquals("DBParameterGroupName doesn't refer to an existing DB parameter group.",
                exception.getMessage());
        assertEquals(404, exception.getHttpStatus());
    }

    /** Not observable through Describe (re-modify rewrites the method), so assert the stored map. */
    @Test
    void resetClearsStoredApplyMethods() {
        Map<String, String> params = Map.of("a", "1", "b", "2");
        Map<String, String> methods = Map.of("a", "pending-reboot", "b", "pending-reboot");
        rdsService.createDbParameterGroup("reset-pg", "mysql8.0", "d");
        rdsService.modifyDbParameterGroup("reset-pg", params, methods, "us-east-1");
        assertEquals(Set.of("b"), rdsService.resetDbParameterGroup("reset-pg", false, List.of("a"), "us-east-1")
                .getApplyMethods().keySet());
        assertTrue(rdsService.resetDbParameterGroup("reset-pg", true, List.of(), "us-east-1")
                .getApplyMethods().isEmpty());

        rdsService.createDbClusterParameterGroup("reset-cpg", "aurora-mysql8.0", "d");
        rdsService.modifyDbClusterParameterGroup("reset-cpg", params, methods, "us-east-1");
        assertEquals(Set.of("b"), rdsService.resetDbClusterParameterGroup("reset-cpg", false, List.of("a"), "us-east-1")
                .getApplyMethods().keySet());
        assertTrue(rdsService.resetDbClusterParameterGroup("reset-cpg", true, List.of(), "us-east-1")
                .getApplyMethods().isEmpty());
    }

    @Test
    void createDbClusterRejectsIncompatibleClusterParameterGroupFamily() {
        rdsService.createDbClusterParameterGroup("cpg1", "aurora-mysql8.0", "test group");

        AwsException exception = assertThrows(AwsException.class, () -> rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, "cpg1"));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
        assertEquals("Parameters that must not be used together were used together. Remove one of the conflicting parameters and try again.",
                exception.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
            "aurora-postgresql, 16.4, default.aurora-postgresql15",
            "aurora-mysql, 8.0.mysql_aurora.3.10.0, default.aurora-mysql5.7",
            "postgres, 16.8, default.postgres15",
            "mysql, 8.4.7, default.mysql8.0"
    })
    void createDbClusterRejectsManagedDefaultFromAnotherMajorVersion(
            String engine, String engineVersion, String groupName) {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbCluster("cluster", engine, engineVersion,
                        "admin", "password", "coredb", false, groupName));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
    }

    @Test
    void createDbClusterParameterGroupRoundTrip() {
        DbClusterParameterGroup created = rdsService.createDbClusterParameterGroup(
                "cpg1", "aurora-postgresql16", "test cluster group");

        assertEquals("cpg1", created.getDbClusterParameterGroupName());
        assertEquals("aurora-postgresql16", created.getDbParameterGroupFamily());

        DbClusterParameterGroup fetched = rdsService.getDbClusterParameterGroup("cpg1");
        assertEquals("cpg1", fetched.getDbClusterParameterGroupName());

        Collection<DbClusterParameterGroup> listed = rdsService.listDbClusterParameterGroups(null);
        List<String> names = listed.stream()
                .map(DbClusterParameterGroup::getDbClusterParameterGroupName)
                .toList();
        assertEquals(CURRENT_MANAGED_CLUSTER_PARAMETER_GROUP_FAMILIES.size() + 1, names.size());
        assertTrue(names.containsAll(CURRENT_MANAGED_CLUSTER_PARAMETER_GROUP_FAMILIES.stream()
                .map(family -> "default." + family)
                .toList()));
        assertTrue(names.contains("cpg1"));
    }

    @Test
    void createDbClusterParameterGroupRejectsManagedDefaultName() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbClusterParameterGroup(
                        "default.aurora-postgresql16", "aurora-postgresql16", "shadow"));

        assertEquals("DBParameterGroupAlreadyExists", exception.getErrorCode());
    }

    @Test
    void persistedManagedDefaultOverridesCatalogWithoutDuplication() {
        StorageBackend<String, DbClusterParameterGroup> clusterGroups = new InMemoryStorage<>();
        clusterGroups.put("default.aurora-postgresql16", new DbClusterParameterGroup(
                "default.aurora-postgresql16", "aurora-postgresql16", "persisted default"));
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                clusterGroups, new InMemoryStorage<>());

        List<DbClusterParameterGroup> listed = List.copyOf(service.listDbClusterParameterGroups(null));
        assertEquals(CURRENT_MANAGED_CLUSTER_PARAMETER_GROUP_FAMILIES.size(), listed.size());
        List<DbClusterParameterGroup> matching = listed.stream()
                .filter(group -> "default.aurora-postgresql16".equals(
                        group.getDbClusterParameterGroupName()))
                .toList();
        assertEquals(1, matching.size());
        assertEquals("persisted default", matching.getFirst().getDescription());
    }

    @Test
    void parameterGroupsAreRegionScopedAndRegionalResourcesCannotClaimForeignGroups() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbParameterGroup("regional-pg", "postgres16", "east", "us-east-1");
        rdsService.createDbParameterGroup("regional-pg", "postgres16", "west", "us-west-2");
        rdsService.modifyDbParameterGroup(
                "regional-pg", Map.of("application_name", "east"), null, "us-east-1");
        rdsService.modifyDbParameterGroup(
                "regional-pg", Map.of("application_name", "west"), null, "us-west-2");

        assertEquals("east", rdsService.getDbParameterGroup(
                "regional-pg", "us-east-1").getParameters().get("application_name"));
        assertEquals("west", rdsService.getDbParameterGroup(
                "regional-pg", "us-west-2").getParameters().get("application_name"));

        rdsService.createDbClusterParameterGroup(
                "regional-cpg", "aurora-postgresql16", "east", "us-east-1");
        rdsService.createDbClusterParameterGroup(
                "regional-cpg", "aurora-postgresql16", "west", "us-west-2");
        rdsService.modifyDbClusterParameterGroup(
                "regional-cpg", Map.of("log_statement", "none"), null, "us-east-1");
        rdsService.modifyDbClusterParameterGroup(
                "regional-cpg", Map.of("log_statement", "all"), null, "us-west-2");

        assertEquals("none", rdsService.getDbClusterParameterGroup(
                "regional-cpg", "us-east-1").getParameters().get("log_statement"));
        assertEquals("all", rdsService.getDbClusterParameterGroup(
                "regional-cpg", "us-west-2").getParameters().get("log_statement"));

        rdsService.createDbParameterGroup(
                "east-only-pg", "postgres16", "east", "us-east-1");
        AwsException instanceGroupMissing = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance(
                        "west-db", "postgres", "16.3", "admin", "secret", "app",
                        "db.t3.micro", 20, false, "east-only-pg", null, null,
                        null, false, false, null, Map.of(), List.of(), "us-west-2"));
        assertEquals("DBParameterGroupNotFound", instanceGroupMissing.getErrorCode());

        rdsService.createDbClusterParameterGroup(
                "east-only-cpg", "aurora-postgresql16", "east", "us-east-1");
        AwsException clusterGroupMissing = assertThrows(AwsException.class, () ->
                rdsService.createDbCluster(
                        "west-cluster", "aurora-postgresql", "16.3", "admin", "secret",
                        "app", false, "east-only-cpg", null, null, false, "us-west-2"));
        assertEquals("DBClusterParameterGroupNotFound", clusterGroupMissing.getErrorCode());

        rdsService.deleteDbParameterGroup("regional-pg", "us-east-1");
        rdsService.deleteDbClusterParameterGroup("regional-cpg", "us-east-1");
        assertEquals("west", rdsService.getDbParameterGroup(
                "regional-pg", "us-west-2").getDescription());
        assertEquals("west", rdsService.getDbClusterParameterGroup(
                "regional-cpg", "us-west-2").getDescription());
    }

    @Test
    void aParameterGroupPersistedWithoutAnArnGetsOneOnFirstRead() {
        // Only creation assigned the ARN, so a group written by an earlier version would never
        // get one — and the ARN is what a caller tags by, so the group could not be tagged at all.
        String accountId = "123456789012";
        InMemoryStorage<String, DbParameterGroup> rawParameterGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbClusterParameterGroup> rawClusterParameterGroups =
                new InMemoryStorage<>();
        rawParameterGroups.put("legacy-pg", new DbParameterGroup(
                "legacy-pg", "postgres16", "legacy"));
        rawClusterParameterGroups.put("legacy-cpg", new DbClusterParameterGroup(
                "legacy-cpg", "aurora-postgresql16", "legacy"));
        RdsService service = new RdsService(
                containerManager, proxyManager, ec2Service,
                new RegionResolver("us-east-1", accountId), config,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawParameterGroups, null, accountId),
                new AccountAwareStorageBackend<>(rawClusterParameterGroups, null, accountId),
                new InMemoryStorage<>());

        assertEquals("arn:aws:rds:us-east-1:" + accountId + ":pg:legacy-pg",
                service.getDbParameterGroup("legacy-pg", "us-east-1").getDbParameterGroupArn());
        assertEquals("arn:aws:rds:us-east-1:" + accountId + ":cluster-pg:legacy-cpg",
                service.getDbClusterParameterGroup("legacy-cpg", "us-east-1")
                        .getDbClusterParameterGroupArn());

        // And with an ARN it can be tagged, which is the point of backfilling it.
        service.addTagsToResource(
                "arn:aws:rds:us-east-1:" + accountId + ":cluster-pg:legacy-cpg",
                Map.of("env", "upgraded"), "us-east-1");
        assertEquals(Map.of("env", "upgraded"), service.listTagsForResource(
                "arn:aws:rds:us-east-1:" + accountId + ":cluster-pg:legacy-cpg", "us-east-1"));
    }

    @Test
    void rawLegacyParameterGroupsCannotBeClaimedByANonDefaultAccount() {
        String defaultAccount = "123456789012";
        String otherAccount = "222222222222";
        RegionResolver otherResolver = new RegionResolver("us-east-1", otherAccount);
        InMemoryStorage<String, DbParameterGroup> rawParameterGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbClusterParameterGroup> rawClusterParameterGroups =
                new InMemoryStorage<>();
        rawParameterGroups.put("legacy-pg", new DbParameterGroup(
                "legacy-pg", "postgres16", "legacy"));
        rawClusterParameterGroups.put("legacy-cpg", new DbClusterParameterGroup(
                "legacy-cpg", "aurora-postgresql16", "legacy"));
        RdsService service = new RdsService(
                containerManager, proxyManager, ec2Service, otherResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawParameterGroups, null, defaultAccount),
                new AccountAwareStorageBackend<>(rawClusterParameterGroups, null, defaultAccount),
                new InMemoryStorage<>());

        assertEquals("DBParameterGroupNotFound", assertThrows(AwsException.class, () ->
                service.getDbParameterGroup("legacy-pg", "us-east-1")).getErrorCode());
        assertEquals("DBClusterParameterGroupNotFound", assertThrows(AwsException.class, () ->
                service.getDbClusterParameterGroup("legacy-cpg", "us-east-1")).getErrorCode());
        assertTrue(rawParameterGroups.get("legacy-pg").isPresent());
        assertTrue(rawClusterParameterGroups.get("legacy-cpg").isPresent());
        assertTrue(rawParameterGroups.get(otherAccount + "/us-east-1::legacy-pg").isEmpty());
        assertTrue(rawClusterParameterGroups.get(
                otherAccount + "/us-east-1::legacy-cpg").isEmpty());
    }

    @Test
    void unfilteredGroupListsMigrateSafeRawLegacyStateForTheDefaultAccount() {
        String accountId = "123456789012";
        InMemoryStorage<String, DbSubnetGroup> rawSubnetGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbParameterGroup> rawParameterGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbClusterParameterGroup> rawClusterParameterGroups =
                new InMemoryStorage<>();
        DbSubnetGroup subnetGroup = new DbSubnetGroup(
                "legacy-subnets", "legacy", "vpc-default", PROXY_SUBNET_IDS,
                Map.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), "us-east-1a", Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000"), "us-east-1b"));
        subnetGroup.setDbSubnetGroupArn(
                "arn:aws:rds:us-east-1:" + accountId + ":subgrp:legacy-subnets");
        rawSubnetGroups.put("legacy-subnets", subnetGroup);
        rawParameterGroups.put("legacy-pg", new DbParameterGroup(
                "legacy-pg", "postgres16", "legacy"));
        rawClusterParameterGroups.put("legacy-cpg", new DbClusterParameterGroup(
                "legacy-cpg", "aurora-postgresql16", "legacy"));
        RdsService service = new RdsService(
                containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawParameterGroups, null, accountId),
                new AccountAwareStorageBackend<>(rawClusterParameterGroups, null, accountId),
                new AccountAwareStorageBackend<>(rawSubnetGroups, null, accountId));

        assertTrue(service.listDbSubnetGroups(null, "us-east-1").stream()
                .anyMatch(group -> "legacy-subnets".equals(group.getDbSubnetGroupName())));
        assertTrue(service.listDbParameterGroups(null, "us-east-1").stream()
                .anyMatch(group -> "legacy-pg".equals(group.getDbParameterGroupName())));
        assertTrue(service.listDbClusterParameterGroups(null, "us-east-1").stream()
                .anyMatch(group -> "legacy-cpg".equals(group.getDbClusterParameterGroupName())));
        assertTrue(rawSubnetGroups.get("legacy-subnets").isEmpty());
        assertTrue(rawParameterGroups.get("legacy-pg").isEmpty());
        assertTrue(rawClusterParameterGroups.get("legacy-cpg").isEmpty());
        assertTrue(rawSubnetGroups.get(accountId + "/us-east-1::legacy-subnets").isPresent());
        assertTrue(rawParameterGroups.get(accountId + "/us-east-1::legacy-pg").isPresent());
        assertTrue(rawClusterParameterGroups.get(accountId + "/us-east-1::legacy-cpg").isPresent());
    }

    @Test
    void corruptCanonicalGroupStateFailsClosedAndCreateDoesNotOverwriteIt() {
        String accountId = "123456789012";
        InMemoryStorage<String, DbSubnetGroup> rawSubnetGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbParameterGroup> rawParameterGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbClusterParameterGroup> rawClusterParameterGroups =
                new InMemoryStorage<>();
        DbSubnetGroup wrongSubnetName = new DbSubnetGroup(
                "other-subnets", "corrupt", "vpc-default", PROXY_SUBNET_IDS, Map.of());
        wrongSubnetName.setDbSubnetGroupArn(
                "arn:aws:rds:us-east-1:" + accountId + ":subgrp:expected-subnets");
        DbParameterGroup wrongParameterName = new DbParameterGroup(
                "other-pg", "postgres16", "corrupt");
        wrongParameterName.setRegion("us-east-1");
        DbParameterGroup legacyParameter = new DbParameterGroup(
                "expected-pg", "postgres16", "legacy");
        DbClusterParameterGroup wrongClusterParameterName = new DbClusterParameterGroup(
                "other-cpg", "aurora-postgresql16", "corrupt");
        wrongClusterParameterName.setRegion("us-east-1");
        rawSubnetGroups.put(accountId + "/us-east-1::expected-subnets", wrongSubnetName);
        rawParameterGroups.put(accountId + "/us-east-1::expected-pg", wrongParameterName);
        rawParameterGroups.put(accountId + "/expected-pg", legacyParameter);
        rawClusterParameterGroups.put(
                accountId + "/us-east-1::expected-cpg", wrongClusterParameterName);
        RdsService service = new RdsService(
                containerManager, proxyManager, ec2Service, regionResolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawParameterGroups, null, accountId),
                new AccountAwareStorageBackend<>(rawClusterParameterGroups, null, accountId),
                new AccountAwareStorageBackend<>(rawSubnetGroups, null, accountId));

        assertThrows(AwsException.class, () ->
                service.getDbSubnetGroup("expected-subnets", "us-east-1"));
        assertThrows(AwsException.class, () ->
                service.getDbParameterGroup("expected-pg", "us-east-1"));
        assertThrows(AwsException.class, () ->
                service.getDbClusterParameterGroup("expected-cpg", "us-east-1"));
        assertEquals("DBSubnetGroupAlreadyExists", assertThrows(AwsException.class, () ->
                service.createDbSubnetGroup(
                        "expected-subnets", "new", PROXY_SUBNET_IDS, "us-east-1"))
                .getErrorCode());
        assertEquals("DBParameterGroupAlreadyExists", assertThrows(AwsException.class, () ->
                service.createDbParameterGroup(
                        "expected-pg", "postgres16", "new", "us-east-1"))
                .getErrorCode());
        assertEquals("DBParameterGroupAlreadyExists", assertThrows(AwsException.class, () ->
                service.createDbClusterParameterGroup(
                        "expected-cpg", "aurora-postgresql16", "new", "us-east-1"))
                .getErrorCode());
        assertSame(wrongSubnetName, rawSubnetGroups.get(
                accountId + "/us-east-1::expected-subnets").orElseThrow());
        assertSame(wrongParameterName, rawParameterGroups.get(
                accountId + "/us-east-1::expected-pg").orElseThrow());
        assertSame(legacyParameter, rawParameterGroups.get(
                accountId + "/expected-pg").orElseThrow());
        assertSame(wrongClusterParameterName, rawClusterParameterGroups.get(
                accountId + "/us-east-1::expected-cpg").orElseThrow());
    }

    @Test
    void createDbClusterParameterGroupRejectsDuplicate() {
        rdsService.createDbClusterParameterGroup("cpg1", "aurora-postgresql16", "desc");

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbClusterParameterGroup("cpg1", "aurora-postgresql16", "desc"));

        assertEquals("DBParameterGroupAlreadyExists", exception.getErrorCode());
    }

    @Test
    void createDbSubnetGroupRejectsDuplicateWithModelCode() {
        rdsService.createDbSubnetGroup("my-subnet-group", "desc", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbSubnetGroup("my-subnet-group", "desc", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000"))));

        assertEquals("DBSubnetGroupAlreadyExists", exception.getErrorCode());
    }

    @Test
    void createDbSubnetGroupPopulatesArn() {
        DbSubnetGroup group = rdsService.createDbSubnetGroup("my-subnet-group", "desc",
                List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));

        assertEquals("arn:aws:rds:us-east-1:123456789012:subgrp:my-subnet-group", group.getDbSubnetGroupArn());
    }

    @Test
    void createDbSubnetGroupUsesSuppliedRegionForSubnetLookup() {
        List<String> subnetIds = List.of("subnet-west-a", "subnet-west-b");
        when(ec2Service.describeSubnets(eq("us-west-2"), eq(subnetIds), eq(Map.of())))
                .thenReturn(List.of(
                        subnet("subnet-west-a", "vpc-west", "us-west-2a"),
                        subnet("subnet-west-b", "vpc-west", "us-west-2b")));

        DbSubnetGroup group = rdsService.createDbSubnetGroup("west-subnets", "desc", subnetIds, "us-west-2");

        assertEquals("vpc-west", group.getVpcId());
        assertEquals("arn:aws:rds:us-west-2:123456789012:subgrp:west-subnets", group.getDbSubnetGroupArn());
        verify(ec2Service).describeSubnets(eq("us-west-2"), eq(subnetIds), eq(Map.of()));
    }

    @Test
    void createDbSubnetGroupRequiresSubnetIdsWithMissingParameter() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbSubnetGroup("my-subnet-group", "desc", List.of()));

        assertEquals("MissingParameter", exception.getErrorCode());
    }

    @Test
    void createDbInstanceMultiAzRequiresSubnetGroupCoverageAcrossAvailabilityZones() {
        StorageBackend<String, DbSubnetGroup> subnetGroups = new InMemoryStorage<>();
        DbSubnetGroup singleAzGroup = new DbSubnetGroup(
                "single-az-group",
                "desc",
                "vpc-default",
                List.of("subnet-a", "subnet-b"),
                Map.of("subnet-a", "us-east-1a", "subnet-b", "us-east-1a"));
        singleAzGroup.setDbSubnetGroupArn(
                "arn:aws:rds:us-east-1:123456789012:subgrp:single-az-group");
        subnetGroups.put("single-az-group", singleAzGroup);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), subnetGroups);

        AwsException exception = assertThrows(AwsException.class, () ->
                service.createDbInstance("mydb", "postgres", "13",
                        "admin", "password", "dbname", "db.t3.micro",
                        20, false, null, "single-az-group", null, null, true));

        assertEquals("DBSubnetGroupDoesNotCoverEnoughAZs", exception.getErrorCode());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void modifyMultiAzSubnetGroupRejectsInsufficientCoverageBeforeAnyMutation() {
        DbInstance instance = rdsService.createDbInstance("multi-az", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, true);
        String primary = instance.getAvailabilityZone();
        String subnetId = defaultSubnets().stream().filter(subnet -> primary.equals(subnet.getAvailabilityZone()))
                .findFirst().orElseThrow().getSubnetId();
        rdsService.createDbSubnetGroup("single-zone", "desc", List.of(subnetId));
        Map<String, String> before = Map.copyOf(instance.getSubnetAvailabilityZones());
        String standby = rdsService.standbyAvailabilityZone(instance);

        AwsException refused = assertThrows(AwsException.class,
                () -> rdsService.modifyDbInstance("multi-az", "changed-password", true, "single-zone"));

        assertEquals("InvalidVPCNetworkStateFault", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("default", instance.getDbSubnetGroupName());
        assertEquals(before, instance.getSubnetAvailabilityZones());
        assertEquals(standby, rdsService.standbyAvailabilityZone(instance));
        assertEquals("password", instance.getMasterPassword());
        assertFalse(instance.isIamDatabaseAuthenticationEnabled());
        verify(containerManager, never()).rotateMasterPassword(any(), any(), any(), any(), any(), any());
    }

    @Test
    void modifyMultiAzSubnetGroupAcceptsCoverageAndUnrelatedChanges() {
        DbInstance instance = rdsService.createDbInstance("multi-az", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, true);
        rdsService.createDbSubnetGroup("two-zones", "desc", defaultSubnets().stream().map(Subnet::getSubnetId).toList());

        rdsService.modifyDbInstance("multi-az", null, true, "two-zones");
        assertEquals("two-zones", instance.getDbSubnetGroupName());
        assertNotNull(rdsService.standbyAvailabilityZone(instance));
        assertNotEquals(instance.getAvailabilityZone(), rdsService.standbyAvailabilityZone(instance));
        rdsService.modifyDbInstance("multi-az", null, false, null);
        assertFalse(instance.isIamDatabaseAuthenticationEnabled());
    }

    @Test
    void modifyMultiAzSubnetGroupRequiresTheCurrentPrimaryZone() {
        DbInstance instance = rdsService.createDbInstance("multi-az", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, true);
        List<String> subnetIds = List.of("subnet-other-c", "subnet-other-d");
        when(ec2Service.describeSubnets(eq("us-east-1"), eq(subnetIds), eq(Map.of())))
                .thenReturn(List.of(subnet(subnetIds.getFirst(), instance.getVpcId(), "us-east-1c"),
                        subnet(subnetIds.getLast(), instance.getVpcId(), "us-east-1d")));
        rdsService.createDbSubnetGroup("other-zones", "desc", subnetIds);

        assertEquals("InvalidVPCNetworkStateFault", assertThrows(AwsException.class,
                () -> rdsService.modifyDbInstance("multi-az", null, null, "other-zones")).getErrorCode());
        assertEquals("default", instance.getDbSubnetGroupName());
        assertNotNull(rdsService.standbyAvailabilityZone(instance));
    }

    @Test
    void modifySingleAzSubnetGroupStillAcceptsOneZone() {
        DbInstance instance = rdsService.createDbInstance("single-az", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        String primarySubnet = defaultSubnets().stream()
                .filter(subnet -> instance.getAvailabilityZone().equals(subnet.getAvailabilityZone()))
                .findFirst().orElseThrow().getSubnetId();
        rdsService.createDbSubnetGroup("single-zone", "desc", List.of(primarySubnet));

        rdsService.modifyDbInstance("single-az", null, true, "single-zone");

        assertEquals("single-zone", instance.getDbSubnetGroupName());
        assertTrue(instance.isIamDatabaseAuthenticationEnabled());
        assertNull(rdsService.standbyAvailabilityZone(instance));
    }

    @Test
    void modifySubnetGroupRejectsRemovingTheMultiAzStandby() {
        DbInstance instance = subnetGroupInstance(true);
        DbSubnetGroup before = rdsService.getDbSubnetGroup("occupied-zones");
        String standby = rdsService.standbyAvailabilityZone(instance);
        List<String> remaining = before.getSubnetAvailabilityZones().entrySet().stream()
                .filter(entry -> !standby.equals(entry.getValue())).map(Map.Entry::getKey).toList();

        AwsException refused = assertThrows(AwsException.class,
                () -> rdsService.modifyDbSubnetGroup("occupied-zones", remaining));

        assertEquals("SubnetAlreadyInUse", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(before.getSubnetIds(), rdsService.getDbSubnetGroup("occupied-zones").getSubnetIds());
        assertEquals(standby, rdsService.standbyAvailabilityZone(instance));
    }

    @Test
    void modifySubnetGroupRejectsRemovingTheSingleAzPrimary() {
        DbInstance instance = subnetGroupInstance(false);
        DbSubnetGroup before = rdsService.getDbSubnetGroup("occupied-zones");
        List<String> remaining = before.getSubnetAvailabilityZones().entrySet().stream()
                .filter(entry -> !instance.getAvailabilityZone().equals(entry.getValue()))
                .map(Map.Entry::getKey).toList();

        assertEquals("SubnetAlreadyInUse", assertThrows(AwsException.class,
                () -> rdsService.modifyDbSubnetGroup("occupied-zones", remaining)).getErrorCode());
        assertEquals(before.getSubnetIds(), rdsService.getDbSubnetGroup("occupied-zones").getSubnetIds());
    }

    @Test
    void modifySubnetGroupRejectsRemovingTheZoneOfAnInstanceStoredWithAMixedCaseGroupName() {
        DbInstance instance = subnetGroupInstance(false);
        instance.setDbSubnetGroupName("Occupied-Zones"); // an older build kept the name as written
        DbSubnetGroup before = rdsService.getDbSubnetGroup("occupied-zones");
        List<String> remaining = before.getSubnetAvailabilityZones().entrySet().stream()
                .filter(entry -> !instance.getAvailabilityZone().equals(entry.getValue()))
                .map(Map.Entry::getKey).toList();

        assertEquals("SubnetAlreadyInUse", assertThrows(AwsException.class,
                () -> rdsService.modifyDbSubnetGroup("occupied-zones", remaining)).getErrorCode());
    }

    @Test
    void modifySubnetGroupAllowsRemovingAnUnusedZone() {
        DbInstance instance = subnetGroupInstance(true);
        DbSubnetGroup before = rdsService.getDbSubnetGroup("occupied-zones");
        String standby = rdsService.standbyAvailabilityZone(instance);
        List<String> occupied = before.getSubnetAvailabilityZones().entrySet().stream()
                .filter(entry -> instance.getAvailabilityZone().equals(entry.getValue())
                        || standby.equals(entry.getValue())).map(Map.Entry::getKey).toList();

        DbSubnetGroup changed = rdsService.modifyDbSubnetGroup("occupied-zones", occupied);

        assertEquals(2, changed.getSubnetIds().size());
        assertEquals(occupied, changed.getSubnetIds());
        assertEquals(standby, rdsService.standbyAvailabilityZone(instance));
    }

    @Test
    void modifySingleAzSubnetGroupRejectsMissingPrimaryBeforeAnyMutation() {
        DbInstance instance = subnetGroupInstance(false);
        DbSubnetGroup before = rdsService.getDbSubnetGroup("occupied-zones");
        List<String> otherZones = before.getSubnetAvailabilityZones().entrySet().stream()
                .filter(entry -> !instance.getAvailabilityZone().equals(entry.getValue()))
                .map(Map.Entry::getKey).toList();
        rdsService.createDbSubnetGroup("other-zones", "desc", otherZones);

        AwsException refused = assertThrows(AwsException.class,
                () -> rdsService.modifyDbInstance("occupied-db", "changed-password", true, "other-zones"));

        assertEquals("InvalidVPCNetworkStateFault", refused.getErrorCode());
        assertEquals("occupied-zones", instance.getDbSubnetGroupName());
        assertEquals(before.getSubnetAvailabilityZones(), instance.getSubnetAvailabilityZones());
        assertEquals("password", instance.getMasterPassword());
        assertFalse(instance.isIamDatabaseAuthenticationEnabled());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modifySubnetGroupAllowsSafeEditsWithAnAlreadyMissingStandby(boolean addSubnet) {
        DbInstance instance = subnetGroupInstance(true);
        DbSubnetGroup existing = rdsService.getDbSubnetGroup("occupied-zones");
        String standby = rdsService.standbyAvailabilityZone(instance);
        Map<String, String> legacyZones = new LinkedHashMap<>(existing.getSubnetAvailabilityZones());
        legacyZones.values().removeIf(standby::equals);
        existing.setSubnetAvailabilityZones(legacyZones);
        existing.setSubnetIds(new ArrayList<>(legacyZones.keySet()));
        String primarySubnet = legacyZones.entrySet().stream()
                .filter(entry -> instance.getAvailabilityZone().equals(entry.getValue()))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        List<String> requested = new ArrayList<>(addSubnet ? legacyZones.keySet() : List.of(primarySubnet));
        if (addSubnet) {
            requested.add("subnet-placement-d");
        }
        when(ec2Service.describeSubnets(eq("us-east-1"), eq(requested), eq(Map.of())))
                .thenReturn(requested.stream().map(id -> subnet(id, "vpc-default",
                        "us-east-1" + id.charAt(id.length() - 1))).toList());

        DbSubnetGroup changed = rdsService.modifyDbSubnetGroup("occupied-zones", requested);

        assertEquals(requested, changed.getSubnetIds());
        assertEquals(standby, rdsService.standbyAvailabilityZone(instance));
        assertEquals("occupied-zones", instance.getDbSubnetGroupName());
    }

    @Test
    void subnetEditAndInstanceMoveCannotCommitIncompatiblePlacement() throws Exception {
        ParkingStore<DbSubnetGroup> groups = new ParkingStore<>();
        RdsService service = newService(containerManager, proxyManager, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), groups);
        DbInstance instance = service.createDbInstance("moving-db", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        List<Subnet> subnets = List.of(subnet("subnet-move-a", instance.getVpcId(), instance.getAvailabilityZone()),
                subnet("subnet-move-c", instance.getVpcId(), "us-east-1c"),
                subnet("subnet-move-d", instance.getVpcId(), "us-east-1d"));
        when(ec2Service.describeSubnets(eq("us-east-1"), anyList(), eq(Map.of())))
                .thenAnswer(invocation -> {
                    List<String> ids = invocation.getArgument(1);
                    return subnets.stream().filter(value -> ids.contains(value.getSubnetId())).toList();
                });
        service.createDbSubnetGroup("moving-target", "desc", subnets.stream().map(Subnet::getSubnetId).toList());
        groups.parkNextWrite();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        AtomicReference<Thread> movingThread = new AtomicReference<>();
        try {
            Future<DbSubnetGroup> edit = workers.submit(() -> service.modifyDbSubnetGroup("moving-target",
                    List.of("subnet-move-c", "subnet-move-d")));
            assertTrue(groups.awaitParked());
            Future<String> move = workers.submit(() -> {
                movingThread.set(Thread.currentThread());
                try {
                    service.modifyDbInstance("moving-db", null, null, "moving-target");
                    return "accepted";
                } catch (AwsException expected) {
                    return expected.getErrorCode();
                }
            });
            awaitBlockedOrDone(movingThread, move);
            groups.release();

            assertEquals(List.of("subnet-move-c", "subnet-move-d"), edit.get(5, TimeUnit.SECONDS).getSubnetIds());
            assertEquals("InvalidVPCNetworkStateFault", move.get(5, TimeUnit.SECONDS));
            assertEquals("default", instance.getDbSubnetGroupName());
        } finally {
            groups.release();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private DbInstance subnetGroupInstance(boolean multiAz) {
        List<Subnet> subnets = List.of(subnet("subnet-placement-a", "vpc-default", "us-east-1a"),
                subnet("subnet-placement-b", "vpc-default", "us-east-1b"),
                subnet("subnet-placement-c", "vpc-default", "us-east-1c"));
        when(ec2Service.describeSubnets(eq("us-east-1"), anyList(), eq(Map.of())))
                .thenAnswer(invocation -> {
                    List<String> ids = invocation.getArgument(1);
                    return subnets.stream().filter(value -> ids.contains(value.getSubnetId())).toList();
                });
        rdsService.createDbSubnetGroup("occupied-zones", "desc", subnets.stream().map(Subnet::getSubnetId).toList());
        return rdsService.createDbInstance("occupied-db", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, "occupied-zones", null, null, multiAz);
    }

    @Test
    void createDbClusterRejectsAvailabilityZoneWhenMultiAzEnabled() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbCluster("cluster1", "postgres", "13",
                        "admin", "password", "dbname", false,
                        null, null, "us-east-1a", true));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void resolveDbSubnetGroupViewReturnsStoredCustomGroup() {
        rdsService.createDbSubnetGroup("my-subnet-group", "desc", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));

        DbSubnetGroup group = rdsService.resolveDbSubnetGroupView("my-subnet-group");

        assertEquals("my-subnet-group", group.getDbSubnetGroupName());
        assertEquals("arn:aws:rds:us-east-1:123456789012:subgrp:my-subnet-group", group.getDbSubnetGroupArn());
    }

    @Test
    void resolveDbSubnetGroupViewReturnsDefaultGroupForBlankName() {
        DbSubnetGroup group = rdsService.resolveDbSubnetGroupView(null);

        assertEquals("default", group.getDbSubnetGroupName());
        assertEquals("arn:aws:rds:us-east-1:123456789012:subgrp:default", group.getDbSubnetGroupArn());
    }

    @Test
    void resolveDbSubnetGroupViewUsesSuppliedRegionForDefaultGroup() {
        when(ec2Service.describeSubnets(eq("us-west-2"), anyList(), any()))
                .thenReturn(List.of(
                        subnet("subnet-west-a", "vpc-west", "us-west-2a"),
                        subnet("subnet-west-b", "vpc-west", "us-west-2b")));

        DbSubnetGroup group = rdsService.resolveDbSubnetGroupView(null, "us-west-2");

        assertEquals("default", group.getDbSubnetGroupName());
        assertEquals("vpc-west", group.getVpcId());
        assertEquals("arn:aws:rds:us-west-2:123456789012:subgrp:default", group.getDbSubnetGroupArn());
        assertEquals(Map.of("subnet-west-a", "us-west-2a", "subnet-west-b", "us-west-2b"),
                group.getSubnetAvailabilityZones());
    }

    @Test
    void getDbSubnetGroupUsesSuppliedRegionForDefaultGroup() {
        when(ec2Service.describeSubnets(eq("us-west-2"), anyList(), any()))
                .thenReturn(List.of(
                        subnet("subnet-west-a", "vpc-west", "us-west-2a"),
                        subnet("subnet-west-b", "vpc-west", "us-west-2b")));

        DbSubnetGroup group = rdsService.getDbSubnetGroup("default", "us-west-2");

        assertEquals("default", group.getDbSubnetGroupName());
        assertEquals("vpc-west", group.getVpcId());
        assertEquals("arn:aws:rds:us-west-2:123456789012:subgrp:default", group.getDbSubnetGroupArn());
    }

    @Test
    void modifyDbClusterParameterGroupAppliesParameters() {
        rdsService.createDbClusterParameterGroup("cpg1", "aurora-postgresql16", "desc");

        DbClusterParameterGroup modified = rdsService.modifyDbClusterParameterGroup(
                "cpg1", Map.of("log_statement", "all", "shared_preload_libraries", "pg_stat_statements"));

        assertEquals("all", modified.getParameters().get("log_statement"));
        assertEquals("pg_stat_statements", modified.getParameters().get("shared_preload_libraries"));
    }

    @Test
    void modifyManagedDefaultClusterParameterGroupIsRejectedWithoutPersistingChanges() {
        String name = "default.aurora-postgresql16";

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.modifyDbClusterParameterGroup(
                        name, Map.of("log_statement", "all")));

        assertEquals("InvalidDBParameterGroupState", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
        assertTrue(rdsService.getDbClusterParameterGroup(name).getParameters().isEmpty());
    }

    @Test
    void deleteManagedDefaultClusterParameterGroupIsRejectedAndGroupRemainsResolvable() {
        String name = "default.aurora-postgresql16";

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.deleteDbClusterParameterGroup(name));

        assertEquals("InvalidDBParameterGroupState", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
        assertEquals(name, rdsService.getDbClusterParameterGroup(name).getDbClusterParameterGroupName());
    }

    @Test
    void deleteDbClusterParameterGroupMissingThrows() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.deleteDbClusterParameterGroup("nonexistent"));

        assertEquals("DBClusterParameterGroupNotFound", exception.getErrorCode());
        assertEquals("DBClusterParameterGroupName doesn't refer to an existing DB cluster parameter group.", exception.getMessage());
    }

    @Test
    void getDbClusterParameterGroupMissingThrows() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.getDbClusterParameterGroup("nonexistent"));

        assertEquals("DBClusterParameterGroupNotFound", exception.getErrorCode());
        assertEquals("DBClusterParameterGroupName doesn't refer to an existing DB cluster parameter group.", exception.getMessage());
    }

    @Test
    void restorePersistedRuntimeReusesLegacyStandaloneStorageAndProxyPort() {
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();
        StorageBackend<String, DbParameterGroup> parameterGroups = new InMemoryStorage<>();
        StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups = new InMemoryStorage<>();

        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("initial-container", "mydb", "localhost", 5432));

        RdsService initialService = newService(containerManager, proxyManager,
                instances, clusters, parameterGroups, clusterParameterGroups, new InMemoryStorage<>());
        DbInstance created = initialService.createDbInstance("mydb", "postgres", "16.3",
                "admin", "secret", "app", "db.t3.micro",
                20, false, null, null, null, null, false);

        String persistedVolumeId = created.getVolumeId();
        int persistedProxyPort = created.getProxyPort();
        created.setContainerStorageResourceId(null);
        created.setDockerVolumeName("floci-rds-" + persistedVolumeId);

        RdsContainerManager restoredContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager restoredProxyManager = mock(RdsProxyManager.class);
        when(restoredContainerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("restored-container", "mydb", "127.0.0.1", 15432));

        RdsService restoredService = newService(restoredContainerManager, restoredProxyManager,
                instances, clusters, parameterGroups, clusterParameterGroups, new InMemoryStorage<>());
        restoredService.restorePersistedRuntime();

        DbInstance restored = restoredService.getDbInstance("mydb");
        assertEquals(persistedVolumeId, restored.getVolumeId());
        assertEquals("mydb", restored.getContainerStorageResourceId());
        assertEquals("floci-rds-" + persistedVolumeId, restored.getDockerVolumeName());
        assertEquals(persistedProxyPort, restored.getProxyPort());
        assertEquals(persistedProxyPort, restored.getEndpoint().port());
        assertEquals("restored-container", restored.getContainerId());
        assertEquals("127.0.0.1", restored.getContainerHost());
        assertEquals(15432, restored.getContainerPort());

        verify(restoredContainerManager).tryStart(
                eq(restored.getDbInstanceArn()), eq("mydb"),
                eq(restored.getContainerStorageResourceId()),
                eq(restored.getDockerVolumeName()), eq(DatabaseEngine.POSTGRES),
                eq("postgres:16.3-alpine"), eq("admin"), eq("secret"), eq("app"), any());
        verify(restoredProxyManager).startProxy(
                eq("rds-resource:" + restored.getDbInstanceArn()), eq(restored.getDbInstanceArn()),
                eq(DatabaseEngine.POSTGRES), eq(false), eq(persistedProxyPort), eq("127.0.0.1"), eq(15432), any(),
                eq("admin"), eq("secret"), eq("app"), any(), any());

        restoredService.deleteDbInstance("mydb");
        verify(restoredContainerManager).removeVolume(
                restored.getDbInstanceArn(), "mydb", "floci-rds-" + persistedVolumeId);
    }

    @Test
    void restorePersistedRuntimeRestoresClusterAndMemberInstance() {
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();
        StorageBackend<String, DbParameterGroup> parameterGroups = new InMemoryStorage<>();
        StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups = new InMemoryStorage<>();

        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("initial-cluster-container", "cluster1", "localhost", 5432));

        RdsService initialService = newService(containerManager, proxyManager,
                instances, clusters, parameterGroups, clusterParameterGroups, new InMemoryStorage<>());
        DbCluster cluster = initialService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null, null, null, false);
        DbInstance member = initialService.createDbInstance("member1", "aurora-postgresql", "16.3",
                null, null, "app", "db.t3.medium",
                20, false, null, null, "cluster1", null, false);

        RdsContainerManager restoredContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager restoredProxyManager = mock(RdsProxyManager.class);
        when(restoredContainerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("restored-cluster-container", "cluster1", "127.0.0.1", 15432));

        RdsService restoredService = newService(restoredContainerManager, restoredProxyManager,
                instances, clusters, parameterGroups, clusterParameterGroups, new InMemoryStorage<>());
        restoredService.restorePersistedRuntime();

        DbCluster restoredCluster = restoredService.getDbCluster("cluster1");
        DbInstance restoredMember = restoredService.getDbInstance("member1");

        assertEquals(cluster.getVolumeId(), restoredCluster.getVolumeId());
        assertEquals(cluster.getProxyPort(), restoredCluster.getProxyPort());
        assertEquals(member.getProxyPort(), restoredMember.getProxyPort());
        assertEquals("restored-cluster-container", restoredCluster.getContainerId());
        assertEquals("restored-cluster-container", restoredMember.getContainerId());
        assertEquals("127.0.0.1", restoredMember.getContainerHost());
        assertEquals(15432, restoredMember.getContainerPort());

        verify(restoredContainerManager).tryStart(
                eq(restoredCluster.getDbClusterArn()), eq("cluster1"),
                eq(restoredCluster.getContainerStorageResourceId()),
                eq(restoredCluster.getDockerVolumeName()), eq(DatabaseEngine.POSTGRES),
                eq("postgres:16.3-alpine"), eq("admin"), eq("secret"), eq("app"), any());
        verify(restoredProxyManager).startProxy(
                eq("rds-resource:" + restoredCluster.getDbClusterArn()),
                eq(restoredCluster.getDbClusterArn()), eq(DatabaseEngine.POSTGRES),
                eq(false), eq(cluster.getProxyPort()), eq("127.0.0.1"), eq(15432), any(),
                eq("admin"), eq("secret"), eq("app"), any(), any());
        verify(restoredProxyManager).startProxy(
                eq("rds-resource:" + restoredMember.getDbInstanceArn()),
                eq(restoredCluster.getDbClusterArn()), eq(DatabaseEngine.POSTGRES),
                eq(false), eq(member.getProxyPort()), eq("127.0.0.1"), eq(15432), any(),
                eq("admin"), eq("secret"), eq("app"), any(), any());
    }

    @Test
    void createDbInstanceAcceptsMasterUsernameWithUnderscores() {
        DbInstance instance = rdsService.createDbInstance("mydb", "postgres", "13",
                "my_master_user", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        assertEquals("my_master_user", instance.getMasterUsername());
    }

    @Test
    void createDbInstanceRejectsInvalidMasterUsername() {
        AwsException ex1 = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("mydb1", "postgres", "13",
                        "_admin", "password", "dbname", "db.t3.micro",
                        20, false, null, null, null, null, false));
        assertEquals("InvalidParameterValue", ex1.getErrorCode());
        assertEquals("MasterUsername must begin with a letter and contain only alphanumeric characters or underscores.", ex1.getMessage());

        AwsException ex2 = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("mydb2", "postgres", "13",
                        "1admin", "password", "dbname", "db.t3.micro",
                        20, false, null, null, null, null, false));
        assertEquals("InvalidParameterValue", ex2.getErrorCode());

        AwsException ex3 = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("mydb3", "postgres", "13",
                        "admin-user", "password", "dbname", "db.t3.micro",
                        20, false, null, null, null, null, false));
        assertEquals("InvalidParameterValue", ex3.getErrorCode());

        AwsException ex4 = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("mydb4", "postgres", "13",
                        "a" + "b".repeat(63), "password", "dbname", "db.t3.micro",
                        20, false, null, null, null, null, false));
        assertEquals("InvalidParameterValue", ex4.getErrorCode());
    }

    @Test
    void createDbInstanceAcceptsTheLongestMasterUsernameEachEngineAllows() {
        DbInstance postgres = rdsService.createDbInstance("pg63", "postgres", "13",
                "a" + "b".repeat(62), "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        assertEquals(63, postgres.getMasterUsername().length());

        DbInstance mysql = rdsService.createDbInstance("my32", "mysql", "8.0",
                "a" + "b".repeat(31), "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        assertEquals(32, mysql.getMasterUsername().length());

        DbInstance mariadb = rdsService.createDbInstance("mar16", "mariadb", "11.4",
                "a" + "b".repeat(15), "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        assertEquals(16, mariadb.getMasterUsername().length());
    }

    @Test
    void createDbInstanceRejectsMasterUsernameLongerThanTheEngineAllows() {
        AwsException mysql = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("my33", "mysql", "8.0",
                        "a" + "b".repeat(32), "password", "dbname", "db.t3.micro",
                        20, false, null, null, null, null, false));
        assertEquals("InvalidParameterValue", mysql.getErrorCode());

        AwsException mariadb = assertThrows(AwsException.class, () ->
                rdsService.createDbInstance("mar17", "mariadb", "11.4",
                        "a" + "b".repeat(16), "password", "dbname", "db.t3.micro",
                        20, false, null, null, null, null, false));
        assertEquals("InvalidParameterValue", mariadb.getErrorCode());
    }

    @Test
    void createDbSnapshotThrowsForSqlServer() {
        rdsService.createDbInstance("mydb", "sqlserver-se", "15.00",
                "sa", "Password123!", null, "db.t3.micro",
                20, false, null, null, null, null, false);

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbSnapshot("mysnap", "mydb"));

        assertEquals("InvalidDBInstanceState", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("CreateDBSnapshot is not supported for engine SQLSERVER"));
    }

    @ParameterizedTest
    @CsvSource({"mysql, 8.0, MYSQL", "mariadb, 10.11, MARIADB"})
    void mysqlFamilySnapshotIsTheMasterUsersDumpAndSeedsTheRestoredInstance(String engine, String version,
                                                                             DatabaseEngine expected) {
        rdsService.createDbInstance("mydb", engine, version,
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createMysqlSnapshot(eq(expected), any(), eq("admin"), eq("password")))
                .thenReturn("MYSQL_DUMP");

        DbSnapshot snapshot = rdsService.createDbSnapshot("mysnap", "mydb");
        DbInstance restored = rdsService.restoreDbInstanceFromDbSnapshot("restored", "mysnap",
                null, null, false, null, List.of(), Map.of(), "us-east-1");

        assertEquals(expected, snapshot.getEngine());
        assertEquals("available", snapshot.getStatus());
        assertEquals(expected, restored.getEngine());
        verify(containerManager).restoreMysqlSnapshot(eq(expected), any(), eq("admin"), eq("password"),
                eq("MYSQL_DUMP"));
        verify(containerManager, never()).createPostgresSnapshot(any(), any());
        verify(containerManager, never()).restorePostgresSnapshot(any(), any(), any());
    }

    /**
     * A snapshot restore runs the engine it names where that is compatible with the snapshot's: the snapshot's own
     * keeps its version, and MariaDB from a MySQL snapshot, which "must use a DB snapshot that was created from an
     * Amazon RDS DB instance running MySQL 5.6 or 5.7", takes the version RDS selects. A MySQL 8.0 snapshot as
     * MariaDB, an Aurora engine and an engine of another family are refused before any instance is created.
     */
    @Test
    void aSnapshotRestoreRunsTheCompatibleEngineItNames() {
        rdsService.createDbInstance("mydb", "mysql", "8.0",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createMysqlSnapshot(eq(DatabaseEngine.MYSQL), any(), eq("admin"), eq("password")))
                .thenReturn("MYSQL_DUMP");
        rdsService.createDbSnapshot("mysnap", "mydb");

        DbInstance same = rdsService.restoreDbInstanceFromDbSnapshot("same", "mysnap", null, null, false, null,
                List.of(), Map.of(), "us-east-1", null, null, null, null, null, "MySQL");
        assertEquals(DatabaseEngine.MYSQL, same.getEngine());
        assertEquals("8.0", same.getEngineVersion());
        for (String engine : List.of("mariadb", "aurora-mysql", "postgres")) {
            AwsException refused = assertThrows(AwsException.class, () -> rdsService.restoreDbInstanceFromDbSnapshot(
                    "refused", "mysnap", null, null, false, null, List.of(), Map.of(), "us-east-1", null, null,
                    null, null, null, engine), engine);
            assertEquals("InvalidParameterCombination", refused.getErrorCode(), engine);
            assertEquals("Requested DBSnapshot and Engine are incompatible.", refused.getMessage(), engine);
        }
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.getDbInstance("refused")).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.restoreDbInstanceFromDbSnapshot("unknown", "mysnap", null, null, false, null,
                        List.of(), Map.of(), "us-east-1", null, null, null, null, null, "mongodb")).getErrorCode());

        rdsService.createDbInstance("olddb", "mysql", "5.7",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        rdsService.createDbSnapshot("oldsnap", "olddb");
        DbInstance maria = rdsService.restoreDbInstanceFromDbSnapshot("maria", "oldsnap", null, null, false, null,
                List.of(), Map.of(), "us-east-1", null, null, null, null, null, "mariadb");
        assertEquals(DatabaseEngine.MARIADB, maria.getEngine());
        assertEquals(RdsEngineCatalog.defaultVersion("mariadb"), maria.getEngineVersion());
        verify(containerManager).restoreMysqlSnapshot(eq(DatabaseEngine.MARIADB), any(), eq("admin"),
                eq("password"), eq("MYSQL_DUMP"));
    }

    /**
     * A point-in-time restore runs the engine it names under the same constraint ("Must be compatible with the engine
     * of the source"): a PostgreSQL source restores as PostgreSQL and refuses MySQL and Aurora PostgreSQL, which the
     * restore does not apply to.
     */
    @Test
    void aPointInTimeRestoreRefusesAnEngineIncompatibleWithItsSource() {
        rdsService.createDbInstance("pitr-engine", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        for (String engine : List.of("mysql", "aurora-postgresql")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> rdsService.restoreDbInstanceToPointInTime(restoreLatest("pitr-refused", "pitr-engine", null,
                            engine), "us-east-1"), engine);
            assertEquals("InvalidParameterCombination", refused.getErrorCode(), engine);
        }
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.getDbInstance("pitr-refused")).getErrorCode());
        DbInstance restored = rdsService.restoreDbInstanceToPointInTime(restoreLatest("pitr-postgres",
                "pitr-engine", null, "postgres"), "us-east-1");
        assertEquals(DatabaseEngine.POSTGRES, restored.getEngine());
        assertEquals("13", restored.getEngineVersion());
    }

    /**
     * An instance restored from a Multi-AZ DB cluster snapshot takes, as AWS's emulator restores one, the class of the
     * cluster's instances where the request names none, the cluster's engine, storage and storage type, and no
     * Provisioned IOPS but the request's, and Floci loads the snapshot's data into it. An Aurora DB cluster snapshot is
     * refused ("Can't be the identifier of an Aurora DB cluster snapshot"), and so is one that does not exist.
     */
    @Test
    void anInstanceRestoredFromAMultiAzClusterSnapshotTakesWhatItHoldsOfTheClustersInstances() {
        rdsService.createDbCluster("multi-az", "postgres", "16.3",
                "admin", "password", "dbname", false, null);
        rdsService.setMultiAzClusterInstances("us-east-1", "multi-az", "db.m6gd.large", 100, "io1", 1000);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("CLUSTER_DUMP");
        DbClusterSnapshot snapshot = rdsService.createDbClusterSnapshot("multi-snap", "multi-az", Map.of());
        assertEquals(100, snapshot.getAllocatedStorage());
        assertEquals("io1", snapshot.getStorageType());

        DbInstance restored = rdsService.restoreDbInstanceFromDbClusterSnapshot("from-cluster", "multi-snap", null,
                null, false, null, List.of(), Map.of(), "us-east-1", null, null, null, null, null, null);
        assertEquals(DatabaseEngine.POSTGRES, restored.getEngine());
        assertEquals("16.3", restored.getEngineVersion());
        assertEquals("db.m6gd.large", restored.getDbInstanceClass());
        assertEquals(100, restored.getAllocatedStorage());
        assertEquals("io1", restored.getStorageType());
        assertNull(restored.getIops());
        assertEquals("dbname", restored.getDbName());
        verify(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("CLUSTER_DUMP"));

        DbInstance named = rdsService.restoreDbInstanceFromDbClusterSnapshot("named-class", "multi-snap",
                "db.t3.micro", null, false, null, List.of(), Map.of(), "us-east-1", null, null, null, null, 2000,
                null);
        assertEquals("db.t3.micro", named.getDbInstanceClass());
        assertEquals(2000, named.getIops());

        rdsService.createDbCluster("aurora-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        rdsService.setMultiAzClusterInstances("us-east-1", "aurora-cluster", "db.r6g.large", 100, "io1", 1000);
        assertNull(rdsService.getDbCluster("aurora-cluster", "us-east-1").getDbClusterInstanceClass());
        rdsService.createDbClusterSnapshot("aurora-snap", "aurora-cluster", Map.of());
        AwsException aurora = assertThrows(AwsException.class,
                () -> rdsService.restoreDbInstanceFromDbClusterSnapshot("from-aurora", "aurora-snap", null, null,
                        false, null, List.of(), Map.of(), "us-east-1", null, null, null, null, null, null));
        assertEquals("InvalidParameterValue", aurora.getErrorCode());
        assertTrue(aurora.getMessage().contains("it can't be the identifier of an Aurora DB cluster snapshot"),
                aurora.getMessage());
        // Another account's snapshot of the same name is not this account's.
        String foreign = snapshot.getDbClusterSnapshotArn().replaceFirst(":[0-9]{12}:", ":999999999999:");
        assertEquals("DBClusterSnapshotNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.restoreDbInstanceFromDbClusterSnapshot("from-foreign", foreign, null, null,
                        false, null, List.of(), Map.of(), "us-east-1", null, null, null, null, null, null))
                .getErrorCode());
        assertEquals("DBClusterSnapshotNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.restoreDbInstanceFromDbClusterSnapshot("from-missing", "missing", null, null,
                        false, null, List.of(), Map.of(), "us-east-1", null, null, null, null, null, null))
                .getErrorCode());
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.getDbInstance("from-aurora")).getErrorCode());
    }

    /**
     * A Multi-AZ DB cluster's storage type is io1 where no request gives one ("Default: ... Multi-AZ DB clusters -
     * io1"), a later request changes only what it gives, as ModifyDBCluster resizes it, and a cluster restored from its
     * snapshot, or to a point in time, takes the class and storage of its source's instances: the IOPS too from a
     * cluster, none from a snapshot, which keeps none. An Aurora cluster keeps none of them.
     */
    @Test
    void aMultiAzClusterKeepsItsInstancesThroughAResizeAndARestore() {
        rdsService.createDbCluster("multi-az", "postgres", "16.3",
                "admin", "password", "dbname", false, null);
        assertEquals("io1", rdsService.setMultiAzClusterInstances("us-east-1", "multi-az", null, null, null, null)
                .getStorageType());
        rdsService.setMultiAzClusterInstances("us-east-1", "multi-az", "db.m6gd.large", 100, null, 1000);
        DbCluster resized = rdsService.setMultiAzClusterInstances("us-east-1", "multi-az", "db.m6gd.xlarge", null,
                null, null);
        assertEquals("db.m6gd.xlarge", resized.getDbClusterInstanceClass());
        assertEquals(100, resized.getAllocatedStorage());
        assertEquals("io1", resized.getStorageType());
        assertEquals(1000, resized.getIops());

        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("CLUSTER_DUMP");
        rdsService.createDbClusterSnapshot("multi-snap", "multi-az", Map.of());
        rdsService.restoreDbClusterFromSnapshot("restored", "multi-snap", "postgres",
                null, null, null, null, null, null, null, null, false, null, "us-east-1");
        DbCluster restored = rdsService.getDbCluster("restored", "us-east-1");
        assertEquals("db.m6gd.xlarge", restored.getDbClusterInstanceClass());
        assertEquals(100, restored.getAllocatedStorage());
        assertEquals("io1", restored.getStorageType());
        assertNull(restored.getIops());
        rdsService.restoreDbClusterToPointInTime("then", "multi-az", null, null,
                null, true, null, null, null, null, null, false, null, "us-east-1");
        DbCluster then = rdsService.getDbCluster("then", "us-east-1");
        assertEquals("db.m6gd.xlarge", then.getDbClusterInstanceClass());
        assertEquals(1000, then.getIops());

        rdsService.createDbCluster("aurora-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        DbCluster aurora = rdsService.setMultiAzClusterInstances("us-east-1", "aurora-cluster", "db.r6g.large", 100,
                "io1", 1000);
        assertNull(aurora.getDbClusterInstanceClass());
        assertNull(aurora.getStorageType());
    }

    @Test
    void mysqlSnapshotThatCannotBeReadIsNotRecorded() {
        rdsService.createDbInstance("mydb", "mysql", "8.0",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createMysqlSnapshot(any(), any(), any(), any()))
                .thenThrow(new RuntimeException("mysqldump failed with exit code 2"));

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbSnapshot("mysnap", "mydb"));

        assertEquals("InvalidDBInstanceState", exception.getErrorCode());
        assertEquals("DBSnapshotNotFound", assertThrows(AwsException.class, () ->
                rdsService.restoreDbInstanceFromDbSnapshot("restored", "mysnap",
                        null, null, false, null, List.of(), Map.of(), "us-east-1")).getErrorCode());
    }

    @Test
    void mysqlInstanceTheSnapshotCannotBeLoadedIntoIsRemoved() {
        rdsService.createDbInstance("mydb", "mysql", "8.0",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createMysqlSnapshot(any(), any(), any(), any())).thenReturn("MYSQL_DUMP");
        rdsService.createDbSnapshot("mysnap", "mydb");
        doThrow(new RuntimeException("mysql restore failed with exit code 1"))
                .when(containerManager).restoreMysqlSnapshot(any(), any(), any(), any(), any());

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.restoreDbInstanceFromDbSnapshot("restored", "mysnap",
                        null, null, false, null, List.of(), Map.of(), "us-east-1"));

        assertEquals("InvalidDBSnapshotState", exception.getErrorCode());
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class, () ->
                rdsService.getDbInstance("restored")).getErrorCode());
    }

    @Test
    void readReplicaInMissingDbSubnetGroupIsWordedAsInstancePlacement() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> new RdsContainerHandle(
                        "cont-" + invocation.getArgument(1), invocation.getArgument(1), "localhost", 5432));
        createPostgresSource("primary");

        AwsException e = assertThrows(AwsException.class, () -> rdsService.createDbInstanceReadReplica(
                replicaRequest("primary-replica", "arn:aws:rds:us-east-1:123456789012:db:primary", "ghost"), null));

        assertEquals("DBSubnetGroupNotFoundFault", e.getErrorCode());
        assertEquals("DBSubnetGroup 'ghost' not found.", e.getMessage());
    }

    @Test
    void snapshotRestoreIntoMissingDbSubnetGroupIsWordedAsInstancePlacement() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        rdsService.createDbSnapshot("mysnap", "mydb");

        AwsException e = assertThrows(AwsException.class, () -> rdsService.restoreDbInstanceFromDbSnapshot(
                "restored", "mysnap", null, null, false, "ghost", List.of(), Map.of(), "us-east-1"));

        assertEquals("DBSubnetGroupNotFoundFault", e.getErrorCode());
        assertEquals("DBSubnetGroup 'ghost' not found.", e.getMessage());
    }

    @Test
    void createDbSnapshotSucceedsForPostgres() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");

        DbSnapshot snapshot = rdsService.createDbSnapshot("mysnap", "mydb");

        assertEquals("mysnap", snapshot.getDbSnapshotIdentifier());
        assertEquals("mydb", snapshot.getDbInstanceIdentifier());
        assertEquals(DatabaseEngine.POSTGRES, snapshot.getEngine());
        assertEquals("available", snapshot.getStatus());
        assertEquals("arn:aws:rds:us-east-1:123456789012:snapshot:mysnap", snapshot.getDbSnapshotArn());
        verify(containerManager).createPostgresSnapshot(any(), eq("admin"));
    }

    @ParameterizedTest
    @CsvSource({"true, , false, ", "true, false, false, ", "true, true, true, ",
            "false, , false, ", "false, false, false, ", "false, true, true, ",
            "true, , false, 5433", "true, false, false, 5433", "true, true, true, 5433",
            "false, , false, 5433", "false, false, false, 5433", "false, true, true, 5433"})
    void instanceSnapshotRestoreIamDefaultsToDisabled(boolean sourceEnabled, Boolean requested,
                                                       boolean expected, Integer port) {
        DbInstance source = rdsService.createDbInstance("iam-source", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro", 20, sourceEnabled,
                null, null, null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");
        DbSnapshot snapshot = rdsService.createDbSnapshot("iam-snapshot", "iam-source");
        clearInvocations(proxyManager);

        DbInstance restored = rdsService.restoreDbInstanceFromDbSnapshot("iam-restored", "iam-snapshot",
                null, null, false, null, List.of(), Map.of(), "us-east-1", port, requested);

        assertEquals(expected, restored.isIamDatabaseAuthenticationEnabled());
        assertEquals(expected, rdsService.getDbInstance("iam-restored").isIamDatabaseAuthenticationEnabled());
        assertEquals(sourceEnabled, source.isIamDatabaseAuthenticationEnabled());
        assertEquals(sourceEnabled, snapshot.isIamDatabaseAuthenticationEnabled());
        verify(proxyManager).startProxy(any(), any(), any(), eq(expected), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        if (requested == null) {
            DbInstance legacy = rdsService.restoreDbInstanceFromDbSnapshot("iam-legacy", "iam-snapshot",
                    null, null, false, null, List.of(), Map.of(), "us-east-1");
            assertFalse(legacy.isIamDatabaseAuthenticationEnabled());
        }
    }

    @Test
    void createCopyAndRestoreDbSnapshotPreserveEncryptionWithoutExplicitKmsKey() {
        DbInstance sourceInstance = rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(true, null, null, null, null, null));
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");

        DbSnapshot snapshot = rdsService.createDbSnapshot("mysnap", "mydb");
        DbSnapshot copy = rdsService.copyDbSnapshot(
                "mysnap", "copy", false, Map.of(), null, null, "us-east-1");
        DbInstance restored = rdsService.restoreDbInstanceFromDbSnapshot(
                "restored", "copy", "db.t3.micro", null, false,
                null, null, Map.of(), "us-east-1");

        assertTrue(sourceInstance.isStorageEncrypted());
        assertNull(sourceInstance.getKmsKeyId());
        assertTrue(snapshot.isStorageEncrypted());
        assertNull(snapshot.getKmsKeyId());
        assertTrue(copy.isStorageEncrypted());
        assertNull(copy.getKmsKeyId());
        assertTrue(restored.isStorageEncrypted());
        assertNull(restored.getKmsKeyId());
    }

    @Test
    void anEncryptedInstanceCreatedWithoutAKeyIsEncryptedWithTheDefaultRdsKey() {
        DbInstance instance = rdsService.beginCreateDbInstance("default-key", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(true, null, null, null, null, null), null, null, null);

        assertTrue(instance.isStorageEncrypted());
        assertEquals("arn:aws:kms:us-east-1:123456789012:key/rds", instance.getKmsKeyId());
        assertEquals("arn:aws:kms:us-east-1:123456789012:key/rds",
                rdsService.getDbInstance("default-key").getKmsKeyId());
    }

    @Test
    void anEncryptedInstanceCreatedOutsideTheApiRequestGetsNoDefaultKey() {
        // CloudFormation and read replicas create through the plain entry point and keep their own key rules
        DbInstance instance = rdsService.createDbInstance("no-default", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(true, null, null, null, null, null));

        assertTrue(instance.isStorageEncrypted());
        assertNull(instance.getKmsKeyId());
        verify(kmsService, never()).describeKey(eq("alias/aws/rds"), any());
    }

    @Test
    void anUnencryptedInstanceHasNoKmsKeyAndTheDefaultKeyIsNotLookedUp() {
        DbInstance instance = rdsService.beginCreateDbInstance("plain", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, null, null, null), null, null, null);

        assertFalse(instance.isStorageEncrypted());
        assertNull(instance.getKmsKeyId());
        verify(kmsService, never()).describeKey(eq("alias/aws/rds"), any());
    }

    @Test
    void aGivenKmsKeyIsKeptAndTheDefaultKeyIsNotLookedUp() {
        String given = "arn:aws:kms:us-east-1:123456789012:key/given";
        KmsKey key = new KmsKey();
        key.setArn(given);
        doReturn(key).when(kmsService).describeKey(given, "us-east-1");

        DbInstance instance = rdsService.beginCreateDbInstance("own-key", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(true, given, null, null, null, null), null, null, null);

        assertEquals(given, instance.getKmsKeyId());
        verify(kmsService, never()).describeKey(eq("alias/aws/rds"), any());
    }

    @Test
    void deleteDbSnapshotReturnsDeletedSnapshotAndRemovesItsData() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        rdsService.createDbSnapshot("mysnap", "mydb");

        DbSnapshot deleted = rdsService.deleteDbSnapshot("mysnap", "us-east-1");

        assertEquals("deleted", deleted.getStatus());
        assertThrows(AwsException.class,
                () -> rdsService.describeDbSnapshots("mysnap", null, "us-east-1"));
        assertThrows(AwsException.class,
                () -> rdsService.restoreDbInstanceFromDbSnapshot(
                        "restored", "mysnap", "db.t3.micro", null, false,
                        null, null, Map.of(), "us-east-1"));
    }

    @Test
    void copyDbSnapshotCopiesDataAndTagsWithoutSameRegionSourceArn() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot source = rdsService.createDbSnapshot("source", "mydb", Map.of("owner", "platform"));
        rdsService.modifyDbSnapshotAttribute(
                "source", "restore", List.of("123456789012"), List.of(), "us-east-1");

        DbSnapshot copy = rdsService.copyDbSnapshot(
                source.getDbSnapshotArn(), "copy", true,
                Map.of("Name", "copy"), "custom-options", "kms-key", "us-east-1");

        assertEquals("copy", copy.getDbSnapshotIdentifier());
        assertEquals("manual", copy.getSnapshotType());
        assertNull(copy.getSourceDbSnapshotIdentifier());
        assertEquals(Map.of("owner", "platform", "Name", "copy"), copy.getTags());
        assertEquals("custom-options", copy.getOptionGroupName());
        assertEquals("kms-key", copy.getKmsKeyId());
        assertTrue(copy.isStorageEncrypted());
        assertTrue(copy.getRestoreAccountIds().isEmpty());

        knownKey("kms-key");
        DbInstance restored = rdsService.restoreDbInstanceFromDbSnapshot(
                "restored", "copy", "db.t3.micro", null, false,
                null, null, Map.of(), "us-east-1");
        assertEquals(KEY_ARN, restored.getKmsKeyId());
        verify(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("MOCK_DUMP_DATA"));
    }

    /** A China snapshot ARN is a source a China copy can read; a commercial one is not. */
    @Test
    void copyDbSnapshotReadsAChinaSourceArnWithinItsPartition() {
        regionResolver = new RegionResolver("cn-north-1", "123456789012");
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot source = rdsService.createDbSnapshot("source", "mydb");
        assertEquals("arn:aws-cn:rds:cn-north-1:123456789012:snapshot:source", source.getDbSnapshotArn());

        DbSnapshot copy = rdsService.copyDbSnapshot(source.getDbSnapshotArn(), "copy", false,
                Map.of(), null, null, "cn-north-1");
        assertEquals("copy", copy.getDbSnapshotIdentifier());

        AwsException otherPartition = assertThrows(AwsException.class, () ->
                rdsService.copyDbSnapshot("arn:aws:rds:us-east-1:123456789012:snapshot:source", "other", false,
                        Map.of(), null, null, "cn-north-1"));
        assertEquals("InvalidParameterValue", otherPartition.getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({"cn-north-1,xx-nowhere-9,xx-nowhere-9,aws-cn",
            "cn-north-1,cn-north-1,xx-nowhere-9,aws-cn",
            "cn-north-1,xx-nowhere-9,cn-north-1,aws-cn",
            "us-gov-west-1,xx-nowhere-9,xx-nowhere-9,aws-us-gov"})
    void copyDbSnapshotUsesDeploymentPartitionForCustomRegions(
            String deploymentRegion, String sourceRegion, String targetRegion, String partition) {
        regionResolver = new RegionResolver(deploymentRegion, "123456789012");
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        rdsService.createDbInstance("source-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false,
                false, null, Map.of(), sourceRegion);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot source = rdsService.createDbSnapshot("source", "source-db", Map.of(), sourceRegion);
        assertEquals("arn:" + partition + ":rds:" + sourceRegion + ":123456789012:snapshot:source",
                source.getDbSnapshotArn());

        String foreignArn = source.getDbSnapshotArn().replace("arn:" + partition + ":", "arn:aws:");
        AwsException foreignPartition = assertThrows(AwsException.class, () ->
                rdsService.copyDbSnapshot(foreignArn, "copy", false, Map.of(), null, null, targetRegion));
        assertEquals("InvalidParameterValue", foreignPartition.getErrorCode());

        DbSnapshot copy = rdsService.copyDbSnapshot(source.getDbSnapshotArn(), "copy", false,
                Map.of(), null, null, targetRegion);
        assertEquals("arn:" + partition + ":rds:" + targetRegion + ":123456789012:snapshot:copy",
                copy.getDbSnapshotArn());
        assertEquals("available", copy.getStatus());
    }

    @ParameterizedTest
    @CsvSource({"cn-north-1,us-east-1,xx-nowhere-9,aws-cn",
            "cn-north-1,us-east-1,cn-north-1,aws-cn",
            "us-gov-west-1,us-east-1,xx-nowhere-9,aws-us-gov",
            "us-east-1,cn-north-1,xx-nowhere-9,aws"})
    void copyDbSnapshotRejectsRelabeledForeignSourceArn(
            String deploymentRegion, String sourceRegion, String targetRegion, String targetPartition) {
        regionResolver = new RegionResolver(deploymentRegion, "123456789012");
        rdsService = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        rdsService.createDbInstance("foreign-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false,
                false, null, Map.of(), sourceRegion);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot foreignSource = rdsService.createDbSnapshot("source", "foreign-db", Map.of(), sourceRegion);
        String relabeledArn = "arn:" + targetPartition + ":rds:" + sourceRegion
                + ":123456789012:snapshot:source";
        assertNotEquals(foreignSource.getDbSnapshotArn(), relabeledArn);

        AwsException foreignPartition = assertThrows(AwsException.class, () ->
                rdsService.copyDbSnapshot(relabeledArn, "copy", false, Map.of(), null, null, targetRegion));
        assertEquals("InvalidParameterValue", foreignPartition.getErrorCode());

        rdsService.createDbInstance("local-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false,
                false, null, Map.of(), targetRegion);
        DbSnapshot localSource = rdsService.createDbSnapshot("local-source", "local-db", Map.of(), targetRegion);
        DbSnapshot copy = rdsService.copyDbSnapshot(localSource.getDbSnapshotArn(), "copy", false,
                Map.of(), null, null, targetRegion);
        assertEquals("arn:" + targetPartition + ":rds:" + targetRegion + ":123456789012:snapshot:copy",
                copy.getDbSnapshotArn());
        assertEquals("available", copy.getStatus());
    }

    @Test
    void copyDbSnapshotRejectsDuplicateTargetsAndUnavailableSources() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot source = rdsService.createDbSnapshot("source", "mydb");
        rdsService.copyDbSnapshot("source", "copy", false, Map.of(), null, null, "us-east-1");

        AwsException duplicate = assertThrows(AwsException.class, () ->
                rdsService.copyDbSnapshot(source.getDbSnapshotArn(), "copy", false,
                        Map.of(), null, null, "us-east-1"));
        assertEquals("DBSnapshotAlreadyExists", duplicate.getErrorCode());

        source.setStatus("creating");
        AwsException unavailable = assertThrows(AwsException.class, () ->
                rdsService.copyDbSnapshot("source", "other", false,
                        Map.of(), null, null, "us-east-1"));
        assertEquals("InvalidDBSnapshotState", unavailable.getErrorCode());
    }

    @Test
    void copyDbSnapshotFromAnotherRegionNeedsOnlyTheSourceArn() {
        rdsService.createDbInstance("source-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false,
                false, null, Map.of(), "us-west-2");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot source = rdsService.createDbSnapshot(
                "source", "source-db", Map.of(), "us-west-2");

        DbSnapshot copy = rdsService.copyDbSnapshot(
                source.getDbSnapshotArn(), "copy", false, Map.of(),
                null, null, "us-east-1");
        assertEquals(source.getDbSnapshotArn(), copy.getSourceDbSnapshotIdentifier());
    }

    @Test
    void copyEncryptedDbSnapshotAcrossRegionsRequiresDestinationKmsKey() {
        KmsKey sourceKey = new KmsKey();
        sourceKey.setArn("arn:aws:kms:us-west-2:123456789012:key/source");
        sourceKey.setEnabled(true);
        sourceKey.setKeyState("Enabled");
        doReturn(sourceKey).when(kmsService).describeKey("source-key", "us-west-2");
        rdsService.createDbInstance("source-db", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, "us-west-2", true,
                new DbInstanceSettings(true, "source-key", null, null, null, null));
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot source = rdsService.createDbSnapshot("source", "source-db", Map.of(), "us-west-2");

        AwsException missingKey = assertThrows(AwsException.class, () ->
                rdsService.copyDbSnapshot(source.getDbSnapshotArn(), "copy", false,
                        Map.of(), null, null, "us-east-1"));
        assertEquals("InvalidParameterCombination", missingKey.getErrorCode());

        AwsException wrongRegionKey = assertThrows(AwsException.class, () ->
                rdsService.copyDbSnapshot(source.getDbSnapshotArn(), "copy", false,
                        Map.of(), null, source.getKmsKeyId(), "us-east-1"));
        assertEquals("KMSKeyNotAccessibleFault", wrongRegionKey.getErrorCode());

        knownKey("destination-key", KEY_ARN);
        DbSnapshot copy = rdsService.copyDbSnapshot(source.getDbSnapshotArn(), "copy", false,
                Map.of(), null, "destination-key", "us-east-1");
        assertTrue(copy.isStorageEncrypted());
        assertEquals(KEY_ARN, copy.getKmsKeyId());
        DbInstance restored = rdsService.restoreDbInstanceFromDbSnapshot(
                "restored", "copy", "db.t3.micro", null, false,
                null, null, Map.of(), "us-east-1");
        assertEquals(KEY_ARN, restored.getKmsKeyId());
    }

    @Test
    void modifyDbSnapshotUpdatesEngineVersionAndOptionGroup() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        rdsService.createDbSnapshot("mysnap", "mydb");

        DbSnapshot modified = rdsService.modifyDbSnapshot(
                "mysnap", "14", "new-options", "us-east-1");

        assertEquals("14", modified.getEngineVersion());
        assertEquals("new-options", modified.getOptionGroupName());
    }

    @Test
    void modifyDbSnapshotNamingNothingReturnsTheSnapshotUnchanged() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        rdsService.createDbSnapshot("mysnap", "mydb");
        rdsService.modifyDbSnapshot("mysnap", "14", "new-options", "us-east-1");

        DbSnapshot unchanged = rdsService.modifyDbSnapshot("mysnap", null, null, "us-east-1");

        assertEquals("mysnap", unchanged.getDbSnapshotIdentifier());
        assertEquals("14", unchanged.getEngineVersion());
        assertEquals("new-options", unchanged.getOptionGroupName());
        DbSnapshot stored = rdsService.describeDbSnapshots("mysnap", null, "us-east-1").iterator().next();
        assertEquals("14", stored.getEngineVersion());
        assertEquals("new-options", stored.getOptionGroupName());
        AwsException missing = assertThrows(AwsException.class, () ->
                rdsService.modifyDbSnapshot("no-such-snap", null, null, "us-east-1"));
        assertEquals("DBSnapshotNotFound", missing.getErrorCode());
    }

    @Test
    void createDbSnapshotStoresTagsGivenAtCreation() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");

        DbSnapshot snapshot =
                rdsService.createDbSnapshot("mysnap", "mydb", Map.of("owner", "platform"));

        assertEquals(Map.of("owner", "platform"), snapshot.getTags());
        assertEquals(Map.of("owner", "platform"),
                rdsService.listTagsForResource(snapshot.getDbSnapshotArn()));
    }

    @Test
    void snapshotExportSourceCarriesTheSnapshotsDump() {
        rdsService.createDbInstance("mydb", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot snapshot = rdsService.createDbSnapshot("mysnap", "mydb");

        SnapshotExportSource source = rdsService.snapshotExportSource(snapshot.getDbSnapshotArn(), "us-east-1");

        assertEquals("MOCK_DUMP_DATA", source.sqlDump());
        assertEquals(snapshot.getDbSnapshotArn(), source.sourceArn());
        assertEquals("admin", source.masterUsername());
    }

    @Test
    void snapshotExportSourceRefusesAnArnFromAnotherPartition() {
        rdsService.createDbInstance("mydb", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot snapshot = rdsService.createDbSnapshot("mysnap", "mydb");
        String otherPartition = snapshot.getDbSnapshotArn().replaceFirst("^arn:aws:", "arn:aws-cn:");

        AwsException error = assertThrows(AwsException.class,
                () -> rdsService.snapshotExportSource(otherPartition, "us-east-1"));

        assertEquals("DBSnapshotNotFound", error.getErrorCode());
    }

    @Test
    void snapshotExportSourceRefusesASnapshotWhoseDumpIsMissing() {
        Map<String, StorageBackend<String, ?>> stores = new HashMap<>();
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(eq("rds"), any(), any())).thenAnswer(invocation -> stores.computeIfAbsent(
                invocation.getArgument(1), name -> AccountAwareStorageBackend.inMemory("123456789012")));
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                factory, null, null, null, null, kmsService, null);
        service.createDbInstance("mydb", "postgres", "16.3",
                "admin", "password", "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot snapshot = service.createDbSnapshot("mysnap", "mydb");
        stores.get("rds-snapshot-data.json").clear();

        AwsException error = assertThrows(AwsException.class,
                () -> service.snapshotExportSource(snapshot.getDbSnapshotArn(), "us-east-1"));

        assertEquals("DBSnapshotNotFound", error.getErrorCode());
        assertEquals(404, error.getHttpStatus());
    }

    @Test
    void snapshotExportSourceRefusesAClusterSnapshotWhoseDumpIsMissing() {
        Map<String, StorageBackend<String, ?>> stores = new HashMap<>();
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(eq("rds"), any(), any())).thenAnswer(invocation -> stores.computeIfAbsent(
                invocation.getArgument(1), name -> AccountAwareStorageBackend.inMemory("123456789012")));
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                factory, null, null, null, null, kmsService, null);
        service.createDbCluster("aurora-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("CLUSTER_DUMP");
        DbClusterSnapshot snapshot = service.createDbClusterSnapshot("csnap", "aurora-cluster", Map.of());
        stores.get("rds-snapshot-data.json").clear();

        AwsException error = assertThrows(AwsException.class,
                () -> service.snapshotExportSource(snapshot.getDbClusterSnapshotArn(), "us-east-1"));

        assertEquals("DBClusterSnapshotNotFoundFault", error.getErrorCode());
    }

    private DbClusterSnapshot clusterSnapshotOfNewCluster(String snapshotId) {
        rdsService.createDbCluster("aurora-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("CLUSTER_DUMP");
        return rdsService.createDbClusterSnapshot(snapshotId, "aurora-cluster", Map.of("owner", "platform"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clusterSnapshotCopyRefusesMissingDataWithoutCreatingATarget(boolean mockMode) {
        when(rdsConfig.mock()).thenReturn(mockMode);
        Map<String, StorageBackend<String, ?>> stores = new HashMap<>();
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(eq("rds"), any(), any())).thenAnswer(invocation -> stores.computeIfAbsent(
                invocation.getArgument(1), name -> AccountAwareStorageBackend.inMemory("123456789012")));
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                factory, null, null, null, null, kmsService, null);
        service.createDbCluster("copy-source", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("CLUSTER_DUMP");
        DbClusterSnapshot source = service.createDbClusterSnapshot("source-snapshot", "copy-source", Map.of());
        stores.get("rds-snapshot-data.json").clear();

        AwsException failure = assertThrows(AwsException.class, () ->
                service.copyDbClusterSnapshot(source.getDbClusterSnapshotArn(), "target-snapshot", false, null));

        assertEquals("DBClusterSnapshotNotFoundFault", failure.getErrorCode());
        assertEquals(404, failure.getHttpStatus());
        assertEquals(1, service.describeDbClusterSnapshots("source-snapshot", null, null).size());
        assertEquals("DBClusterSnapshotNotFoundFault", assertThrows(AwsException.class, () ->
                service.describeDbClusterSnapshots("target-snapshot", null, null)).getErrorCode());
        assertTrue(stores.get("rds-snapshot-data.json").scan(key -> true).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "CLUSTER_DUMP"})
    void clusterSnapshotCopyPreservesPresentDataIncludingEmptyPayloads(String payload) {
        rdsService.createDbCluster("copy-source", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn(payload);
        rdsService.createDbClusterSnapshot("source-snapshot", "copy-source", Map.of());

        DbClusterSnapshot copy = rdsService.copyDbClusterSnapshot("source-snapshot", "target-snapshot", false, null);

        assertEquals("available", copy.getStatus());
        assertEquals(payload, rdsService.snapshotExportSource(copy.getDbClusterSnapshotArn(), "us-east-1").sqlDump());
    }

    /** A cluster registered with no container, as in mock mode; mock mode stays on until the test turns it off. */
    private void createClusterWithoutContainer(String id, String engine) {
        when(config.services().rds().mock()).thenReturn(true);
        assertNull(rdsService.createDbCluster(id, engine, null, "admin", "password", "dbname", false, null)
                .getContainerId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"aurora-mysql", "aurora-postgresql"})
    void clusterSnapshotInMockModeHoldsNoDataForAnyEngine(String engine) {
        createClusterWithoutContainer("bare-cluster", engine);

        DbClusterSnapshot snapshot = rdsService.createDbClusterSnapshot("bare-snap", "bare-cluster", Map.of());

        assertEquals("available", snapshot.getStatus());
        verify(containerManager, never()).createPostgresSnapshot(any(), any());
    }

    @Test
    void clusterSnapshotOfAClusterWhoseDumpFailsIsRefusedNotTakenEmpty() {
        DbCluster cluster = rdsService.createDbCluster("down-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        assertNotNull(cluster.getContainerId());
        when(containerManager.createPostgresSnapshot(any(), any())).thenThrow(new IllegalStateException("no container"));

        AwsException refused = assertThrows(AwsException.class,
                () -> rdsService.createDbClusterSnapshot("down-snap", "down-cluster", Map.of()));

        assertEquals("InvalidDBClusterStateFault", refused.getErrorCode());
        assertTrue(rdsService.describeDbClusterSnapshots(null, null, null).isEmpty());
    }

    @Test
    void clusterSnapshotAfterARestartWithNoDaemonIsRefusedNotTakenEmpty(@TempDir Path tempDir) {
        Path clusterFile = tempDir.resolve("clusters.json");
        PersistentStorage<String, DbCluster> clusters =
                new PersistentStorage<>(clusterFile, new TypeReference<Map<String, DbCluster>>() {});
        RdsService first = newService(containerManager, proxyManager, new InMemoryStorage<>(), clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        first.createDbCluster("restart-cluster", "aurora-postgresql", "16.3", "admin", "password",
                "dbname", false, null);
        assertNotNull(clusters.get("us-east-1::restart-cluster").orElseThrow().getContainerId());

        // Fresh storage read back from disk, as a real restart would see it: containerId is
        // transient so it never round-trips, same as if the daemon just hadn't answered yet.
        PersistentStorage<String, DbCluster> reloadedClusters =
                new PersistentStorage<>(clusterFile, new TypeReference<Map<String, DbCluster>>() {});
        reloadedClusters.load();
        RdsContainerManager daemonDown = mock(RdsContainerManager.class);
        when(daemonDown.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        RdsService restarted = newService(daemonDown, proxyManager, new InMemoryStorage<>(), reloadedClusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();
        DbCluster restoredCluster = restarted.getDbCluster("restart-cluster");
        assertNull(restoredCluster.getContainerId());
        assertEquals(DbInstanceStatus.AVAILABLE, restoredCluster.getStatus());

        AwsException refused = assertThrows(AwsException.class,
                () -> restarted.createDbClusterSnapshot("after-restart-snap", "restart-cluster", Map.of()));

        assertEquals("InvalidDBClusterStateFault", refused.getErrorCode());
        assertTrue(restarted.describeDbClusterSnapshots(null, null, null).isEmpty());
        verify(daemonDown, never()).createPostgresSnapshot(any(), any());
    }

    @Test
    void clusterSnapshotOfAClusterSavedBeforeStartupHistoryWasRecordedIsRefusedNotTakenEmpty(
            @TempDir Path tempDir) throws Exception {
        Path clusterFile = tempDir.resolve("clusters.json");
        PersistentStorage<String, DbCluster> clusters =
                new PersistentStorage<>(clusterFile, new TypeReference<Map<String, DbCluster>>() {});
        RdsService first = newService(containerManager, proxyManager, new InMemoryStorage<>(), clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        first.createDbCluster("legacy-cluster", "aurora-postgresql", "16.3", "admin", "password",
                "dbname", false, null);
        // A record from before the field existed: same JSON with the key removed.
        Files.writeString(clusterFile,
                Files.readString(clusterFile).replaceAll("\"backendNeverStarted\"\\s*:\\s*false\\s*,?", ""));
        assertFalse(Files.readString(clusterFile).contains("backendNeverStarted"));

        PersistentStorage<String, DbCluster> reloaded =
                new PersistentStorage<>(clusterFile, new TypeReference<Map<String, DbCluster>>() {});
        reloaded.load();
        RdsContainerManager daemonDown = mock(RdsContainerManager.class);
        RdsService restarted = newService(daemonDown, proxyManager, new InMemoryStorage<>(), reloaded,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();

        AwsException refused = assertThrows(AwsException.class,
                () -> restarted.createDbClusterSnapshot("legacy-snap", "legacy-cluster", Map.of()));

        assertEquals("InvalidDBClusterStateFault", refused.getErrorCode());
        assertTrue(restarted.describeDbClusterSnapshots(null, null, null).isEmpty());
    }

    @Test
    void clusterSnapshotOfAMysqlClusterWithNoContainerOutsideMockModeHoldsNoData() {
        createClusterWithoutContainer("bare-mysql", "aurora-mysql");
        when(config.services().rds().mock()).thenReturn(false);

        DbClusterSnapshot snapshot = rdsService.createDbClusterSnapshot("bare-snap", "bare-mysql", Map.of());

        assertEquals("available", snapshot.getStatus());
        assertEquals(1, rdsService.describeDbClusterSnapshots("bare-snap", null, null).size());
        verify(containerManager, never()).createPostgresSnapshot(any(), any());
    }

    @Test
    void clusterSnapshotOfALiveMysqlClusterIsRefused() {
        DbCluster cluster = rdsService.createDbCluster("live-mysql", "aurora-mysql", "8.0",
                "admin", "password", "dbname", false, null);
        assertNotNull(cluster.getContainerId());

        AwsException refused = assertThrows(AwsException.class,
                () -> rdsService.createDbClusterSnapshot("live-snap", "live-mysql", Map.of()));

        assertEquals("InvalidDBClusterStateFault", refused.getErrorCode());
        assertTrue(rdsService.describeDbClusterSnapshots(null, null, null).isEmpty());
    }

    @Test
    void clusterSnapshotOfALivePostgresClusterDumpsIt() {
        DbCluster cluster = rdsService.createDbCluster("live-pg", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        assertNotNull(cluster.getContainerId());
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");

        rdsService.createDbClusterSnapshot("pg-snap", "live-pg", Map.of());

        verify(containerManager).createPostgresSnapshot(cluster.getContainerId(), "admin");
    }

    @Test
    void restoreFromAnEmptyClusterSnapshotSkipsTheContainerRestore() {
        createClusterWithoutContainer("bare-cluster", "aurora-mysql");
        rdsService.createDbClusterSnapshot("bare-snap", "bare-cluster", Map.of());
        when(config.services().rds().mock()).thenReturn(false);

        rdsService.restoreDbClusterFromSnapshot("restored", "bare-snap", "aurora-mysql", null, null, null, null,
                null, null, null, null, false, null, null);

        verify(containerManager, never()).restorePostgresSnapshot(any(), any(), any());
    }

    @Test
    void createDbClusterSnapshotRecordsTheClusterAndItsData() {
        DbClusterSnapshot snapshot = clusterSnapshotOfNewCluster("csnap");

        assertEquals("csnap", snapshot.getDbClusterSnapshotIdentifier());
        assertEquals("aurora-cluster", snapshot.getDbClusterIdentifier());
        assertEquals("available", snapshot.getStatus());
        assertEquals("manual", snapshot.getSnapshotType());
        assertEquals(100, snapshot.getPercentProgress());
        assertEquals("aurora-postgresql", snapshot.getEngineIdentifier());
        assertEquals("16.3", snapshot.getEngineVersion());
        assertEquals("admin", snapshot.getMasterUsername());
        assertEquals("dbname", snapshot.getDatabaseName());
        assertEquals("arn:aws:rds:us-east-1:123456789012:cluster-snapshot:csnap", snapshot.getDbClusterSnapshotArn());
        assertEquals(Map.of("owner", "platform"), snapshot.getTags());
        assertEquals(Map.of("owner", "platform"), rdsService.listTagsForResource(snapshot.getDbClusterSnapshotArn()));
        verify(containerManager).createPostgresSnapshot(any(), eq("admin"));

        assertEquals(1, rdsService.describeDbClusterSnapshots(null, null, null).size());
        assertEquals(1, rdsService.describeDbClusterSnapshots(null, "aurora-cluster", "manual").size());
        assertTrue(rdsService.describeDbClusterSnapshots(null, "other-cluster", null).isEmpty());
        assertTrue(rdsService.describeDbClusterSnapshots(null, null, "automated").isEmpty());

        assertEquals("DBClusterSnapshotAlreadyExistsFault", assertThrows(AwsException.class,
                () -> rdsService.createDbClusterSnapshot("csnap", "aurora-cluster", null)).getErrorCode());
        assertEquals("DBClusterNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.createDbClusterSnapshot("other", "absent-cluster", null)).getErrorCode());
        assertEquals("DBClusterSnapshotNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.describeDbClusterSnapshots("absent", null, null)).getErrorCode());
    }

    @ParameterizedTest
    @CsvSource({
            "snapshot, true, , false", "snapshot, true, false, false", "snapshot, true, true, true",
            "snapshot, false, , false", "snapshot, false, false, false", "snapshot, false, true, true",
            "point, true, , false", "point, true, false, false", "point, true, true, true",
            "point, false, , false", "point, false, false, false", "point, false, true, true"
    })
    void clusterRestoreIamDefaultsToDisabled(String path, boolean sourceEnabled, Boolean requested,
                                              boolean expected) {
        DbCluster source = rdsService.createDbCluster("iam-source", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", sourceEnabled, null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("CLUSTER_DUMP");
        DbClusterSnapshot snapshot = rdsService.createDbClusterSnapshot("iam-snapshot", "iam-source", null);
        clearInvocations(proxyManager);

        DbCluster restored = "snapshot".equals(path)
                ? rdsService.restoreDbClusterFromSnapshot("iam-restored", "iam-snapshot", "aurora-postgresql",
                        null, null, null, null, null, null, requested, null, false, null, "us-east-1")
                : rdsService.restoreDbClusterToPointInTime("iam-restored", "iam-source", null, null,
                        null, true, null, null, null, requested, null, false, null, "us-east-1");

        assertEquals(expected, restored.isIamDatabaseAuthenticationEnabled());
        assertEquals(expected, rdsService.getDbCluster("iam-restored").isIamDatabaseAuthenticationEnabled());
        assertEquals(sourceEnabled, source.isIamDatabaseAuthenticationEnabled());
        assertEquals(sourceEnabled, snapshot.isIamDatabaseAuthenticationEnabled());
        verify(proxyManager).startProxy(any(), any(), any(), eq(expected), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void clusterSnapshotCanBeCopiedRestoredAndDeleted() {
        DbClusterSnapshot source = clusterSnapshotOfNewCluster("csnap");

        DbClusterSnapshot copy =
                rdsService.copyDbClusterSnapshot(source.getDbClusterSnapshotArn(), "csnap-copy", true, Map.of("stage", "test"));
        assertEquals("csnap-copy", copy.getDbClusterSnapshotIdentifier());
        assertEquals(source.getDbClusterSnapshotArn(), copy.getSourceDbClusterSnapshotArn());
        assertEquals(Map.of("owner", "platform", "stage", "test"), copy.getTags());
        assertEquals("DBClusterSnapshotAlreadyExistsFault", assertThrows(AwsException.class,
                () -> rdsService.copyDbClusterSnapshot("csnap", "csnap-copy", false, null)).getErrorCode());

        // SnapshotIdentifier takes the ARN as well as the name, as aws_rds_cluster commonly passes it.
        DbCluster restored = rdsService.restoreDbClusterFromSnapshot("restored-cluster", copy.getDbClusterSnapshotArn(),
                "aurora-postgresql", null, null, null, null, null, null, null, null, false, Map.of("env", "restore"), "us-east-1");
        assertEquals("restored-cluster", restored.getDbClusterIdentifier());
        assertEquals("admin", restored.getMasterUsername());
        assertEquals("dbname", restored.getDatabaseName());
        assertEquals("16.3", restored.getEngineVersion());
        assertEquals("restore", restored.getTags().get("env"));
        verify(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("CLUSTER_DUMP"));

        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("mysql-cluster", "csnap", "aurora-mysql",
                        null, null, null, null, null, null, null, null, false, null, "us-east-1")).getErrorCode());
        assertEquals("DBClusterSnapshotNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("other-cluster",
                        "arn:aws:rds:us-east-1:123456789012:cluster-snapshot:absent", "aurora-postgresql",
                        null, null, null, null, null, null, null, null, false, null, "us-east-1")).getErrorCode());

        DbClusterSnapshot deleted = rdsService.deleteDbClusterSnapshot("csnap");
        assertEquals("deleted", deleted.getStatus());
        assertEquals("DBClusterSnapshotNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.deleteDbClusterSnapshot("csnap")).getErrorCode());
        assertEquals(1, rdsService.describeDbClusterSnapshots(null, null, null).size());

        source.setStatus("creating");
        copy.setStatus("copying");
        assertEquals("InvalidDBClusterSnapshotStateFault", assertThrows(AwsException.class,
                () -> rdsService.deleteDbClusterSnapshot("csnap-copy")).getErrorCode());
    }

    /**
     * RestoreDBClusterFromSnapshot takes a DB snapshot by its ARN ("you can use only the ARN to specify a DB
     * snapshot"), into a cluster of the snapshot's own engine, which keeps its version, or of the Aurora engine of its
     * product, which runs that engine's default version. The cluster takes the snapshot's credentials, database,
     * storage and Provisioned IOPS, not the class or storage type of its one instance, and Floci loads its data. The
     * name of a DB snapshot names no cluster snapshot, and another product's engine is refused. An encrypted
     * snapshot's KMS key encrypts the cluster ("encrypted using the KMS key that was used to encrypt the DB snapshot").
     */
    @Test
    void aClusterIsRestoredFromADbSnapshotByItsArn() {
        KmsKey key = new KmsKey();
        key.setArn("arn:aws:kms:us-east-1:123456789012:key/pg");
        key.setEnabled(true);
        key.setKeyState("Enabled");
        doReturn(key).when(kmsService).describeKey("pg-key", "us-east-1");
        rdsService.createDbInstance("pgdb", "postgres", "16.14", "admin", "password",
                "dbname", "db.t3.micro", 100, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(true, "pg-key", 1, null, null, null).withStorageType("io1").withIops(1000),
                null, null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("PG_DUMP");
        String arn = rdsService.createDbSnapshot("pgsnap", "pgdb").getDbSnapshotArn();

        DbCluster multiAz = rdsService.restoreDbClusterFromSnapshot("multi-az", arn, "postgres",
                null, null, null, null, null, null, null, null, false, null, "us-east-1");
        assertEquals("16.14", multiAz.getEngineVersion());
        assertEquals("admin", multiAz.getMasterUsername());
        assertEquals("dbname", multiAz.getDatabaseName());
        DbCluster stored = rdsService.getDbCluster("multi-az", "us-east-1");
        assertTrue(stored.isStorageEncrypted());
        assertEquals("arn:aws:kms:us-east-1:123456789012:key/pg", stored.getKmsKeyId());
        assertEquals(100, stored.getAllocatedStorage());
        assertEquals(1000, stored.getIops());
        assertNull(stored.getDbClusterInstanceClass());
        assertNull(stored.getStorageType());
        verify(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("PG_DUMP"));

        DbCluster aurora = rdsService.restoreDbClusterFromSnapshot("aurora", arn, "aurora-postgresql",
                null, null, null, null, null, null, null, null, false, null, "us-east-1");
        assertEquals("aurora-postgresql", aurora.getEngineIdentifier());
        assertEquals("16.3", aurora.getEngineVersion());
        assertNull(rdsService.getDbCluster("aurora", "us-east-1").getAllocatedStorage());

        assertEquals("DBClusterSnapshotNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("by-name", "pgsnap", "postgres",
                        null, null, null, null, null, null, null, null, false, null, "us-east-1")).getErrorCode());
        AwsException incompatible = assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("other-product", arn, "aurora-mysql",
                        null, null, null, null, null, null, null, null, false, null, "us-east-1"));
        assertEquals("InvalidParameterCombination", incompatible.getErrorCode());
        assertTrue(incompatible.getMessage().contains("isn't compatible with engine postgres"),
                incompatible.getMessage());
        for (String absent : List.of(arn.replace(":pgsnap", ":absent"),
                arn.replaceFirst(":[0-9]{12}:", ":999999999999:"))) {
            assertEquals("DBSnapshotNotFound", assertThrows(AwsException.class,
                    () -> rdsService.restoreDbClusterFromSnapshot("absent", absent, "postgres",
                            null, null, null, null, null, null, null, null, false, null, "us-east-1"))
                    .getErrorCode());
        }
    }

    /**
     * A cluster restored as the other engine of its snapshot's product runs a version of the snapshot's major version,
     * as the Aurora user guide migrates an RDS for PostgreSQL snapshot ("must use the same or a lower minor version as
     * the Aurora PostgreSQL"): the engine's default where it is of that major, else its catalogued version of it. A
     * named version of another major, and a snapshot of a major the engine has none of, are refused.
     */
    @Test
    void aClusterRestoredAsAnotherEngineRunsTheSnapshotsMajorVersion() {
        rdsService.createDbInstance("pg17", "postgres", "17.4",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("PG_DUMP");
        String arn = rdsService.createDbSnapshot("pg17snap", "pg17").getDbSnapshotArn();

        assertEquals("17.4", rdsService.restoreDbClusterFromSnapshot("aurora17", arn, "aurora-postgresql",
                null, null, null, null, null, null, null, null, false, null, "us-east-1").getEngineVersion());
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("aurora16", arn, "aurora-postgresql",
                        "16.3", null, null, null, null, null, null, null, false, null, "us-east-1"))
                .getErrorCode());

        rdsService.createDbInstance("my84", "mysql", "8.4",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createMysqlSnapshot(any(), any(), any(), any())).thenReturn("MYSQL_DUMP");
        String mysql84 = rdsService.createDbSnapshot("my84snap", "my84").getDbSnapshotArn();
        assertEquals("InvalidParameterCombination", assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("aurora-84", mysql84, "aurora-mysql",
                        null, null, null, null, null, null, null, null, false, null, "us-east-1"))
                .getErrorCode());
        assertThrows(AwsException.class, () -> rdsService.getDbCluster("aurora-84", "us-east-1"));
    }

    /** A MySQL DB snapshot restores into an Aurora MySQL cluster at its default version, its data loaded as MySQL's. */
    @Test
    void aMysqlDbSnapshotRestoresAsAnAuroraMysqlCluster() {
        rdsService.createDbInstance("mydb", "mysql", "8.0",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createMysqlSnapshot(any(), any(), any(), any())).thenReturn("MYSQL_DUMP");
        String arn = rdsService.createDbSnapshot("mysnap", "mydb").getDbSnapshotArn();

        DbCluster aurora = rdsService.restoreDbClusterFromSnapshot("aurora-mysql", arn, "aurora-mysql",
                null, null, null, null, null, null, null, null, false, null, "us-east-1");

        assertEquals("8.0.mysql_aurora.3.05.2", aurora.getEngineVersion());
        verify(containerManager).restoreMysqlSnapshot(eq(DatabaseEngine.MYSQL), any(), eq("admin"), eq("password"),
                eq("MYSQL_DUMP"));
        verify(containerManager, never()).restorePostgresSnapshot(any(), any(), any());
    }

    @Test
    void failedProtectedClusterRestoreLeavesNoCluster() {
        clusterSnapshotOfNewCluster("csnap");
        doThrow(new RuntimeException("failed restore"))
                .when(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("CLUSTER_DUMP"));

        AwsException failure = assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("restored-cluster", "csnap", "aurora-postgresql",
                        null, null, null, null, null, null, null, null, true, null, "us-east-1"));

        assertEquals("InvalidDBClusterSnapshotStateFault", failure.getErrorCode());
        assertEquals(0, failure.getCause().getSuppressed().length);
        assertEquals("DBClusterNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.getDbCluster("restored-cluster")).getErrorCode());
    }

    @Test
    void restoreClusterFromSnapshotUsesRequestedPortAndReleasesItOnDelete() {
        clusterSnapshotOfNewCluster("csnap");

        DbCluster restored = rdsService.restoreDbClusterFromSnapshot("restored-cluster", "csnap",
                "aurora-postgresql", null, 7005, null, null, null, null, null, null,
                false, null, "us-east-1");
        assertEquals(7005, restored.getEndpoint().port());
        assertEquals(7005, restored.getProxyPort());
        assertEquals(7005, rdsService.getDbCluster("restored-cluster").getEndpoint().port());
        verify(proxyManager).startProxy(any(), any(), any(), anyBoolean(), eq(7005), any(), anyInt(),
                any(), any(), any(), any(), any(), any());

        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("duplicate-port", "csnap",
                        "aurora-postgresql", null, 7005, null, null, null, null, null, null,
                        false, null, "us-east-1")).getErrorCode());

        DbCluster outsideRange = rdsService.restoreDbClusterFromSnapshot("outside-range", "csnap",
                "aurora-postgresql", null, 5432, null, null, null, null, null, null,
                false, null, "us-east-1");
        assertNotEquals(5432, outsideRange.getProxyPort());
        assertTrue(outsideRange.getProxyPort() >= 7000 && outsideRange.getProxyPort() <= 7099);
        assertNotEquals(restored.getProxyPort(), outsideRange.getProxyPort());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.restoreDbClusterFromSnapshot("invalid-port", "csnap",
                        "aurora-postgresql", null, 1149, null, null, null, null, null, null,
                        false, null, "us-east-1")).getErrorCode());

        rdsService.deleteDbCluster("restored-cluster");
        DbCluster reused = rdsService.restoreDbClusterFromSnapshot("reused-port", "csnap",
                "aurora-postgresql", null, 7005, null, null, null, null, null, null,
                false, null, "us-east-1");
        assertEquals(7005, reused.getEndpoint().port());
    }

    @Test
    void clusterSnapshotRestoreAttributeIsSharedLikeAnInstanceSnapshots() {
        clusterSnapshotOfNewCluster("csnap");

        DbClusterSnapshot shared = rdsService.modifyDbClusterSnapshotAttribute(
                "csnap", "restore", List.of("111122223333", "all"), null, "us-east-1");
        assertEquals(List.of("111122223333", "all"), shared.getRestoreAccountIds());
        DbClusterSnapshot narrowed = rdsService.modifyDbClusterSnapshotAttribute(
                "csnap", "restore", null, List.of("all"), "us-east-1");
        assertEquals(List.of("111122223333"), narrowed.getRestoreAccountIds());
        assertEquals(List.of("111122223333"),
                rdsService.describeDbClusterSnapshotAttributes("csnap", "us-east-1").getRestoreAccountIds());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.modifyDbClusterSnapshotAttribute("csnap", "engine", List.of("x"), null, "us-east-1")).getErrorCode());
    }

    @Test
    void dbSnapshotTagsRoundTripAndMutateByArn() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        DbSnapshot snapshot =
                rdsService.createDbSnapshot("mysnap", "mydb");

        rdsService.addTagsToResource(snapshot.getDbSnapshotArn(), Map.of("Name", "mysnap"));
        assertEquals(Map.of("Name", "mysnap"),
                rdsService.listTagsForResource(snapshot.getDbSnapshotArn()));

        rdsService.removeTagsFromResource(snapshot.getDbSnapshotArn(), List.of("Name"));
        assertEquals(Map.of(), rdsService.listTagsForResource(snapshot.getDbSnapshotArn()));
    }

    @Test
    void dbSnapshotArnAndTagsAreScopedToTheRequestRegion() {
        rdsService.createDbInstance("mydb", "postgres", "13", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), "us-west-2");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");

        DbSnapshot snapshot =
                rdsService.createDbSnapshot("mysnap", "mydb", Map.of("owner", "west-team"), "us-west-2");

        assertEquals("arn:aws:rds:us-west-2:123456789012:snapshot:mysnap", snapshot.getDbSnapshotArn());

        // Reachable and taggable through the region it was created in.
        assertEquals(1, rdsService.describeDbSnapshots("mysnap", null, "us-west-2").size());
        assertEquals(Map.of("owner", "west-team"),
                rdsService.listTagsForResource(snapshot.getDbSnapshotArn(), "us-west-2"));
        rdsService.addTagsToResource(snapshot.getDbSnapshotArn(), Map.of("Name", "west-snap"), "us-west-2");
        assertEquals(Map.of("owner", "west-team", "Name", "west-snap"),
                rdsService.listTagsForResource(snapshot.getDbSnapshotArn(), "us-west-2"));

        // A different region must not see or resolve another region's snapshot.
        assertThrows(AwsException.class, () -> rdsService.describeDbSnapshots("mysnap", null, "us-east-1"));
        assertTrue(rdsService.describeDbSnapshots(null, null, "us-east-1").isEmpty());
    }

    @Test
    void createDbSnapshotThrowsOnDumpFailure() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenThrow(new RuntimeException("dump failed"));

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbSnapshot("mysnap", "mydb"));

        assertEquals("InvalidDBInstanceState", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("Failed to create snapshot: dump failed"));
    }

    @Test
    void restoreDbInstanceFromDbSnapshotRestoresData() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");

        rdsService.createDbSnapshot("mysnap", "mydb");

        DbInstance restored = rdsService.restoreDbInstanceFromDbSnapshot("restored-db", "mysnap", "db.t3.large", "us-east-1a", false, null, null, Map.of());

        assertEquals("restored-db", restored.getDbInstanceIdentifier());
        assertEquals("db.t3.large", restored.getDbInstanceClass());
        assertEquals(DatabaseEngine.POSTGRES, restored.getEngine());
        assertEquals("admin", restored.getMasterUsername());
        assertEquals("us-east-1a", restored.getAvailabilityZone());
        assertEquals("dbname", restored.getDbName());
        verify(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("MOCK_DUMP_DATA"));
    }

    @Test
    void restoreDbInstanceFromDbSnapshotThrowsOnRestoreFailure() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        rdsService.createDbSnapshot("mysnap", "mydb");

        Mockito.doThrow(new RuntimeException("failed restore"))
                .when(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("MOCK_DUMP_DATA"));

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.restoreDbInstanceFromDbSnapshot("restored-db", "mysnap", "db.t3.large", "us-east-1a", false, null, null, Map.of()));

        assertEquals("InvalidDBSnapshotState", exception.getErrorCode());
        assertTrue(exception.getMessage().contains("Failed to restore snapshot: failed restore"));
    }
    @Test
    void restoreDbInstanceFromDbSnapshotCleansUpTheTargetRegionOnFailure() {
        rdsService.createDbInstance("source", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false,
                false, null, Map.of(), "eu-west-1");
        rdsService.createDbInstance("restored-db", "postgres", "13",
                "admin", "password", "defaultdb", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        rdsService.createDbSnapshot("mysnap", "source", Map.of(), "eu-west-1");
        doThrow(new RuntimeException("failed restore"))
                .when(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("MOCK_DUMP_DATA"));

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.restoreDbInstanceFromDbSnapshot(
                        "restored-db", "mysnap", "db.t3.large", null, false,
                        null, null, Map.of(), "eu-west-1"));

        assertEquals("InvalidDBSnapshotState", exception.getErrorCode());
        assertEquals("defaultdb", rdsService.getDbInstance("restored-db").getDbName());
        AwsException missingTarget = assertThrows(AwsException.class,
                () -> rdsService.getDbInstance("restored-db", "eu-west-1"));
        assertEquals("DBInstanceNotFound", missingTarget.getErrorCode());
    }


    @Test
    void describeDbSnapshotsFiltersCorrectly() {
        rdsService.createDbInstance("mydb1", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        rdsService.createDbInstance("mydb2", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");

        rdsService.createDbSnapshot("snap1", "mydb1");
        rdsService.createDbSnapshot("snap2", "mydb2");

        // 1. Describe all
        Collection<DbSnapshot> all = rdsService.describeDbSnapshots(null, null);
        assertEquals(2, all.size());

        // 2. Describe by snapshot ID
        Collection<DbSnapshot> snap1Result = rdsService.describeDbSnapshots("snap1", null);
        assertEquals(1, snap1Result.size());
        assertEquals("snap1", snap1Result.iterator().next().getDbSnapshotIdentifier());

        // 3. Describe by invalid snapshot ID throws
        assertThrows(AwsException.class, () -> rdsService.describeDbSnapshots("invalid-snap", null));

        // 4. Describe by DB instance ID
        Collection<DbSnapshot> inst1Result = rdsService.describeDbSnapshots(null, "mydb1");
        assertEquals(1, inst1Result.size());
        assertEquals("snap1", inst1Result.iterator().next().getDbSnapshotIdentifier());
    }

    @Test
    void describeDbSnapshotAttributesDefaultsToNoSharedAccounts() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        rdsService.createDbSnapshot("mysnap", "mydb");

        DbSnapshot snapshot =
                rdsService.describeDbSnapshotAttributes("mysnap");
        assertEquals(List.of(), snapshot.getRestoreAccountIds());

        assertThrows(AwsException.class, () -> rdsService.describeDbSnapshotAttributes("missing-snap"));
    }

    @Test
    void modifyDbSnapshotAttributeAddsAndRemovesRestoreAccountIds() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("MOCK_DUMP_DATA");
        rdsService.createDbSnapshot("mysnap", "mydb");

        DbSnapshot added = rdsService.modifyDbSnapshotAttribute(
                "mysnap", "restore", List.of("111111111111", "222222222222"), List.of());
        assertEquals(List.of("111111111111", "222222222222"), added.getRestoreAccountIds());

        DbSnapshot removed = rdsService.modifyDbSnapshotAttribute(
                "mysnap", "restore", List.of(), List.of("111111111111"));
        assertEquals(List.of("222222222222"), removed.getRestoreAccountIds());

        AwsException badAttribute = assertThrows(AwsException.class, () ->
                rdsService.modifyDbSnapshotAttribute("mysnap", "share", List.of("333333333333"), List.of()));
        assertEquals("InvalidParameterValue", badAttribute.getErrorCode());
    }

    @Test
    void failedInstanceRestoreClearsRuntimeStateAndKeepsItsEndpointPort() {
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        instances.put("broken", persistedInstance("broken", "123456789012", "secret", 7000));
        RdsContainerManager restoredContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager restoredProxyManager = mock(RdsProxyManager.class);
        String runtimeId = "arn:aws:rds:us-east-1:123456789012:db:broken";
        RdsContainerHandle restoredHandle = new RdsContainerHandle(
                "restored-container", runtimeId, "broken", "127.0.0.1", 15432);
        RdsContainerHandle replacementHandle = new RdsContainerHandle(
                "replacement-container", "arn:aws:rds:us-east-1:123456789012:db:replacement",
                "replacement", "127.0.0.1", 15433);
        when(restoredContainerManager.tryStart(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(restoredHandle, replacementHandle);
        Mockito.doThrow(new IllegalStateException("relay failed"))
                .doNothing()
                .doNothing()
                .when(restoredProxyManager).startProxy(
                        any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        Mockito.doThrow(new IllegalStateException("cleanup failed"))
                .doNothing()
                .doNothing()
                .when(restoredProxyManager).stopProxy(any());
        Mockito.doThrow(new IllegalStateException("restore container cleanup failed"))
                .doThrow(new IllegalStateException("delete container cleanup failed"))
                .doNothing()
                .when(restoredContainerManager).stop(ArgumentMatchers.argThat(
                        handle -> runtimeId.equals(handle.getRuntimeId())));
        RdsService restoredService = newService(
                restoredContainerManager, restoredProxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        restoredService.restorePersistedRuntime();

        DbInstance failed = restoredService.getDbInstance("broken");
        assertEquals(DbInstanceStatus.AVAILABLE, failed.getStatus());
        assertEquals(7000, failed.getEndpoint().port());
        assertEquals("restored-container", failed.getContainerId());
        assertNull(failed.getContainerHost());
        assertEquals(0, failed.getContainerPort());
        assertEquals(7000, failed.getProxyPort());

        assertThrows(IllegalStateException.class, () ->
                restoredService.deleteDbInstance("broken"));
        assertEquals(DbInstanceStatus.DELETING,
                restoredService.getDbInstance("broken").getStatus());
        verify(restoredContainerManager, never()).removeVolume(any(), any(), any());

        assertDoesNotThrow(() -> restoredService.deleteDbInstance("broken"));
        assertThrows(AwsException.class, () -> restoredService.getDbInstance("broken"));
        verify(restoredContainerManager, times(3)).stop(
                ArgumentMatchers.argThat(
                        handle -> runtimeId.equals(handle.getRuntimeId())));
        verify(restoredContainerManager).removeVolume(any(), any(), any());

        DbInstance replacement = restoredService.createDbInstance(
                "replacement", "postgres", "16.3", "admin", "secret", "app",
                "db.t3.micro", 20, false, null, null, null);
        assertEquals(7000, replacement.getEndpoint().port());
    }

    @Test
    void failedRestoresKeepEveryInstancePortAcrossTheNextBoot() {
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        instances.put("user", persistedInstance("user", "123456789012", "secret", 7001));
        instances.put("auth", persistedInstance("auth", "123456789012", "secret", 7002));
        instances.put("oms", persistedInstance("oms", "123456789012", "secret", 7003));
        RdsContainerManager failingContainerManager = mock(RdsContainerManager.class);
        when(failingContainerManager.tryStart(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("Docker start failed"));
        RdsService failedBoot = newService(
                failingContainerManager, mock(RdsProxyManager.class), instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        failedBoot.restorePersistedRuntime();

        for (String id : List.of("user", "auth", "oms")) {
            assertEquals(DbInstanceStatus.AVAILABLE, failedBoot.getDbInstance(id).getStatus());
        }
        assertEquals(Map.of("user", 7001, "auth", 7002, "oms", 7003),
                failedBoot.listDbInstances(null).stream().collect(Collectors.toMap(
                        DbInstance::getDbInstanceIdentifier, instance -> instance.getEndpoint().port())));

        RdsContainerManager healthyContainerManager = mock(RdsContainerManager.class);
        when(healthyContainerManager.tryStart(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> new RdsContainerHandle(
                        "container-" + invocation.getArgument(1), invocation.getArgument(0),
                        invocation.getArgument(1), "127.0.0.1", 15432));
        RdsService nextBoot = newService(
                healthyContainerManager, mock(RdsProxyManager.class), instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        nextBoot.restorePersistedRuntime();

        assertEquals(Map.of("user", 7001, "auth", 7002, "oms", 7003),
                nextBoot.listDbInstances(null).stream().collect(Collectors.toMap(
                        DbInstance::getDbInstanceIdentifier, instance -> instance.getEndpoint().port())));
        for (DbInstance restored : nextBoot.listDbInstances(null)) {
            assertEquals(DbInstanceStatus.AVAILABLE, restored.getStatus());
            assertEquals(restored.getEndpoint().port(), restored.getProxyPort());
        }
    }

    @Test
    void backendRetryAfterFailedRestoreRelaysOnThePersistedPort() {
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbInstance persisted = persistedInstance("broken", "123456789012", "secret", 7005);
        instances.put("broken", persisted);
        RdsContainerManager restoredContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager restoredProxyManager = mock(RdsProxyManager.class);
        when(restoredContainerManager.tryStart(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("Docker start failed"))
                .thenReturn(new RdsContainerHandle(
                        "retried-container", persisted.getDbInstanceArn(), "broken", "127.0.0.1", 15432));
        RdsService restoredService = newService(
                restoredContainerManager, restoredProxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        restoredService.restorePersistedRuntime();

        DbInstance retried = restoredService.ensureInstanceBackend("broken", "us-east-1");

        assertEquals(7005, retried.getProxyPort());
        assertEquals("retried-container", retried.getContainerId());
        verify(restoredProxyManager).startProxy(
                eq("rds-resource:" + persisted.getDbInstanceArn()), eq(persisted.getDbInstanceArn()),
                any(), anyBoolean(), eq(7005), eq("127.0.0.1"), eq(15432),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void restoreReservesPersistedPortsBeforeAllocatingForRecordsWithoutOne() {
        when(config.services().rds().mock()).thenReturn(true);
        InMemoryStorage<String, DbCluster> clusters = new InMemoryStorage<>();
        clusters.put("cluster1", persistedCluster("123456789012", "secret", 0));
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        instances.put("owner", persistedInstance("owner", "123456789012", "secret", 7000));
        RdsService restoredService = newService(
                containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        restoredService.restorePersistedRuntime();

        assertEquals(7000, restoredService.getDbInstance("owner").getProxyPort());
        assertEquals(7001, restoredService.getDbCluster("cluster1").getProxyPort());
    }

    @Test
    void failedInstanceStartPreservesPersistedContainerIdentityForDeletion() {
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbInstance persisted = persistedInstance(
                "broken", "123456789012", "secret", 7000);
        persisted.setContainerId("persisted-container");
        instances.put("broken", persisted);
        RdsContainerManager restoredContainerManager = mock(RdsContainerManager.class);
        when(restoredContainerManager.tryStart(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("Docker start failed"));
        RdsService restoredService = newService(
                restoredContainerManager, mock(RdsProxyManager.class), instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        restoredService.restorePersistedRuntime();

        DbInstance failed = restoredService.getDbInstance("broken");
        assertEquals(DbInstanceStatus.AVAILABLE, failed.getStatus());
        assertEquals(7000, failed.getEndpoint().port());
        assertEquals(7000, failed.getProxyPort());
        assertEquals("persisted-container", failed.getContainerId());
        assertNull(failed.getContainerHost());
        assertEquals(0, failed.getContainerPort());

        assertDoesNotThrow(() -> restoredService.deleteDbInstance("broken"));
        verify(restoredContainerManager).stop(
                ArgumentMatchers.argThat(handle ->
                        "persisted-container".equals(handle.getContainerId())
                                && persisted.getDbInstanceArn().equals(handle.getRuntimeId())));
        assertThrows(AwsException.class, () -> restoredService.getDbInstance("broken"));
    }

    @Test
    void restorePortExhaustionMarksEachUnrestorableInstanceAndContinues() {
        when(config.services().rds().mock()).thenReturn(true);
        when(config.services().rds().proxyBasePort()).thenReturn(7000);
        when(config.services().rds().proxyMaxPort()).thenReturn(7000);
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        instances.put("first", persistedInstance(
                "first", "123456789012", "secret", 7000));
        instances.put("second", persistedInstance(
                "second", "123456789012", "secret", 7000));
        RdsService restoredService = newService(
                containerManager, proxyManager, instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        assertDoesNotThrow(restoredService::restorePersistedRuntime);

        Collection<DbInstance> restored = restoredService.listDbInstances(null);
        assertEquals(2, restored.size());
        assertEquals(1, restored.stream()
                .filter(instance -> instance.getStatus() == DbInstanceStatus.AVAILABLE)
                .count());
        DbInstance failed = restored.stream()
                .filter(instance -> instance.getStatus() == DbInstanceStatus.FAILED)
                .findFirst()
                .orElseThrow();
        assertNull(failed.getEndpoint());
        assertEquals(0, failed.getProxyPort());
    }

    @Test
    void retryOfEndpointlessInstanceAndClusterAdvertisesTheRequestedPort() {
        when(rdsConfig.advertiseRequestedPort()).thenReturn(true);
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        InMemoryStorage<String, DbCluster> clusters = new InMemoryStorage<>();
        DbInstance instance = persistedInstance("legacy", "123456789012", "secret", 7000);
        instance.setStatus(DbInstanceStatus.FAILED);
        instance.setEndpoint(null);
        instance.setProxyPort(0);
        instance.setRequestedPort(5432);
        instances.put("legacy", instance);
        DbCluster cluster = persistedCluster("123456789012", "secret", 7000);
        cluster.setStatus(DbInstanceStatus.FAILED);
        cluster.setEndpoint(null);
        cluster.setReaderEndpoint(null);
        cluster.setProxyPort(0);
        cluster.setRequestedPort(3306);
        clusters.put("cluster1", cluster);
        RdsContainerManager manager = mock(RdsContainerManager.class);
        when(manager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("recovered-container", "arn", "legacy", "127.0.0.1", 15432));
        RdsService service = newService(manager, mock(RdsProxyManager.class), instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        assertEquals(5432, service.ensureInstanceBackend("legacy", "us-east-1").getEndpoint().port());
        assertEquals(3306, service.ensureClusterBackend("cluster1", "us-east-1").getEndpoint().port());
    }

    @Test
    void failedStartupBackendRetriesOnItsRetainedEndpoint() {
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        instances.put("broken", persistedInstance("broken", "123456789012", "secret", 7000));
        RdsContainerManager manager = mock(RdsContainerManager.class);
        RdsProxyManager proxies = mock(RdsProxyManager.class);
        RdsContainerHandle recovered = new RdsContainerHandle("recovered-container",
                "arn:aws:rds:us-east-1:123456789012:db:broken", "broken", "127.0.0.1", 15432);
        when(manager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("temporary Docker error"))
                .thenReturn(recovered);
        RdsService service = newService(manager, proxies, instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.restorePersistedRuntime();
        assertEquals(DbInstanceStatus.AVAILABLE, service.getDbInstance("broken").getStatus());
        assertEquals(7000, service.getDbInstance("broken").getEndpoint().port());
        assertEquals(7000, service.getDbInstance("broken").getProxyPort());
        DbInstance retried = service.ensureInstanceBackend("broken", "us-east-1");
        assertEquals(DbInstanceStatus.AVAILABLE, retried.getStatus());
        assertEquals("recovered-container", retried.getContainerId());
        assertNotNull(retried.getEndpoint());
        assertEquals(7000, retried.getProxyPort());
        verify(proxies).startProxy(any(), any(), any(), anyBoolean(), eq(retried.getProxyPort()),
                eq("127.0.0.1"), eq(15432), eq(retried.getEndpoint().address()),
                any(), any(), any(), any(), any());
    }

    @Test
    void retryOfLegacyClusterWithoutAnEndpointRollsBackTheNewPortOnRelayFailure() {
        InMemoryStorage<String, DbCluster> clusters = new InMemoryStorage<>();
        DbCluster cluster = persistedCluster("123456789012", "secret", 7000);
        cluster.setStatus(DbInstanceStatus.FAILED);
        cluster.setEndpoint(null);
        cluster.setReaderEndpoint(null);
        cluster.setProxyPort(0);
        cluster.setContainerHost(null);
        cluster.setContainerPort(0);
        clusters.put("cluster1", cluster);
        RdsContainerManager manager = mock(RdsContainerManager.class);
        RdsProxyManager proxies = mock(RdsProxyManager.class);
        RdsContainerHandle recovered = new RdsContainerHandle("recovered-container",
                cluster.getDbClusterArn(), "cluster1", "127.0.0.1", 15432);
        when(manager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(recovered);
        doThrow(new IllegalStateException("temporary relay error")).doNothing()
                .when(proxies).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        RdsService service = newService(manager, proxies, new InMemoryStorage<>(), clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        assertThrows(IllegalStateException.class, () -> service.ensureClusterBackend("cluster1", "us-east-1"));
        assertEquals(DbInstanceStatus.FAILED, service.getDbCluster("cluster1").getStatus());
        assertNull(service.getDbCluster("cluster1").getEndpoint());
        verify(manager).stop(recovered);
        DbCluster retried = service.ensureClusterBackend("cluster1", "us-east-1");
        assertEquals(DbInstanceStatus.AVAILABLE, retried.getStatus());
        assertEquals(7000, retried.getProxyPort());
        assertEquals(retried.getEndpoint(), retried.getReaderEndpoint());
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void stopAndStartRecoverAnInstanceWithRetainedOrLegacyMissingEndpoint(boolean legacy) {
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbInstance persisted = persistedInstance("broken", "123456789012", "secret", 7000);
        instances.put("broken", persisted);
        RdsContainerManager manager = mock(RdsContainerManager.class);
        RdsProxyManager proxies = mock(RdsProxyManager.class);
        RdsContainerHandle recovered = new RdsContainerHandle("recovered-container",
                persisted.getDbInstanceArn(), "broken", "127.0.0.1", 15432);
        when(manager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("temporary Docker error"))
                .thenReturn(recovered);
        if (legacy) {
            persisted.setEndpoint(null);
            persisted.setProxyPort(0);
            doReturn(recovered).when(manager).tryStart(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        }
        RdsService service = newService(manager, proxies, instances, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        if (legacy) {
            assertNull(service.getDbInstance("broken").getEndpoint());
        } else {
            service.restorePersistedRuntime();
            assertEquals(7000, service.getDbInstance("broken").getEndpoint().port());
        }
        service.stopDbInstance("broken", null);
        assertEquals(DbInstanceStatus.STARTING, service.startDbInstance("broken").getStatus());
        DbInstance started = service.getDbInstance("broken");
        assertEquals(DbInstanceStatus.AVAILABLE, started.getStatus());
        assertNotNull(started.getEndpoint());
        assertEquals(7000, started.getProxyPort());
        verify(proxies).startProxy(any(), any(), any(), anyBoolean(), eq(7000), eq("127.0.0.1"),
                eq(15432), eq(started.getEndpoint().address()), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void clusterControlPlaneRecoveryHandlesRetainedAndLegacyMissingEndpoints(boolean reboot, boolean legacy) {
        InMemoryStorage<String, DbCluster> clusters = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbCluster persisted = persistedCluster("123456789012", "secret", 7000);
        DbInstance member = persistedInstance("member", "123456789012", "secret", 7001);
        member.setDbClusterIdentifier("cluster1");
        persisted.getDbClusterMembers().add("member");
        instances.put("member", member);
        clusters.put("cluster1", persisted);
        RdsContainerManager manager = mock(RdsContainerManager.class);
        RdsProxyManager proxies = mock(RdsProxyManager.class);
        RdsContainerHandle recovered = new RdsContainerHandle("recovered-container",
                persisted.getDbClusterArn(), "cluster1", "127.0.0.1", 15432);
        when(manager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("temporary Docker error"))
                .thenReturn(recovered);
        if (legacy) {
            persisted.setEndpoint(null);
            persisted.setReaderEndpoint(null);
            persisted.setProxyPort(0);
            member.setEndpoint(null);
            member.setProxyPort(0);
            doReturn(recovered).when(manager).tryStart(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        }
        RdsService service = newService(manager, proxies, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        if (legacy) {
            assertNull(service.getDbCluster("cluster1").getEndpoint());
            assertNull(service.getDbInstance("member").getEndpoint());
        } else {
            service.restorePersistedRuntime();
            assertEquals(7000, service.getDbCluster("cluster1").getEndpoint().port());
            assertEquals(7000, service.getDbCluster("cluster1").getReaderEndpoint().port());
            member = service.getDbInstance("member");
            assertEquals(7001, member.getEndpoint().port());
        }
        if (reboot) {
            service.rebootDbCluster("cluster1", "us-east-1");
        } else {
            service.stopDbCluster("cluster1", "us-east-1");
            service.startDbCluster("cluster1", "us-east-1");
        }
        DbCluster started = service.getDbCluster("cluster1");
        assertEquals(DbInstanceStatus.AVAILABLE, started.getStatus());
        assertNotNull(started.getEndpoint());
        assertEquals(7000, started.getEndpoint().port());
        assertEquals(started.getEndpoint(), started.getReaderEndpoint());
        verify(proxies).startProxy(eq("rds-resource:" + started.getDbClusterArn()),
                eq(started.getDbClusterArn()), any(), anyBoolean(), eq(started.getProxyPort()),
                eq("127.0.0.1"), eq(15432), eq(started.getEndpoint().address()),
                any(), any(), any(), any(), any());
        assertEquals(DbInstanceStatus.AVAILABLE, member.getStatus());
        assertNotNull(member.getEndpoint());
        assertEquals(7001, member.getEndpoint().port());
        assertEquals("recovered-container", member.getContainerId());
        verify(proxies).startProxy(eq("rds-resource:" + member.getDbInstanceArn()),
                eq(started.getDbClusterArn()), any(), anyBoolean(), eq(member.getProxyPort()),
                eq("127.0.0.1"), eq(15432), eq(member.getEndpoint().address()),
                any(), any(), any(), any(), any());
    }

    @Test
    void directClusterRetryRestoresAllMissingMemberRelaysAndRetriesFailures() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        DbCluster cluster = rdsService.createDbCluster("retry-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        DbInstance first = rdsService.createDbInstance("first-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false, null, null, "retry-cluster");
        DbInstance second = rdsService.createDbInstance("second-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false, null, null, "retry-cluster");
        DbInstance stopped = rdsService.createDbInstance("stopped-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false, null, null, "retry-cluster");
        stopped.setStatus(DbInstanceStatus.STOPPED);
        first.setEndpoint(null);
        first.setProxyPort(0);
        first.setStatus(DbInstanceStatus.FAILED);
        doThrow(new IllegalStateException("temporary member relay error")).doNothing()
                .when(proxyManager).startProxy(eq("rds-resource:" + first.getDbInstanceArn()),
                        eq(cluster.getDbClusterArn()), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("recovered-container", cluster.getDbClusterArn(),
                        "retry-cluster", "127.0.0.1", 15432));
        assertDoesNotThrow(() -> rdsService.ensureClusterBackend("retry-cluster", "us-east-1"));
        assertNull(first.getContainerHost());
        assertNull(first.getEndpoint());
        assertEquals(DbInstanceStatus.FAILED, first.getStatus());
        assertEquals("recovered-container", second.getContainerId());
        rdsService.ensureClusterBackend("retry-cluster", "us-east-1");
        assertEquals(DbInstanceStatus.AVAILABLE, first.getStatus());
        assertNotNull(first.getEndpoint());
        assertEquals("recovered-container", first.getContainerId());
        assertEquals("recovered-container", second.getContainerId());
        rdsService.ensureClusterBackend("retry-cluster", "us-east-1");
        assertEquals(DbInstanceStatus.STOPPED, stopped.getStatus());
        verify(proxyManager, never()).startProxy(eq("rds-resource:" + stopped.getDbInstanceArn()),
                eq(cluster.getDbClusterArn()), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        verify(proxyManager).startProxy(eq("rds-resource:" + second.getDbInstanceArn()),
                eq(cluster.getDbClusterArn()), any(), anyBoolean(), eq(second.getProxyPort()),
                eq("127.0.0.1"), eq(15432), any(), any(), any(), any(), any(), any());
        verify(containerManager, times(2)).tryStart(eq(cluster.getDbClusterArn()), any(), any(),
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void clusterMemberRelayFailureWarnsOncePerMemberUntilRecovery() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        DbCluster cluster = rdsService.createDbCluster("log-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        DbInstance first = rdsService.createDbInstance("log-first", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false, null, null, "log-cluster");
        DbInstance second = rdsService.createDbInstance("log-second", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false, null, null, "log-cluster");
        IllegalStateException firstFailure = new IllegalStateException("first relay failed");
        IllegalStateException secondFailure = new IllegalStateException("second relay failed");
        IllegalStateException afterRecoveryFailure = new IllegalStateException("relay failed again");
        doThrow(firstFailure).doThrow(firstFailure).doNothing().doThrow(afterRecoveryFailure)
                .when(proxyManager).startProxy(eq("rds-resource:" + first.getDbInstanceArn()),
                        eq(cluster.getDbClusterArn()), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        doThrow(secondFailure).doThrow(secondFailure).doNothing()
                .when(proxyManager).startProxy(eq("rds-resource:" + second.getDbInstanceArn()),
                        eq(cluster.getDbClusterArn()), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("log-container", cluster.getDbClusterArn(),
                        "log-cluster", "127.0.0.1", 15432));

        List<LogRecord> records = LogCapture.capture(RdsService.class, () -> {
            rdsService.ensureClusterBackend("log-cluster", "us-east-1");
            rdsService.ensureClusterBackend("log-cluster", "us-east-1");
            rdsService.ensureClusterBackend("log-cluster", "us-east-1");
            assertEquals(DbInstanceStatus.AVAILABLE, first.getStatus());
            assertEquals(DbInstanceStatus.AVAILABLE, second.getStatus());
            first.setContainerHost(null);
            first.setContainerPort(0);
            rdsService.ensureClusterBackend("log-cluster", "us-east-1");
        });
        List<LogRecord> failures = records.stream()
                .filter(record -> record.getMessage().contains("Failed to restore RDS cluster member"))
                .toList();
        assertEquals(List.of("WARN", "WARN", "DEBUG", "DEBUG", "WARN"),
                failures.stream().map(record -> record.getLevel().getName()).toList());
        assertEquals(List.of(firstFailure, secondFailure, firstFailure, secondFailure,
                        afterRecoveryFailure), failures.stream().map(LogRecord::getThrown).toList());
    }

    @Test
    void clusterMemberRestartWithoutBackendKeepsRelayWarningUntilRecovery() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(null);
        DbCluster cluster = rdsService.createDbCluster("restart-log-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        DbInstance member = rdsService.createDbInstance("restart-log-member", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false, null, null,
                "restart-log-cluster");
        IllegalStateException firstFailure = new IllegalStateException("first relay failed");
        IllegalStateException ongoingFailure = new IllegalStateException("relay still failed after restart");
        IllegalStateException afterRecoveryFailure = new IllegalStateException("relay failed after recovery");
        doThrow(firstFailure).doThrow(ongoingFailure).doNothing().doThrow(afterRecoveryFailure)
                .when(proxyManager).startProxy(eq("rds-resource:" + member.getDbInstanceArn()),
                        eq(cluster.getDbClusterArn()), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        RdsContainerHandle handle = new RdsContainerHandle("restart-log-container",
                cluster.getDbClusterArn(), "restart-log-cluster", "127.0.0.1", 15432);
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(handle, null, handle);

        List<LogRecord> records = LogCapture.capture(RdsService.class, () -> {
            rdsService.ensureClusterBackend("restart-log-cluster", "us-east-1");
            assertEquals(DbInstanceStatus.FAILED, member.getStatus());
            rdsService.rebootDbCluster("restart-log-cluster", "us-east-1");
            assertEquals(DbInstanceStatus.AVAILABLE, member.getStatus());
            assertNull(member.getContainerHost());
            rdsService.ensureClusterBackend("restart-log-cluster", "us-east-1");
            assertEquals(DbInstanceStatus.FAILED, member.getStatus());
            rdsService.ensureClusterBackend("restart-log-cluster", "us-east-1");
            assertEquals(DbInstanceStatus.AVAILABLE, member.getStatus());
            member.setContainerHost(null);
            member.setContainerPort(0);
            rdsService.ensureClusterBackend("restart-log-cluster", "us-east-1");
        });
        List<LogRecord> failures = records.stream()
                .filter(record -> record.getMessage().contains("Failed to restore RDS cluster member"))
                .toList();
        assertEquals(List.of("WARN", "DEBUG", "WARN"),
                failures.stream().map(record -> record.getLevel().getName()).toList());
        assertEquals(List.of(firstFailure, ongoingFailure, afterRecoveryFailure),
                failures.stream().map(LogRecord::getThrown).toList());
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void clusterControlPlaneReportsMemberFailureAfterTryingTheRemainingMembers(boolean reboot) {
        DbCluster cluster = rdsService.createDbCluster("control-cluster", "aurora-postgresql", "16.3",
                "admin", "password", "dbname", false, null);
        DbInstance first = rdsService.createDbInstance("control-first", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false, null, null, "control-cluster");
        DbInstance second = rdsService.createDbInstance("control-second", "aurora-postgresql", "16.3",
                null, null, "dbname", "db.serverless", 0, false, null, null, "control-cluster");
        doThrow(new IllegalStateException("temporary member relay error")).doNothing()
                .when(proxyManager).startProxy(eq("rds-resource:" + first.getDbInstanceArn()),
                        eq(cluster.getDbClusterArn()), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        if (reboot) {
            assertThrows(IllegalStateException.class,
                    () -> rdsService.rebootDbCluster("control-cluster", "us-east-1"));
        } else {
            rdsService.stopDbCluster("control-cluster", "us-east-1");
            assertThrows(IllegalStateException.class,
                    () -> rdsService.startDbCluster("control-cluster", "us-east-1"));
        }
        assertEquals(DbInstanceStatus.FAILED, first.getStatus());
        assertNull(first.getContainerHost());
        assertEquals(DbInstanceStatus.AVAILABLE, second.getStatus());
        assertNotNull(second.getContainerHost());
        assertEquals(DbInstanceStatus.AVAILABLE, cluster.getStatus(), "the cluster relay itself is ready");
        rdsService.ensureClusterBackend("control-cluster", "us-east-1");
        assertEquals(DbInstanceStatus.AVAILABLE, first.getStatus());
        verify(proxyManager, times(2)).startProxy(eq("rds-resource:" + second.getDbInstanceArn()),
                eq(cluster.getDbClusterArn()), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
        verify(containerManager, times(2)).tryStart(eq(cluster.getDbClusterArn()), any(), any(),
                any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void failedClusterRestoreClearsRuntimeStateAndKeepsItsEndpointPort() {
        InMemoryStorage<String, DbCluster> clusters = new InMemoryStorage<>();
        clusters.put("cluster1", persistedCluster("123456789012", "secret", 7000));
        RdsContainerManager restoredContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager restoredProxyManager = mock(RdsProxyManager.class);
        String runtimeId = "arn:aws:rds:us-east-1:123456789012:cluster:cluster1";
        RdsContainerHandle restoredHandle = new RdsContainerHandle(
                "restored-container", runtimeId, "cluster1", "127.0.0.1", 15432);
        RdsContainerHandle replacementHandle = new RdsContainerHandle(
                "replacement-container", "arn:aws:rds:us-east-1:123456789012:cluster:replacement",
                "replacement", "127.0.0.1", 15433);
        when(restoredContainerManager.tryStart(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(restoredHandle, replacementHandle);
        Mockito.doThrow(new IllegalStateException("relay failed"))
                .doNothing()
                .when(restoredProxyManager).startProxy(
                        any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                        any(), any(), any(), any(), any(), any());
        Mockito.doThrow(new IllegalStateException("restore container cleanup failed"))
                .doThrow(new IllegalStateException("delete container cleanup failed"))
                .doNothing()
                .when(restoredContainerManager).stop(ArgumentMatchers.argThat(
                        handle -> runtimeId.equals(handle.getRuntimeId())));
        RdsService restoredService = newService(
                restoredContainerManager, restoredProxyManager, new InMemoryStorage<>(),
                clusters, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>());

        restoredService.restorePersistedRuntime();

        DbCluster failed = restoredService.getDbCluster("cluster1");
        assertEquals(DbInstanceStatus.AVAILABLE, failed.getStatus());
        assertEquals(7000, failed.getEndpoint().port());
        assertEquals(7000, failed.getReaderEndpoint().port());
        assertEquals("restored-container", failed.getContainerId());
        assertNull(failed.getContainerHost());
        assertEquals(0, failed.getContainerPort());
        assertEquals(7000, failed.getProxyPort());

        assertThrows(IllegalStateException.class, () ->
                restoredService.deleteDbCluster("cluster1"));
        assertEquals(DbInstanceStatus.DELETING,
                restoredService.getDbCluster("cluster1").getStatus());
        verify(restoredContainerManager, never()).removeVolume(any(), any(), any());

        assertDoesNotThrow(() -> restoredService.deleteDbCluster("cluster1"));
        assertThrows(AwsException.class, () -> restoredService.getDbCluster("cluster1"));
        verify(restoredContainerManager, times(3)).stop(
                ArgumentMatchers.argThat(
                        handle -> runtimeId.equals(handle.getRuntimeId())));
        verify(restoredContainerManager).removeVolume(any(), any(), any());

        DbCluster replacement = restoredService.createDbCluster(
                "replacement", "aurora-postgresql", "16.3", "admin", "secret",
                "app", false, null);
        assertEquals(7000, replacement.getEndpoint().port());
    }

    @Test
    void createDbProxyPopulatesEndpointArnAndDefaultPort() {
        DbProxy proxy = rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of("sg-a"), PROXY_AUTH, Map.of());

        assertEquals("app-proxy", proxy.getDbProxyName());
        assertEquals("available", proxy.getStatus());
        assertEquals(5432, proxy.getProxyPort());   // POSTGRESQL default listener port
        assertNotNull(proxy.getDbProxyResourceId());
        assertTrue(proxy.getDbProxyResourceId().startsWith("prx-"));
        assertEquals("arn:aws:rds:us-east-1:123456789012:db-proxy:" + proxy.getDbProxyResourceId(),
                proxy.getDbProxyArn());
        assertEquals("vpc-default", proxy.getVpcId());
        assertEquals(1, rdsService.listDbProxies("app-proxy").size());
        DbProxyTargetGroup targetGroup = rdsService.describeDbProxyTargetGroups("app-proxy").iterator().next();
        assertEquals("default", targetGroup.getTargetGroupName());
        assertTrue(targetGroup.getTargets().isEmpty());
        assertTrue(targetGroup.getTargetGroupArn().contains(":target-group:prx-tg-"));
    }

    @Test
    void proxyAndItsTargetGroupSurviveRestartThroughJsonStorage(@TempDir Path tempDir) {
        Path proxyFile = tempDir.resolve("rds-proxies.json");
        Path targetGroupFile = tempDir.resolve("rds-proxy-target-groups.json");
        TypeReference<Map<String, DbProxy>> proxyType = new TypeReference<>() {};
        TypeReference<Map<String, DbProxyTargetGroup>> targetGroupType = new TypeReference<>() {};
        RdsService first = proxyStoreService(regionResolver, config,
                new PersistentStorage<>(proxyFile, proxyType),
                new PersistentStorage<>(targetGroupFile, targetGroupType),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        DbProxy proxy = first.createDbProxy("restart-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxyTargetGroup targetGroup = first.configureDbProxyTargetGroup("restart-proxy", "default",
                70, 30, 45, "SET search_path TO app", List.of("EXCLUDE_VARIABLE_SETS"), "us-east-1");

        PersistentStorage<String, DbProxy> reloadedProxies = new PersistentStorage<>(proxyFile, proxyType);
        reloadedProxies.load();
        PersistentStorage<String, DbProxyTargetGroup> reloadedTargetGroups =
                new PersistentStorage<>(targetGroupFile, targetGroupType);
        reloadedTargetGroups.load();
        assertEquals("restart-proxy",
                reloadedTargetGroups.get("us-east-1::restart-proxy").orElseThrow().getDbProxyName());
        RdsService restarted = proxyStoreService(regionResolver, config, reloadedProxies, reloadedTargetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());
        restarted.restorePersistedRuntime();

        DbProxy restoredProxy = restarted.getDbProxy("restart-proxy");
        assertEquals(proxy.getDbProxyArn(), restoredProxy.getDbProxyArn());
        assertEquals(proxy.getProxyPort(), restoredProxy.getProxyPort());
        DbProxyTargetGroup restoredGroup =
                restarted.describeDbProxyTargetGroups("restart-proxy").iterator().next();
        assertEquals("restart-proxy", restoredGroup.getDbProxyName());
        assertEquals(targetGroup.getTargetGroupArn(), restoredGroup.getTargetGroupArn());
        assertEquals(70, restoredGroup.getMaxConnectionsPercent());
        assertEquals(30, restoredGroup.getMaxIdleConnectionsPercent());
        assertEquals(45, restoredGroup.getConnectionBorrowTimeout());
        assertEquals("SET search_path TO app", restoredGroup.getInitQuery());
        assertEquals(List.of("EXCLUDE_VARIABLE_SETS"), restoredGroup.getSessionPinningFilters());
    }

    @Test
    void createDbProxyRejectsDuplicate() {
        rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of()));

        assertEquals("DBProxyAlreadyExistsFault", exception.getErrorCode());
    }

    @Test
    void createDbProxyReservesDistinctInternalListenerPorts() {
        // Listener ports must never collide even though externally routing multiple same-engine
        // proxy hostnames remains a separate concern.
        DbProxy first = rdsService.createDbProxy("proxy-a", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxy second = rdsService.createDbProxy("proxy-b", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());

        assertEquals(5432, first.getProxyPort());   // first proxy keeps the clean engine default
        assertNotEquals(first.getProxyPort(), second.getProxyPort());
    }

    @Test
    void registerDbProxyTargetsCreatesDefaultTargetGroupForCluster() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null);
        rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());

        DbProxyTargetGroup tg = rdsService.registerDbProxyTargets("app-proxy", null,
                List.of("cluster1"), List.of(), 90, 40);

        assertEquals("app-proxy", tg.getDbProxyName());
        assertEquals("default", tg.getTargetGroupName());   // blank TargetGroupName defaults to "default"
        assertEquals(90, tg.getMaxConnectionsPercent());
        assertEquals(40, tg.getMaxIdleConnectionsPercent());
        assertEquals(1, tg.getTargets().size());
        DbProxyTarget target = tg.getTargets().get(0);
        assertEquals("TRACKED_CLUSTER", target.getType());
        assertEquals("cluster1", target.getRdsResourceId());
        // The registered target group and target are read back through the describe APIs.
        assertEquals(1, rdsService.describeDbProxyTargetGroups("app-proxy").size());
        assertEquals(1, rdsService.describeDbProxyTargets("app-proxy", "default").size());
    }

    @Test
    void createDbProxyValidatesRequiredInputsAndTimeout() {
        AwsException missingName = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy(null, "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidParameterValue", missingName.getErrorCode());

        AwsException invalidEngine = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "ORACLE", true, false, PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidParameterValue", invalidEngine.getErrorCode());

        AwsException missingRole = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, null,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidParameterValue", missingRole.getErrorCode());

        AwsException missingSubnets = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        List.of(), List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidParameterValue", missingSubnets.getErrorCode());

        AwsException oneSubnet = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        List.of("subnet-a"), List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidParameterValue", oneSubnet.getErrorCode());
        assertEquals(400, oneSubnet.getHttpStatus());
        assertTrue(oneSubnet.getMessage().contains("at least two distinct subnet IDs"));
        assertTrue(rdsService.listDbProxies(null).isEmpty());

        AwsException duplicateSubnets = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        List.of("subnet-a", "subnet-a"), List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidParameterValue", duplicateSubnets.getErrorCode());

        AwsException invalidTimeout = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, 0, false, Map.of(), "us-east-1"));
        assertEquals("InvalidParameterValue", invalidTimeout.getErrorCode());

        AwsException missingSubnet = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        List.of("subnet-missing-a", "subnet-missing-b"),
                        List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidSubnet", missingSubnet.getErrorCode());

        when(ec2Service.describeSubnets(eq("us-east-1"),
                eq(List.of("subnet-same-az-a", "subnet-same-az-b")), any()))
                .thenReturn(List.of(
                        subnet("subnet-same-az-a", "vpc-a", "us-east-1a"),
                        subnet("subnet-same-az-b", "vpc-a", "us-east-1a")));
        AwsException sameAvailabilityZone = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        List.of("subnet-same-az-a", "subnet-same-az-b"),
                        List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidSubnet", sameAvailabilityZone.getErrorCode());

        when(ec2Service.describeSubnets(eq("us-east-1"),
                eq(List.of("subnet-vpc-a", "subnet-vpc-b")), any()))
                .thenReturn(List.of(
                        subnet("subnet-vpc-a", "vpc-a", "us-east-1a"),
                        subnet("subnet-vpc-b", "vpc-b", "us-east-1b")));
        AwsException mixedVpc = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        List.of("subnet-vpc-a", "subnet-vpc-b"),
                        List.of(), PROXY_AUTH, Map.of()));
        assertEquals("InvalidSubnet", mixedVpc.getErrorCode());
    }

    @Test
    void createDbProxyRejectsIpv6NetworkTypeWhenVpcHasNoIpv6CidrBlock() {
        // PROXY_SUBNET_IDS resolves to vpc-default, which the default ec2Service stub gives no
        // IPv6 CIDR block association, matching real AWS's IPv4-only VPC rejection.
        AwsException endpointRejected = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("ipv4-only-proxy", "POSTGRESQL", true, false, "NONE",
                        PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH,
                        1800, false, Map.of(), "us-east-1", "DUAL", null));
        assertEquals("InvalidParameterValue", endpointRejected.getErrorCode());
        assertTrue(endpointRejected.getMessage().contains("IPv6 CIDR block"));

        AwsException targetRejected = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("ipv4-only-proxy", "POSTGRESQL", true, false, "NONE",
                        PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH,
                        1800, false, Map.of(), "us-east-1", null, "IPV6"));
        assertEquals("InvalidParameterValue", targetRejected.getErrorCode());
        assertTrue(rdsService.listDbProxies(null).isEmpty());
    }

    @Test
    void createDbProxyReportsItsOwnIpv6ErrorWhenVpcLookupReturnsEmpty() {
        when(ec2Service.describeVpcs(eq("us-east-1"), eq(List.of("vpc-default")), eq(Map.of())))
                .thenReturn(List.of());

        AwsException rejected = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("missing-vpc-proxy", "POSTGRESQL", true, false, "NONE",
                        PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH,
                        1800, false, Map.of(), "us-east-1", "DUAL", null));

        assertEquals("InvalidParameterValue", rejected.getErrorCode());
        assertTrue(rejected.getMessage().contains("IPv6 CIDR block"));
        assertTrue(rdsService.listDbProxies(null).isEmpty());
    }

    @Test
    void createDbProxyAcceptsIpv6NetworkTypeWhenVpcHasIpv6CidrBlock() {
        List<String> dualStackSubnetIds = List.of("subnet-dualstack-a", "subnet-dualstack-b");
        Subnet subnetA = subnet("subnet-dualstack-a", "vpc-dualstack", "us-east-1a");
        subnetA.getIpv6CidrBlockAssociationSet().add(
                new VpcIpv6CidrBlockAssociation("subnet-cidr-assoc-a", "2600:1f18:1::/64", null));
        Subnet subnetB = subnet("subnet-dualstack-b", "vpc-dualstack", "us-east-1b");
        subnetB.getIpv6CidrBlockAssociationSet().add(
                new VpcIpv6CidrBlockAssociation("subnet-cidr-assoc-b", "2600:1f18:2::/64", null));
        when(ec2Service.describeSubnets(eq("us-east-1"), eq(dualStackSubnetIds), eq(Map.of())))
                .thenReturn(List.of(subnetA, subnetB));
        Vpc dualStackVpc = new Vpc();
        dualStackVpc.setVpcId("vpc-dualstack");
        dualStackVpc.getIpv6CidrBlockAssociationSet().add(
                new VpcIpv6CidrBlockAssociation("vpc-cidr-assoc-test", "2600:1f18::/56", "us-east-1"));
        when(ec2Service.describeVpcs(eq("us-east-1"), eq(List.of("vpc-dualstack")), eq(Map.of())))
                .thenReturn(List.of(dualStackVpc));

        DbProxy proxy = rdsService.createDbProxy("dualstack-proxy", "POSTGRESQL", true, false, "NONE",
                PROXY_ROLE_ARN, dualStackSubnetIds, List.of(), PROXY_AUTH,
                1800, false, Map.of(), "us-east-1", "DUAL", "IPV6");

        assertEquals("DUAL", proxy.getEndpointNetworkType());
        assertEquals("IPV6", proxy.getTargetConnectionNetworkType());
    }

    @Test
    void createDbProxyRejectsIpv6NetworkTypeWhenSubnetsHaveNoIpv6CidrBlock() {
        List<String> mixedSubnetIds = List.of("subnet-mixed-a", "subnet-mixed-b");
        when(ec2Service.describeSubnets(eq("us-east-1"), eq(mixedSubnetIds), eq(Map.of())))
                .thenReturn(List.of(
                        subnet("subnet-mixed-a", "vpc-mixed", "us-east-1a"),
                        subnet("subnet-mixed-b", "vpc-mixed", "us-east-1b")));
        Vpc dualStackVpc = new Vpc();
        dualStackVpc.setVpcId("vpc-mixed");
        dualStackVpc.getIpv6CidrBlockAssociationSet().add(
                new VpcIpv6CidrBlockAssociation("vpc-cidr-assoc-mixed", "2600:1f18::/56", "us-east-1"));
        when(ec2Service.describeVpcs(eq("us-east-1"), eq(List.of("vpc-mixed")), eq(Map.of())))
                .thenReturn(List.of(dualStackVpc));

        AwsException rejected = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy("mixed-proxy", "POSTGRESQL", true, false, "NONE",
                        PROXY_ROLE_ARN, mixedSubnetIds, List.of(), PROXY_AUTH,
                        1800, false, Map.of(), "us-east-1", "DUAL", null));
        assertEquals("InvalidParameterValue", rejected.getErrorCode());
        assertTrue(rejected.getMessage().contains("VpcSubnetIds"));
        assertTrue(rdsService.listDbProxies(null).isEmpty());
    }

    private DbProxy createSqlServerProxy(String iamAuth) {
        return rdsService.createDbProxy(
                "mssql-proxy", "SQLSERVER", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), List.of(new DbProxyAuth(
                        "SECRETS", PROXY_AUTH.getFirst().getSecretArn(), iamAuth, null, null)),
                1800, false, Map.of(), "us-east-1");
    }

    private void createSqlServerInstanceInMockMode() {
        when(config.services().rds().mock()).thenReturn(true);
        DbInstance instance = rdsService.createDbInstance(
                "mssql-db", "sqlserver-se", "15.00", "sa", "Password123!", null,
                "db.t3.micro", 20, false, null, null, null, null, false);
        instance.setContainerHost("localhost");   // a real-mode relay needs a backend address
        instance.setContainerPort(1433);
    }

    @Test
    void sqlServerProxyRegistersSqlServerInstanceTargetInMockMode() {
        createSqlServerInstanceInMockMode();
        createSqlServerProxy("REQUIRED");

        DbProxyTargetGroup tg = rdsService.registerDbProxyTargets("mssql-proxy", null,
                List.of(), List.of("mssql-db"), 0, 0);

        assertEquals("mssql-db", tg.getTargets().getFirst().getRdsResourceId());
    }

    @Test
    void sqlServerProxyRejectsNonSqlServerInstanceTarget() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbInstance("pg-db", "postgres", "13", "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false);
        createSqlServerProxy("DISABLED");

        AwsException e = assertThrows(AwsException.class, () ->
                rdsService.registerDbProxyTargets("mssql-proxy", null,
                        List.of(), List.of("pg-db"), 0, 0));

        assertEquals("InvalidParameterValue", e.getErrorCode());
    }

    @Test
    void sqlServerProxyRejectsSqlServerClusterTarget() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("mssql-cluster", "sqlserver-se", "15.00",
                "sa", "Password123!", null, false, null);
        createSqlServerProxy("DISABLED");

        AwsException e = assertThrows(AwsException.class, () ->
                rdsService.registerDbProxyTargets("mssql-proxy", null,
                        List.of("mssql-cluster"), List.of(), 0, 0));

        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals("Target engine SQLSERVER is incompatible with proxy engine family SQLSERVER.",
                e.getMessage());
        assertTrue(rdsService.describeDbProxyTargets("mssql-proxy", "default", "us-east-1").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"REQUIRED", "ENABLED"})
    void realModeSqlServerProxyWithIamAuthRefusesTargetRegistration(String iamAuth) {
        createSqlServerInstanceInMockMode();
        createSqlServerProxy(iamAuth);
        when(config.services().rds().mock()).thenReturn(false);

        AwsException e = assertThrows(AwsException.class, () ->
                rdsService.registerDbProxyTargets("mssql-proxy", null,
                        List.of(), List.of("mssql-db"), 0, 0));

        assertEquals("InvalidDBProxyStateFault", e.getErrorCode());
        assertTrue(rdsService.describeDbProxyTargets("mssql-proxy", "default", "us-east-1").isEmpty());
    }

    @Test
    void realModeSqlServerProxyWithoutIamAuthRegistersTarget() {
        createSqlServerInstanceInMockMode();
        createSqlServerProxy("DISABLED");
        when(config.services().rds().mock()).thenReturn(false);

        DbProxyTargetGroup tg = rdsService.registerDbProxyTargets("mssql-proxy", null,
                List.of(), List.of("mssql-db"), 0, 0);

        assertEquals(1, tg.getTargets().size());
    }

    @Test
    void realModeModifyTurningIamOnWithSqlServerTargetIsRefused() {
        createSqlServerInstanceInMockMode();
        createSqlServerProxy("DISABLED");
        when(config.services().rds().mock()).thenReturn(false);
        rdsService.registerDbProxyTargets("mssql-proxy", null, List.of(), List.of("mssql-db"), 0, 0);
        DbProxyAuth required = new DbProxyAuth(
                "SECRETS", PROXY_AUTH.getFirst().getSecretArn(), "REQUIRED", null, null);

        AwsException e = assertThrows(AwsException.class, () ->
                rdsService.modifyDbProxy("mssql-proxy", null, List.of(required),
                        null, null, null, null, null, null, "us-east-1"));

        assertEquals("InvalidDBProxyStateFault", e.getErrorCode());
        assertFalse(rdsService.getDbProxy("mssql-proxy", "us-east-1").isIamAuth());
        verify(proxyManager, never()).stopProxy(any());
    }

    @Test
    void createDbProxyValidatesAndPersistsDefaultAuthScheme() {
        DbProxy iamProxy = rdsService.createDbProxy(
                "iam-proxy", "POSTGRESQL", true, true, "IAM_AUTH", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), List.of(), 1800, false, Map.of(), "us-east-1");

        assertEquals("IAM_AUTH", iamProxy.getDefaultAuthScheme());
        assertTrue(iamProxy.isIamAuth());
        assertTrue(iamProxy.getAuth().isEmpty());
        assertNotNull(iamProxy.getUpdatedAt());

        AwsException missingAuth = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy(
                        "none-proxy", "POSTGRESQL", true, false, "NONE", PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), List.of(), 1800, false, Map.of(), "us-east-1"));
        assertEquals("InvalidParameterValue", missingAuth.getErrorCode());

        AwsException invalidScheme = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy(
                        "bad-proxy", "POSTGRESQL", true, false, "PASSWORD", PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, 1800, false, Map.of(), "us-east-1"));
        assertEquals("InvalidParameterValue", invalidScheme.getErrorCode());

        AwsException sqlServerIamAuth = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy(
                        "sqlserver-proxy", "SQLSERVER", true, true, "IAM_AUTH", PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), List.of(), 1800, false, Map.of(), "us-east-1"));
        assertEquals("InvalidParameterValue", sqlServerIamAuth.getErrorCode());

        AwsException blankScheme = assertThrows(AwsException.class, () ->
                rdsService.createDbProxy(
                        "blank-proxy", "POSTGRESQL", true, false, "", PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, 1800, false,
                        Map.of(), "us-east-1"));
        assertEquals("InvalidParameterValue", blankScheme.getErrorCode());
    }

    @Test
    void createAndModifyDbProxyValidateUserAuthConfig() {
        List<DbProxyAuth> invalidEntries = List.of(
                new DbProxyAuth("PASSWORD", PROXY_AUTH.getFirst().getSecretArn(),
                        "DISABLED", null, null),
                new DbProxyAuth("SECRETS", PROXY_AUTH.getFirst().getSecretArn(),
                        "OPTIONAL", null, null),
                new DbProxyAuth("SECRETS", PROXY_AUTH.getFirst().getSecretArn(),
                        "ENABLED", null, null),
                new DbProxyAuth("SECRETS", PROXY_AUTH.getFirst().getSecretArn(),
                        "DISABLED", "KERBEROS", null),
                new DbProxyAuth("SECRETS", PROXY_AUTH.getFirst().getSecretArn(),
                        "DISABLED", null, ""),
                new DbProxyAuth("SECRETS", "too-short", "DISABLED", null, null),
                proxyAuthWithUserName(""),
                proxyAuthWithUserName("u".repeat(129)));

        for (DbProxyAuth invalidEntry : invalidEntries) {
            AwsException exception = assertThrows(AwsException.class, () ->
                    rdsService.createDbProxy(
                            "invalid-auth-proxy", "POSTGRESQL", true, false, "NONE",
                            PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), List.of(invalidEntry),
                            1800, false, Map.of(), "us-east-1"));
            assertEquals("InvalidParameterValue", exception.getErrorCode());
        }

        DbProxyAuth longDescription = new DbProxyAuth(
                "SECRETS", PROXY_AUTH.getFirst().getSecretArn(), "DISABLED", null,
                "d".repeat(1_001));
        assertThrows(AwsException.class, () -> rdsService.createDbProxy(
                "long-description-proxy", "POSTGRESQL", true, false, "NONE",
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), List.of(longDescription),
                1800, false, Map.of(), "us-east-1"));

        List<DbProxyAuth> tooManyEntries = Collections.nCopies(201, PROXY_AUTH.getFirst());
        assertThrows(AwsException.class, () -> rdsService.createDbProxy(
                "too-many-auth-proxy", "POSTGRESQL", true, false, "NONE",
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), tooManyEntries,
                1800, false, Map.of(), "us-east-1"));

        DbProxyAuth sqlServerAuth = new DbProxyAuth(
                "SECRETS", PROXY_AUTH.getFirst().getSecretArn(), "ENABLED",
                "SQL_SERVER_AUTHENTICATION", "SQL Server credentials");
        DbProxy sqlServerProxy = rdsService.createDbProxy(
                "sqlserver-proxy", "SQLSERVER", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), List.of(sqlServerAuth),
                1800, false, Map.of(), "us-east-1");
        assertEquals("ENABLED", sqlServerProxy.getAuth().getFirst().getIamAuth());
        assertTrue(sqlServerProxy.isIamAuth());

        DbProxyAuth sqlServerAuthDisabled = new DbProxyAuth(
                "SECRETS", PROXY_AUTH.getFirst().getSecretArn(), "DISABLED",
                "SQL_SERVER_AUTHENTICATION", "SQL Server credentials");
        DbProxy sqlServerToModify = rdsService.createDbProxy(
                "sqlserver-modify-proxy", "SQLSERVER", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), List.of(sqlServerAuthDisabled),
                1800, false, Map.of(), "us-east-1");
        assertFalse(sqlServerToModify.isIamAuth());
        DbProxy sqlServerModified = rdsService.modifyDbProxy(
                "sqlserver-modify-proxy", null, List.of(sqlServerAuth),
                null, null, null, null, null, null, "us-east-1");
        assertTrue(sqlServerModified.isIamAuth());

        DbProxy created = rdsService.createDbProxy(
                "modify-auth-proxy", "POSTGRESQL", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH,
                1800, false, Map.of(), "us-east-1");
        AwsException invalidModify = assertThrows(AwsException.class, () ->
                rdsService.modifyDbProxy(
                        created.getDbProxyName(), null, List.of(invalidEntries.getFirst()),
                        null, null, null, null, null, null, "us-east-1"));
        assertEquals("InvalidParameterValue", invalidModify.getErrorCode());
        assertEquals("SECRETS", rdsService.getDbProxy(
                created.getDbProxyName(), "us-east-1").getAuth().getFirst().getAuthScheme());
    }

    @Test
    void modifyDbProxyIsCopyOnWriteAndPreservesIdentity() {
        DbProxy created = rdsService.createDbProxy(
                "app-proxy", "POSTGRESQL", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of("sg-old"), PROXY_AUTH,
                1800, false, Map.of("owner", "old"), "us-east-1");
        Instant originalUpdatedAt = created.getUpdatedAt();

        DbProxy modified = rdsService.modifyDbProxy(
                "app-proxy", "NONE", PROXY_AUTH, false, 900, true,
                PROXY_ROLE_ARN, List.of("sg-new"), Map.of("owner", "new"), "us-east-1");

        assertEquals(created.getDbProxyArn(), modified.getDbProxyArn());
        assertEquals(created.getDbProxyResourceId(), modified.getDbProxyResourceId());
        assertEquals(created.getEndpoint(), modified.getEndpoint());
        assertEquals(created.getProxyPort(), modified.getProxyPort());
        assertEquals(created.getCreatedAt(), modified.getCreatedAt());
        assertFalse(modified.isRequireTls());
        assertEquals(900, modified.getIdleClientTimeout());
        assertTrue(modified.isDebugLogging());
        assertEquals(List.of("sg-new"), modified.getVpcSecurityGroupIds());
        assertEquals(Map.of("owner", "new"), modified.getTags());
        assertFalse(modified.getUpdatedAt().isBefore(originalUpdatedAt));

        Instant modifiedAt = modified.getUpdatedAt();
        DbProxy unchanged = rdsService.modifyDbProxy(
                "app-proxy", "NONE", PROXY_AUTH, false, 900, true,
                PROXY_ROLE_ARN, List.of("sg-new"), Map.of("owner", "new"), "us-east-1");
        assertSame(modified, unchanged);
        assertEquals(modifiedAt, unchanged.getUpdatedAt());
    }

    @Test
    void createDbProxyPreservesOriginalFailureWhenProxyCleanupFails() {
        InMemoryStorage<String, DbProxy> proxies = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = spy(new InMemoryStorage<>());
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());
        String proxyKey = "us-east-1::first-proxy";
        IllegalStateException persistenceFailure =
                new IllegalStateException("simulated target-group persistence failure");
        IllegalStateException cleanupFailure =
                new IllegalStateException("simulated proxy cleanup failure");
        doThrow(persistenceFailure).when(targetGroups).put(eq(proxyKey), any());
        doThrow(cleanupFailure).doCallRealMethod().when(proxies).delete(proxyKey);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.createDbProxy(
                        "first-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of()));

        assertSame(persistenceFailure, thrown);
        assertTrue(List.of(thrown.getSuppressed()).contains(cleanupFailure));
        verify(targetGroups).delete(proxyKey);
        DbProxy first = proxies.get(proxyKey).orElseThrow();
        DbProxy second = service.createDbProxy(
                "second-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertNotEquals(first.getProxyPort(), second.getProxyPort());

        service.deleteDbProxy("first-proxy", "us-east-1");
        DbProxy third = service.createDbProxy(
                "third-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertEquals(first.getProxyPort(), third.getProxyPort());
    }

    @Test
    void createDbProxyContinuesCleanupWhenTargetGroupCleanupFails() {
        InMemoryStorage<String, DbProxy> proxies = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = spy(new InMemoryStorage<>());
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());
        String proxyKey = "us-east-1::first-proxy";
        IllegalStateException persistenceFailure =
                new IllegalStateException("simulated post-mutation persistence failure");
        IllegalStateException cleanupFailure =
                new IllegalStateException("simulated post-mutation cleanup failure");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw persistenceFailure;
        }).doCallRealMethod().when(targetGroups).put(eq(proxyKey), any());
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw cleanupFailure;
        }).doCallRealMethod().when(targetGroups).delete(proxyKey);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.createDbProxy(
                        "first-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of()));

        assertSame(persistenceFailure, thrown);
        assertTrue(List.of(thrown.getSuppressed()).contains(cleanupFailure));
        assertTrue(proxies.get(proxyKey).isEmpty());
        assertTrue(targetGroups.get(proxyKey).isEmpty());
        DbProxy replacement = service.createDbProxy(
                "replacement-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertEquals(5432, replacement.getProxyPort());
    }

    @Test
    void createDbProxyRestoresRetryOwnerWhenTargetGroupCleanupFailsBeforeMutation() {
        InMemoryStorage<String, DbProxy> proxies = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = spy(new InMemoryStorage<>());
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());
        String proxyKey = "us-east-1::first-proxy";
        IllegalStateException persistenceFailure =
                new IllegalStateException("simulated post-mutation persistence failure");
        IllegalStateException cleanupFailure =
                new IllegalStateException("simulated pre-mutation cleanup failure");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw persistenceFailure;
        }).doCallRealMethod().when(targetGroups).put(eq(proxyKey), any());
        doThrow(cleanupFailure).doCallRealMethod().when(targetGroups).delete(proxyKey);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.createDbProxy(
                        "first-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of()));

        assertSame(persistenceFailure, thrown);
        assertTrue(List.of(thrown.getSuppressed()).contains(cleanupFailure));
        DbProxy first = proxies.get(proxyKey).orElseThrow();
        assertTrue(targetGroups.get(proxyKey).isPresent());
        DbProxy second = service.createDbProxy(
                "second-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertNotEquals(first.getProxyPort(), second.getProxyPort());

        service.deleteDbProxy("first-proxy", "us-east-1");
        DbProxy third = service.createDbProxy(
                "third-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertEquals(first.getProxyPort(), third.getProxyPort());
    }

    @Test
    void modifyDbProxyPersistenceFailureLeavesStoredStateUntouched() {
        InMemoryStorage<String, DbProxy> proxies = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "abc", 5432);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "abc");
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", targetGroup);
        IllegalStateException persistenceFailure =
                new IllegalStateException("simulated post-mutation persistence failure");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw persistenceFailure;
        }).doCallRealMethod().when(proxies).put(eq("us-east-1::app-proxy"), any());
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.modifyDbProxy(
                "app-proxy", null, null, null, null, true,
                null, null, null, "us-east-1"));

        assertSame(persistenceFailure, thrown);
        assertFalse(proxy.isDebugLogging());
        assertSame(proxy, service.getDbProxy("app-proxy", "us-east-1"));
    }

    @Test
    void modifyDbProxyRestartsOriginalRelayWhenInitialStopPartiallySucceeds() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "relay", 5432);
        proxy.setDefaultAuthScheme("NONE");
        proxy.setIamAuth(false);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "relay");
        targetGroup.setTargets(List.of(new DbProxyTarget(
                "RDS_INSTANCE", "db1",
                "arn:aws:rds:us-east-1:123456789012:db:db1", "localhost", 15432)));
        DbInstance instance = persistedInstance("db1", "123456789012", "secret", 15432);
        instance.setContainerHost("localhost");
        instance.setContainerPort(15432);
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", targetGroup);
        instances.put("db1", instance);
        AtomicBoolean relayRunning = new AtomicBoolean(true);
        IllegalStateException stopFailure =
                new IllegalStateException("simulated post-stop failure");
        doAnswer(invocation -> {
            relayRunning.set(false);
            throw stopFailure;
        }).when(proxyManager).stopProxy("db-proxy:" + proxy.getDbProxyArn());
        ArrayList<Boolean> startedModes = new ArrayList<>();
        doAnswer(invocation -> {
            startedModes.add(invocation.getArgument(3));
            relayRunning.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups, instances, new InMemoryStorage<>());
        DbProxyAuth requiredAuth = new DbProxyAuth(
                "SECRETS", PROXY_AUTH.getFirst().getSecretArn(), "REQUIRED", null, null);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.modifyDbProxy("app-proxy", null, List.of(requiredAuth),
                        null, null, null, null, null, null, "us-east-1"));

        assertSame(stopFailure, thrown);
        assertTrue(relayRunning.get());
        assertEquals(List.of(false), startedModes);
        assertSame(proxy, proxies.get("us-east-1::app-proxy").orElseThrow());
        assertFalse(proxy.isIamAuth());
    }

    @Test
    void modifyDbProxyRestoresDurableStateAndRelayAfterPostMutationFailure() {
        InMemoryStorage<String, DbProxy> proxies = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "relay", 5432);
        proxy.setDefaultAuthScheme("NONE");
        proxy.setIamAuth(false);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "relay");
        targetGroup.setTargets(List.of(new DbProxyTarget(
                "RDS_INSTANCE", "db1",
                "arn:aws:rds:us-east-1:123456789012:db:db1", "localhost", 15432)));
        DbInstance instance = persistedInstance("db1", "123456789012", "secret", 15432);
        instance.setContainerHost("localhost");
        instance.setContainerPort(15432);
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", targetGroup);
        instances.put("db1", instance);
        IllegalStateException persistenceFailure =
                new IllegalStateException("simulated post-mutation persistence failure");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw persistenceFailure;
        }).doCallRealMethod().when(proxies).put(eq("us-east-1::app-proxy"), any());
        AtomicBoolean relayRunning = new AtomicBoolean(true);
        doAnswer(invocation -> {
            relayRunning.set(false);
            return null;
        }).when(proxyManager).stopProxy("db-proxy:" + proxy.getDbProxyArn());
        ArrayList<Boolean> startedModes = new ArrayList<>();
        doAnswer(invocation -> {
            startedModes.add(invocation.getArgument(3));
            relayRunning.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups, instances, new InMemoryStorage<>());
        DbProxyAuth requiredAuth = new DbProxyAuth(
                "SECRETS", PROXY_AUTH.getFirst().getSecretArn(), "REQUIRED", null, null);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.modifyDbProxy("app-proxy", null, List.of(requiredAuth),
                        null, null, null, null, null, null, "us-east-1"));

        assertSame(persistenceFailure, thrown);
        assertTrue(relayRunning.get());
        assertEquals(List.of(true, false), startedModes);
        DbProxy restored = proxies.get("us-east-1::app-proxy").orElseThrow();
        assertSame(proxy, restored);
        assertFalse(restored.isIamAuth());
        assertEquals("DISABLED", restored.getAuth().getFirst().getIamAuth());
    }

    @Test
    void dbProxyIdentityAndTagsAreRegionScoped() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        RdsService service = new RdsService(containerManager, proxyManager, ec2Service,
                regionResolver, config, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                null, null, proxies, targetGroups);

        DbProxy east = service.createDbProxy(
                "shared-proxy", "POSTGRESQL", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, 1800, false,
                Map.of("region", "east"), "us-east-1");
        DbProxy west = service.createDbProxy(
                "shared-proxy", "POSTGRESQL", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, 1800, false,
                Map.of("region", "west"), "us-west-2");

        assertTrue(proxies.get("us-east-1::shared-proxy").isPresent());
        assertTrue(proxies.get("us-west-2::shared-proxy").isPresent());
        assertTrue(targetGroups.get("us-east-1::shared-proxy").isPresent());
        assertTrue(targetGroups.get("us-west-2::shared-proxy").isPresent());
        assertEquals(east.getDbProxyArn(), service.getDbProxy("shared-proxy", "us-east-1").getDbProxyArn());
        assertEquals(west.getDbProxyArn(), service.getDbProxy("shared-proxy", "us-west-2").getDbProxyArn());
        assertEquals(Map.of("region", "east"), service.listTagsForResource(east.getDbProxyArn(), "us-east-1"));
        assertEquals(Map.of("region", "west"), service.listTagsForResource(west.getDbProxyArn(), "us-west-2"));

        AwsException wrongRegion = assertThrows(AwsException.class, () ->
                service.addTagsToResource(west.getDbProxyArn(), Map.of("bad", "tag"), "us-east-1"));
        assertEquals("InvalidParameterValue", wrongRegion.getErrorCode());
        String wrongAccountArn = east.getDbProxyArn().replace("123456789012", "999999999999");
        AwsException wrongAccount = assertThrows(AwsException.class, () ->
                service.addTagsToResource(wrongAccountArn, Map.of("bad", "tag"), "us-east-1"));
        assertEquals("InvalidParameterValue", wrongAccount.getErrorCode());

        service.deleteDbProxy("shared-proxy", "us-west-2");
        assertEquals(east.getDbProxyArn(), service.getDbProxy("shared-proxy", "us-east-1").getDbProxyArn());
        assertThrows(AwsException.class, () -> service.getDbProxy("shared-proxy", "us-west-2"));
    }

    @Test
    void dbProxyTagsRoundTripByArn() {
        DbProxy proxy = rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false,
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of("owner", "platform"));

        assertEquals(Map.of("owner", "platform"), rdsService.listTagsForResource(proxy.getDbProxyArn()));
        rdsService.addTagsToResource(proxy.getDbProxyArn(), Map.of("env", "test"));
        assertEquals(Map.of("owner", "platform", "env", "test"),
                rdsService.listTagsForResource(proxy.getDbProxyArn()));
        rdsService.removeTagsFromResource(proxy.getDbProxyArn(), List.of("owner"));
        assertEquals(Map.of("env", "test"), rdsService.listTagsForResource(proxy.getDbProxyArn()));
    }

    @Test
    void targetGroupConfigurationValidatesBeforeMutatingStoredState() {
        rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false,
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());

        AwsException invalid = assertThrows(AwsException.class, () ->
                rdsService.configureDbProxyTargetGroup("app-proxy", "default", 80, 101));

        assertEquals("InvalidParameterValue", invalid.getErrorCode());
        DbProxyTargetGroup targetGroup =
                rdsService.describeDbProxyTargetGroups("app-proxy").iterator().next();
        assertEquals(100, targetGroup.getMaxConnectionsPercent());
        assertEquals(50, targetGroup.getMaxIdleConnectionsPercent());

        AwsException missingMaxConnections = assertThrows(AwsException.class, () ->
                rdsService.configureDbProxyTargetGroup("app-proxy", "default", null, 0));
        assertEquals("InvalidParameterValue", missingMaxConnections.getErrorCode());

        DbProxyTargetGroup configured =
                rdsService.configureDbProxyTargetGroup("app-proxy", "default", 80, null);
        assertEquals(80, configured.getMaxConnectionsPercent());
        assertEquals(40, configured.getMaxIdleConnectionsPercent());
    }

    @Test
    void targetGroupConfigurationRestoresStateAfterPostMutationPersistenceFailure() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = spy(new InMemoryStorage<>());
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbProxy(
                "app-proxy", "MYSQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxyTargetGroup original = targetGroups.get(
                "us-east-1::app-proxy").orElseThrow();
        IllegalStateException persistenceFailure =
                new IllegalStateException("simulated post-mutation persistence failure");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw persistenceFailure;
        }).doCallRealMethod().when(targetGroups).put(eq("us-east-1::app-proxy"), any());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.configureDbProxyTargetGroup(
                        "app-proxy", "default", 80, 20, 45,
                        "SET application_name = 'floci'",
                        List.of("EXCLUDE_VARIABLE_SETS"), "us-east-1"));

        assertSame(persistenceFailure, thrown);
        assertProxyTargetGroupState(original,
                targetGroups.get("us-east-1::app-proxy").orElseThrow());
    }

    @Test
    void targetGroupReconciliationIsCompleteAndIdempotent() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-mysql", "8.0.36",
                "admin", "secret", "app", false, null);
        rdsService.createDbProxy("mysql-proxy", "MYSQL", true, false,
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());

        DbProxyTargetGroup reconciled = rdsService.reconcileDbProxyTargetGroup(
                "mysql-proxy", "default", List.of("cluster1"), List.of(),
                85, 35, 45, "SET sql_mode='ANSI'", List.of("EXCLUDE_VARIABLE_SETS"),
                "us-east-1");
        String targetGroupArn = reconciled.getTargetGroupArn();
        Instant createdAt = reconciled.getCreatedAt();
        Instant updatedAt = reconciled.getUpdatedAt();

        assertEquals(1, reconciled.getTargets().size());
        assertEquals(85, reconciled.getMaxConnectionsPercent());
        assertEquals(35, reconciled.getMaxIdleConnectionsPercent());
        assertEquals(45, reconciled.getConnectionBorrowTimeout());
        assertEquals("SET sql_mode='ANSI'", reconciled.getInitQuery());
        assertEquals(List.of("EXCLUDE_VARIABLE_SETS"), reconciled.getSessionPinningFilters());

        DbProxyTargetGroup retry = rdsService.reconcileDbProxyTargetGroup(
                "mysql-proxy", "default", List.of("cluster1"), List.of(),
                85, 35, 45, "SET sql_mode='ANSI'", List.of("EXCLUDE_VARIABLE_SETS"),
                "us-east-1");

        assertEquals(targetGroupArn, retry.getTargetGroupArn());
        assertEquals(createdAt, retry.getCreatedAt());
        assertEquals(updatedAt, retry.getUpdatedAt());
        assertEquals(1, retry.getTargets().size());
    }

    @Test
    void postgresqlProxyAcceptsSessionPinningFilters() {
        // AWS documents the filter as effective only on MySQL, not as rejected elsewhere.
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null);
        rdsService.createDbProxy("pg-proxy", "POSTGRESQL", true, false,
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());

        rdsService.configureDbProxyTargetGroup("pg-proxy", "default", 80, 40, 120, null,
                List.of("EXCLUDE_VARIABLE_SETS"), "us-east-1");
        assertEquals(List.of("EXCLUDE_VARIABLE_SETS"), rdsService
                .describeDbProxyTargetGroups("pg-proxy").iterator().next()
                .getSessionPinningFilters());

        DbProxyTargetGroup reconciled = rdsService.reconcileDbProxyTargetGroup(
                "pg-proxy", "default", List.of("cluster1"), List.of(),
                80, 40, 120, null, List.of("EXCLUDE_VARIABLE_SETS"), "us-east-1");
        assertEquals(List.of("EXCLUDE_VARIABLE_SETS"), reconciled.getSessionPinningFilters());

        AwsException invalid = assertThrows(AwsException.class, () ->
                rdsService.configureDbProxyTargetGroup("pg-proxy", "default", 80, 40, 120,
                        null, List.of("INCLUDE_ALL"), "us-east-1"));
        assertEquals("InvalidParameterValue", invalid.getErrorCode());
        assertEquals(List.of("EXCLUDE_VARIABLE_SETS"), rdsService
                .describeDbProxyTargetGroups("pg-proxy").iterator().next()
                .getSessionPinningFilters());
    }

    @Test
    void targetGroupReconciliationValidatesBeforeMutation() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null);
        rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false,
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxyTargetGroup before = rdsService.describeDbProxyTargetGroups("app-proxy")
                .iterator().next();

        AwsException invalid = assertThrows(AwsException.class, () ->
                rdsService.reconcileDbProxyTargetGroup(
                        "app-proxy", "default", List.of("cluster1"), List.of(),
                        80, 40, 120, null, List.of("INCLUDE_ALL"), "us-east-1"));

        assertEquals("InvalidParameterValue", invalid.getErrorCode());
        DbProxyTargetGroup after = rdsService.describeDbProxyTargetGroups("app-proxy")
                .iterator().next();
        assertEquals(before.getTargetGroupArn(), after.getTargetGroupArn());
        assertEquals(before.getUpdatedAt(), after.getUpdatedAt());
        assertTrue(after.getTargets().isEmpty());
    }

    @Test
    void proxyTargetRegistrationRejectsCrossRegionDatabase() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null,
                null, null, false, "us-east-1");
        rdsService.createDbProxy(
                "west-proxy", "POSTGRESQL", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, 1800, false, Map.of(), "us-west-2");

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.registerDbProxyTargets(
                        "west-proxy", "default", List.of("cluster1"), List.of(),
                        0, 0, "us-west-2"));

        assertEquals("DBClusterNotFoundFault", exception.getErrorCode());
        assertTrue(rdsService.describeDbProxyTargets(
                "west-proxy", "default", "us-west-2").isEmpty());
    }

    @Test
    void clearingTargetGroupPreservesIdentityResetsDefaultsAndAllowsReregistration() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null);
        rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false,
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxyTargetGroup registered = rdsService.registerDbProxyTargets("app-proxy", "default",
                List.of("cluster1"), List.of(), 80, 20);

        rdsService.clearDbProxyTargetGroupByArn(registered.getTargetGroupArn());

        DbProxyTargetGroup cleared = rdsService.describeDbProxyTargetGroups("app-proxy")
                .iterator().next();
        assertEquals(registered.getTargetGroupArn(), cleared.getTargetGroupArn());
        assertTrue(cleared.isDefaultTargetGroup());
        assertTrue(cleared.getTargets().isEmpty());
        assertEquals(100, cleared.getMaxConnectionsPercent());
        assertEquals(50, cleared.getMaxIdleConnectionsPercent());

        DbProxyTargetGroup reregistered = rdsService.registerDbProxyTargets("app-proxy", "default",
                List.of("cluster1"), List.of(), 0, 0);
        assertEquals(1, reregistered.getTargets().size());
    }

    @Test
    void clearingTargetGroupRestoresConfigurationAndRelayAfterPersistenceFailure() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "clear", 5432);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "clear");
        targetGroup.setMaxConnectionsPercent(73);
        targetGroup.setMaxIdleConnectionsPercent(29);
        targetGroup.setConnectionBorrowTimeout(45);
        targetGroup.setInitQuery("SET application_name = 'floci'");
        targetGroup.setSessionPinningFilters(List.of("EXCLUDE_VARIABLE_SETS"));
        targetGroup.setTargets(List.of(new DbProxyTarget(
                "RDS_INSTANCE", "db1",
                "arn:aws:rds:us-east-1:123456789012:db:db1", "localhost", 15432)));
        DbInstance instance = persistedInstance("db1", "123456789012", "secret", 15432);
        instance.setContainerHost("localhost");
        instance.setContainerPort(15432);
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", targetGroup);
        instances.put("db1", instance);
        IllegalStateException persistenceFailure =
                new IllegalStateException("simulated post-mutation persistence failure");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw persistenceFailure;
        }).doCallRealMethod().when(targetGroups).put(eq("us-east-1::app-proxy"), any());
        AtomicBoolean relayRunning = new AtomicBoolean(true);
        doAnswer(invocation -> {
            relayRunning.set(false);
            return null;
        }).when(proxyManager).stopProxy("db-proxy:" + proxy.getDbProxyArn());
        doAnswer(invocation -> {
            relayRunning.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups, instances, new InMemoryStorage<>());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.clearDbProxyTargetGroupByArn(
                        targetGroup.getTargetGroupArn(), "us-east-1"));

        assertSame(persistenceFailure, thrown);
        assertTrue(relayRunning.get());
        assertProxyTargetGroupState(targetGroup,
                targetGroups.get("us-east-1::app-proxy").orElseThrow());

        service.clearDbProxyTargetGroupByArn(
                targetGroup.getTargetGroupArn(), "us-east-1");
        DbProxyTargetGroup cleared = targetGroups.get(
                "us-east-1::app-proxy").orElseThrow();
        assertFalse(relayRunning.get());
        assertTrue(cleared.getTargets().isEmpty());
        assertEquals(100, cleared.getMaxConnectionsPercent());
        assertEquals(50, cleared.getMaxIdleConnectionsPercent());
        assertEquals(120, cleared.getConnectionBorrowTimeout());
        assertNull(cleared.getInitQuery());
        assertTrue(cleared.getSessionPinningFilters().isEmpty());
    }

    @Test
    void sqlServerTargetGroupUsesEngineSpecificPoolDefaults() {
        rdsService.createDbProxy("sqlserver-proxy", "SQLSERVER", true, false,
                PROXY_ROLE_ARN, PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxyTargetGroup targetGroup = rdsService.describeDbProxyTargetGroups("sqlserver-proxy")
                .iterator().next();

        assertEquals(10, targetGroup.getMaxConnectionsPercent());
        assertEquals(5, targetGroup.getMaxIdleConnectionsPercent());

        rdsService.configureDbProxyTargetGroup("sqlserver-proxy", "default", 80, 20);
        rdsService.clearDbProxyTargetGroupByArn(targetGroup.getTargetGroupArn());

        DbProxyTargetGroup cleared = rdsService.describeDbProxyTargetGroups("sqlserver-proxy")
                .iterator().next();
        assertEquals(10, cleared.getMaxConnectionsPercent());
        assertEquals(5, cleared.getMaxIdleConnectionsPercent());
    }

    @Test
    void registerDbProxyTargetRejectsDuplicateAndSupportsDeregistration() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null);
        rdsService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        rdsService.registerDbProxyTargets("app-proxy", "default",
                List.of("cluster1"), List.of(), 0, 0);

        AwsException duplicate = assertThrows(AwsException.class, () ->
                rdsService.registerDbProxyTargets("app-proxy", "default",
                        List.of("cluster1"), List.of(), 0, 0));
        assertEquals("DBProxyTargetAlreadyRegisteredFault", duplicate.getErrorCode());

        AwsException referenced = assertThrows(AwsException.class, () ->
                rdsService.deleteDbCluster("cluster1"));
        assertEquals("InvalidDBClusterStateFault", referenced.getErrorCode());

        rdsService.deregisterDbProxyTargets("app-proxy", "default", List.of("cluster1"), List.of());
        assertTrue(rdsService.describeDbProxyTargets("app-proxy", "default").isEmpty());
        rdsService.deleteDbCluster("cluster1");

        AwsException missing = assertThrows(AwsException.class, () ->
                rdsService.deregisterDbProxyTargets("app-proxy", "default",
                        List.of("cluster1"), List.of()));
        assertEquals("DBProxyTargetNotFoundFault", missing.getErrorCode());
    }

    @Test
    void deregistrationRestoresTargetAndRelayAfterStopAndPersistenceFailures() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "abc", 5432);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "abc");
        targetGroup.setMaxConnectionsPercent(77);
        targetGroup.setMaxIdleConnectionsPercent(31);
        targetGroup.setConnectionBorrowTimeout(45);
        targetGroup.setInitQuery("SET application_name = 'floci'");
        targetGroup.setSessionPinningFilters(List.of("EXCLUDE_VARIABLE_SETS"));
        targetGroup.setTargets(List.of(new DbProxyTarget(
                "RDS_INSTANCE", "db1",
                "arn:aws:rds:us-east-1:123456789012:db:db1", "localhost", 15432)));
        DbInstance instance = persistedInstance("db1", "123456789012", "secret", 15432);
        instance.setContainerHost("localhost");
        instance.setContainerPort(15432);
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", targetGroup);
        instances.put("db1", instance);
        IllegalStateException persistenceFailure =
                new IllegalStateException("simulated post-mutation persistence failure");
        doCallRealMethod().doAnswer(invocation -> {
            invocation.callRealMethod();
            throw persistenceFailure;
        }).doCallRealMethod().when(targetGroups).put(eq("us-east-1::app-proxy"), any());
        AtomicBoolean relayRunning = new AtomicBoolean(true);
        IllegalStateException stopFailure =
                new IllegalStateException("simulated post-stop failure");
        doAnswer(invocation -> {
            relayRunning.set(false);
            throw stopFailure;
        }).doAnswer(invocation -> {
            relayRunning.set(false);
            return null;
        }).when(proxyManager).stopProxy("db-proxy:" + proxy.getDbProxyArn());
        doAnswer(invocation -> {
            relayRunning.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups, instances, new InMemoryStorage<>());

        IllegalStateException stopThrown = assertThrows(IllegalStateException.class, () ->
                service.deregisterDbProxyTargets(
                        "app-proxy", "default", List.of(), List.of("db1")));

        assertSame(stopFailure, stopThrown);
        assertTrue(relayRunning.get());
        assertProxyTargetGroupState(targetGroup,
                targetGroups.get("us-east-1::app-proxy").orElseThrow());

        IllegalStateException persistenceThrown = assertThrows(IllegalStateException.class, () ->
                service.deregisterDbProxyTargets(
                        "app-proxy", "default", List.of(), List.of("db1")));

        assertSame(persistenceFailure, persistenceThrown);
        assertTrue(relayRunning.get());
        assertProxyTargetGroupState(targetGroup,
                targetGroups.get("us-east-1::app-proxy").orElseThrow());

        service.deregisterDbProxyTargets(
                "app-proxy", "default", List.of(), List.of("db1"));
        assertFalse(relayRunning.get());
        assertTrue(targetGroups.get("us-east-1::app-proxy").orElseThrow()
                .getTargets().isEmpty());
    }

    @Test
    void registrationRollsBackMutateThenThrowProxyStatusPersistence() {
        InMemoryStorage<String, DbProxy> proxies =
                spy(new InMemoryStorage<String, DbProxy>());
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "mysql-proxy", "us-east-1", "123456789012", "current", 3306);
        proxy.setEngineFamily("MYSQL");
        proxy.setStatus("insufficient-resource-limits");
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "mysql-proxy", "us-east-1", "123456789012", "current");
        targetGroup.setCreatedAt(proxy.getCreatedAt());
        targetGroup.setUpdatedAt(proxy.getCreatedAt());
        DbInstance instance = persistedInstance(
                "mysql-db", "123456789012", "secret", 7000);
        instance.setEngine(DatabaseEngine.MYSQL);
        instance.setContainerHost("localhost");
        instance.setContainerPort(3306);
        proxies.put("us-east-1::mysql-proxy", proxy);
        targetGroups.put("us-east-1::mysql-proxy", targetGroup);
        instances.put("mysql-db", instance);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("simulated post-mutation persistence failure");
        }).doCallRealMethod().when(proxies).put(
                eq("us-east-1::mysql-proxy"), any());
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                instances, new InMemoryStorage<>());

        assertThrows(IllegalStateException.class, () -> service.registerDbProxyTargets(
                "mysql-proxy", "default", List.of(), List.of("mysql-db"), 0, 0));

        assertEquals("insufficient-resource-limits", proxies.get(
                "us-east-1::mysql-proxy").orElseThrow().getStatus());
        assertTrue(targetGroups.get("us-east-1::mysql-proxy").orElseThrow()
                .getTargets().isEmpty());
        verify(proxyManager).startProxy(
                eq("db-proxy:" + proxy.getDbProxyArn()), eq(instance.getDbInstanceArn()),
                eq(DatabaseEngine.MYSQL), anyBoolean(), eq(3306), eq("localhost"), eq(3306), any(),
                eq("admin"), eq("secret"), eq("app"), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        verify(proxyManager).stopProxy("db-proxy:" + proxy.getDbProxyArn());
    }

    @Test
    void registrationStopsRelayWhenStartupPartiallySucceeds() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "mysql-proxy", "us-east-1", "123456789012", "current", 3306);
        proxy.setEngineFamily("MYSQL");
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "mysql-proxy", "us-east-1", "123456789012", "current");
        DbInstance instance = persistedInstance(
                "mysql-db", "123456789012", "secret", 3306);
        instance.setEngine(DatabaseEngine.MYSQL);
        instance.setContainerHost("localhost");
        instance.setContainerPort(3306);
        proxies.put("us-east-1::mysql-proxy", proxy);
        targetGroups.put("us-east-1::mysql-proxy", targetGroup);
        instances.put("mysql-db", instance);
        AtomicBoolean relayRunning = new AtomicBoolean(false);
        IllegalStateException startupFailure =
                new IllegalStateException("simulated post-start failure");
        doAnswer(invocation -> {
            relayRunning.set(true);
            throw startupFailure;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        doAnswer(invocation -> {
            relayRunning.set(false);
            return null;
        }).when(proxyManager).stopProxy("db-proxy:" + proxy.getDbProxyArn());
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups, instances, new InMemoryStorage<>());

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.registerDbProxyTargets(
                        "mysql-proxy", "default", List.of(), List.of("mysql-db"), 0, 0));

        assertSame(startupFailure, thrown);
        assertFalse(relayRunning.get());
        assertSame(proxy, proxies.get("us-east-1::mysql-proxy").orElseThrow());
        assertTrue(targetGroups.get("us-east-1::mysql-proxy").orElseThrow()
                .getTargets().isEmpty());
    }

    @Test
    void deletingLegacyDbProxyAlsoRemovesLegacyTargetGroup() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy("app-proxy", "us-east-1", "123456789012", "old", 5432);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "old");
        proxies.put("app-proxy", proxy);
        targetGroups.put("app-proxy", targetGroup);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.deleteDbProxy("app-proxy", "us-east-1");

        assertTrue(proxies.get("app-proxy").isEmpty());
        assertTrue(proxies.get("us-east-1::app-proxy").isEmpty());
        assertTrue(targetGroups.get("app-proxy").isEmpty());
        assertTrue(targetGroups.get("us-east-1::app-proxy").isEmpty());
    }

    @Test
    void staleProxyAndTargetGroupArnsCannotOverwriteRecreatedResources() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy current = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "new", 5432);
        current.setTags(Map.of("generation", "new"));
        DbProxy stale = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "old", 5432);
        DbProxyTargetGroup currentTargetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "new");
        DbProxyTargetGroup staleTargetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "old");
        proxies.put("us-east-1::app-proxy", current);
        proxies.put("app-proxy", stale);
        targetGroups.put("us-east-1::app-proxy", currentTargetGroup);
        targetGroups.put("app-proxy", staleTargetGroup);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        AwsException staleProxyArn = assertThrows(AwsException.class, () ->
                service.addTagsToResource(stale.getDbProxyArn(), Map.of("bad", "tag"), "us-east-1"));
        AwsException staleTargetGroupArn = assertThrows(AwsException.class, () ->
                service.clearDbProxyTargetGroupByArn(
                        staleTargetGroup.getTargetGroupArn(), "us-east-1"));

        assertEquals("DBProxyNotFoundFault", staleProxyArn.getErrorCode());
        assertEquals("DBProxyTargetGroupNotFoundFault", staleTargetGroupArn.getErrorCode());
        assertEquals(current.getDbProxyArn(),
                proxies.get("us-east-1::app-proxy").orElseThrow().getDbProxyArn());
        assertEquals(Map.of("generation", "new"),
                proxies.get("us-east-1::app-proxy").orElseThrow().getTags());
        assertEquals(currentTargetGroup.getTargetGroupArn(),
                targetGroups.get("us-east-1::app-proxy").orElseThrow().getTargetGroupArn());
    }

    @Test
    void rawLegacyProxyCannotBeClaimedByAnotherAccount() {
        String foreignAccount = "222222222222";
        String currentAccount = "333333333333";
        RegionResolver otherRegionResolver = new RegionResolver("us-east-1", currentAccount);
        EmulatorConfig otherConfig = mock(EmulatorConfig.class);
        when(otherConfig.defaultAccountId()).thenReturn(currentAccount);
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        rawProxies.put("app-proxy", persistedProxy(
                "app-proxy", "us-east-1", foreignAccount, "foreign", 5432));
        rawProxies.put(currentAccount + "/us-east-1::corrupt-proxy", persistedProxy(
                "corrupt-proxy", "us-east-1", foreignAccount, "corrupt", 5433));
        AccountAwareStorageBackend<DbProxy> proxies =
                new AccountAwareStorageBackend<>(rawProxies, null, currentAccount);
        AccountAwareStorageBackend<DbProxyTargetGroup> targetGroups =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, currentAccount);
        RdsService service = proxyStoreService(
                otherRegionResolver, otherConfig, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        AwsException exception = assertThrows(AwsException.class, () ->
                service.getDbProxy("app-proxy", "us-east-1"));

        assertEquals("DBProxyNotFoundFault", exception.getErrorCode());
        assertTrue(service.listDbProxies(null, "us-east-1").isEmpty());
        assertTrue(rawProxies.get("app-proxy").isPresent());
        assertTrue(rawProxies.get(currentAccount + "/app-proxy").isEmpty());
    }

    @Test
    void malformedPersistedProxyArnIsSkippedWithoutMigration() {
        when(config.services().rds().mock()).thenReturn(true);
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        DbProxy malformed = persistedProxy(
                "malformed-proxy", "us-east-1", "123456789012", "bad", 5432);
        malformed.setDbProxyArn("not-an-arn");
        proxies.put("malformed-proxy", malformed);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        assertTrue(service.listDbProxies(null, "us-east-1").isEmpty());
        AwsException missing = assertThrows(AwsException.class, () ->
                service.getDbProxy("malformed-proxy", "us-east-1"));
        assertEquals("DBProxyNotFoundFault", missing.getErrorCode());
        assertTrue(proxies.get("malformed-proxy").isPresent());
        assertTrue(proxies.get("us-east-1::malformed-proxy").isEmpty());
    }

    @Test
    void corruptCanonicalProxyAndTargetGroupFailClosedWithoutBeingOverwritten() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy wrongName = persistedProxy(
                "other-proxy", "us-east-1", "123456789012", "other", 5432);
        proxies.put("us-east-1::expected-proxy", wrongName);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        AwsException missing = assertThrows(AwsException.class, () ->
                service.getDbProxy("expected-proxy", "us-east-1"));
        assertEquals("DBProxyNotFoundFault", missing.getErrorCode());
        AwsException occupied = assertThrows(AwsException.class, () ->
                service.createDbProxy(
                        "expected-proxy", "POSTGRESQL", true, false, "NONE", PROXY_ROLE_ARN,
                        PROXY_SUBNET_IDS, List.of(), PROXY_AUTH,
                        1800, false, Map.of(), "us-east-1"));
        assertEquals("DBProxyAlreadyExistsFault", occupied.getErrorCode());
        assertSame(wrongName, proxies.get("us-east-1::expected-proxy").orElseThrow());

        DbProxy current = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "current", 5433);
        DbProxyTargetGroup stale = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "stale");
        proxies.put("us-east-1::app-proxy", current);
        targetGroups.put("us-east-1::app-proxy", stale);

        AwsException staleGroup = assertThrows(AwsException.class, () ->
                service.describeDbProxyTargets("app-proxy", "default", "us-east-1"));
        assertEquals("DBProxyTargetGroupNotFoundFault", staleGroup.getErrorCode());
        assertSame(stale, targetGroups.get("us-east-1::app-proxy").orElseThrow());
    }

    @Test
    void proxyRestoreDoesNotReplaceCorruptCanonicalTargetGroupWithLegacyState() {
        when(config.services().rds().mock()).thenReturn(true);
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "current", 5432);
        DbProxyTargetGroup staleCanonical = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "stale");
        DbProxyTargetGroup recoverableLegacy = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "current");
        recoverableLegacy.setCreatedAt(proxy.getCreatedAt());
        recoverableLegacy.setUpdatedAt(proxy.getCreatedAt());
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", staleCanonical);
        targetGroups.put("app-proxy", recoverableLegacy);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        assertSame(staleCanonical,
                targetGroups.get("us-east-1::app-proxy").orElseThrow());
        assertSame(recoverableLegacy, targetGroups.get("app-proxy").orElseThrow());
        assertEquals("insufficient-resource-limits",
                service.getDbProxy("app-proxy", "us-east-1").getStatus());
    }

    @Test
    void proxyRestoreRejectsAccountScopedKeyWhoseModelHasAnotherName() {
        when(config.services().rds().mock()).thenReturn(true);
        String accountId = "123456789012";
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> rawTargetGroups = new InMemoryStorage<>();
        DbProxy wrongName = persistedProxy(
                "other-proxy", "us-east-1", accountId, "other", 5432);
        String corruptKey = accountId + "/us-east-1::expected-proxy";
        rawProxies.put(corruptKey, wrongName);
        RdsService service = proxyStoreService(
                regionResolver, config,
                new AccountAwareStorageBackend<>(rawProxies, null, accountId),
                new AccountAwareStorageBackend<>(rawTargetGroups, null, accountId),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        assertSame(wrongName, rawProxies.get(corruptKey).orElseThrow());
        assertTrue(rawProxies.get(accountId + "/us-east-1::other-proxy").isEmpty());
        assertTrue(rawTargetGroups.get(accountId + "/us-east-1::other-proxy").isEmpty());
        assertTrue(service.listDbProxies(null, "us-east-1").isEmpty());
    }

    @Test
    void proxyRestorePrefersRawRegionalCanonicalOverAccountNameLegacy() {
        when(config.services().rds().mock()).thenReturn(true);
        String accountId = "123456789012";
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> rawTargetGroups = new InMemoryStorage<>();
        DbProxy regional = persistedProxy(
                "app-proxy", "us-east-1", accountId, "shared", 5432);
        regional.setTags(Map.of("source", "regional"));
        DbProxy accountName = persistedProxy(
                "app-proxy", "us-east-1", accountId, "shared", 5432);
        accountName.setTags(Map.of("source", "account-name"));
        rawProxies.put("us-east-1::app-proxy", regional);
        rawProxies.put(accountId + "/app-proxy", accountName);
        RdsService service = proxyStoreService(
                regionResolver, config,
                new AccountAwareStorageBackend<>(rawProxies, null, accountId),
                new AccountAwareStorageBackend<>(rawTargetGroups, null, accountId),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        DbProxy canonical = rawProxies.get(
                accountId + "/us-east-1::app-proxy").orElseThrow();
        assertSame(regional, canonical);
        assertEquals(Map.of("source", "regional"), canonical.getTags());
        assertTrue(rawProxies.get("us-east-1::app-proxy").isEmpty());
        assertTrue(rawProxies.get(accountId + "/app-proxy").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"xx-nowhere-9,123456789012,aws-cn", "xx-nowhere-9,222222222222,aws-cn",
            "cn-north-1,222222222222,aws-cn", "us-east-1,222222222222,aws"})
    void restoredProxyTargetGroupUsesDeploymentPartitionAndSavedOwner(
            String region, String accountId, String partition) {
        when(config.services().rds().mock()).thenReturn(true);
        RegionResolver startupResolver = new RegionResolver("cn-north-1", "123456789012");
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> rawGroups = new InMemoryStorage<>();
        AccountAwareStorageBackend<DbProxy> proxies =
                new AccountAwareStorageBackend<>(rawProxies, null, "123456789012");
        AccountAwareStorageBackend<DbProxyTargetGroup> groups =
                new AccountAwareStorageBackend<>(rawGroups, null, "123456789012");
        DbProxy proxy = persistedProxy("app-proxy", region, accountId, "current", 5432);
        proxy.setDbProxyArn("arn:" + partition + ":rds:" + region + ":" + accountId + ":db-proxy:prx-current");
        proxies.putForAccount(accountId, region + "::app-proxy", proxy);
        RdsService startup = proxyStoreService(startupResolver, config, proxies, groups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        startup.restorePersistedRuntime();

        DbProxyTargetGroup restored = groups.getForAccount(accountId, region + "::app-proxy").orElseThrow();
        String arn = restored.getTargetGroupArn();
        assertTrue(arn.startsWith("arn:" + partition + ":rds:" + region + ":" + accountId + ":target-group:"), arn);
        RdsService reader = proxyStoreService(new RegionResolver("cn-north-1", accountId), config,
                new AccountAwareStorageBackend<>(rawProxies, null, accountId),
                new AccountAwareStorageBackend<>(rawGroups, null, accountId),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        assertSame(restored, reader.describeDbProxyTargetGroups("app-proxy", "default", region).iterator().next());
        reader.addTagsToResource(arn, Map.of("env", "restored"), region);
        assertEquals(Map.of("env", "restored"), reader.listTagsForResource(arn, region));
        String foreignPartition = partition.equals("aws") ? "aws-cn" : "aws";
        String wrongArn = arn.replace("arn:" + partition + ":", "arn:" + foreignPartition + ":");
        assertThrows(AwsException.class, () -> reader.addTagsToResource(wrongArn, Map.of("env", "wrong"), region));
        assertThrows(AwsException.class, () -> reader.listTagsForResource(wrongArn, region));
        assertThrows(AwsException.class, () -> reader.removeTagsFromResource(wrongArn, List.of("env"), region));
        assertEquals(Map.of("env", "restored"), reader.listTagsForResource(arn, region));
        reader.removeTagsFromResource(arn, List.of("env"), region);
        assertEquals(Map.of(), reader.listTagsForResource(arn, region));
        startup.restorePersistedRuntime();
        assertEquals(arn, groups.getForAccount(accountId, region + "::app-proxy")
                .orElseThrow().getTargetGroupArn());
    }

    @Test
    void proxyRestoreUsesRegionalLegacyGenerationDeterministically() {
        when(config.services().rds().mock()).thenReturn(true);
        String accountId = "123456789012";
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        DbProxy regional = persistedProxy(
                "app-proxy", "us-east-1", accountId, "regional", 5432);
        DbProxy accountName = persistedProxy(
                "app-proxy", "us-east-1", accountId, "account", 5433);
        rawProxies.put("us-east-1::app-proxy", regional);
        rawProxies.put(accountId + "/app-proxy", accountName);
        RdsService service = proxyStoreService(
                regionResolver, config,
                new AccountAwareStorageBackend<>(rawProxies, null, accountId),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, accountId),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        assertEquals("prx-regional", rawProxies.get(
                accountId + "/us-east-1::app-proxy").orElseThrow()
                .getDbProxyResourceId());
        assertTrue(rawProxies.get("us-east-1::app-proxy").isEmpty());
        assertSame(accountName, rawProxies.get(accountId + "/app-proxy").orElseThrow());
    }

    @Test
    void proxyRestoreRejectsInvalidPersistedIdentity() {
        when(config.services().rds().mock()).thenReturn(true);
        String accountId = "123456789012";
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> rawTargetGroups = new InMemoryStorage<>();
        DbProxy invalidName = persistedProxy(
                "bad/name", "us-east-1", accountId, "bad-name", 5432);
        DbProxy blankRegion = persistedProxy(
                "blank-region", "", accountId, "blank-region", 5433);
        invalidName.setDefaultAuthScheme(null);
        blankRegion.setDefaultAuthScheme(null);
        rawProxies.put(accountId + "/us-east-1::bad/name", invalidName);
        rawProxies.put(accountId + "/us-east-1::blank-region", blankRegion);
        RdsService service = proxyStoreService(
                regionResolver, config,
                new AccountAwareStorageBackend<>(rawProxies, null, accountId),
                new AccountAwareStorageBackend<>(rawTargetGroups, null, accountId),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        assertSame(invalidName, rawProxies.get(
                accountId + "/us-east-1::bad/name").orElseThrow());
        assertSame(blankRegion, rawProxies.get(
                accountId + "/us-east-1::blank-region").orElseThrow());
        assertNull(invalidName.getDefaultAuthScheme());
        assertNull(blankRegion.getDefaultAuthScheme());
        assertTrue(rawTargetGroups.keys().isEmpty());
    }

    @Test
    void proxyRestoreDoesNotClaimWrongKeyTargetGroup() {
        when(config.services().rds().mock()).thenReturn(true);
        String accountId = "123456789012";
        String otherAccount = "999999999999";
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> rawTargetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", accountId, "current", 5432);
        DbProxyTargetGroup wrongKey = persistedTargetGroup(
                "app-proxy", "us-east-1", accountId, "current");
        wrongKey.setCreatedAt(proxy.getCreatedAt());
        wrongKey.setUpdatedAt(proxy.getCreatedAt());
        wrongKey.setMaxConnectionsPercent(37);
        wrongKey.setTargets(List.of(new DbProxyTarget(
                "RDS_INSTANCE", "marker",
                "arn:aws:rds:us-east-1:" + accountId + ":db:marker",
                "localhost", 5432)));
        rawProxies.put(accountId + "/us-east-1::app-proxy", proxy);
        String wrongRawKey = otherAccount + "/us-east-1::wrong";
        rawTargetGroups.put(wrongRawKey, wrongKey);
        RdsService service = proxyStoreService(
                regionResolver, config,
                new AccountAwareStorageBackend<>(rawProxies, null, accountId),
                new AccountAwareStorageBackend<>(rawTargetGroups, null, accountId),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        DbProxyTargetGroup canonical = rawTargetGroups.get(
                accountId + "/us-east-1::app-proxy").orElseThrow();
        assertSame(wrongKey, rawTargetGroups.get(wrongRawKey).orElseThrow());
        assertNotSame(wrongKey, canonical);
        assertNotEquals(wrongKey.getTargetGroupArn(), canonical.getTargetGroupArn());
        assertTrue(canonical.getTargets().isEmpty());
        assertEquals(100, canonical.getMaxConnectionsPercent());
        assertEquals(37, wrongKey.getMaxConnectionsPercent());
    }

    @Test
    void restoreNormalizesLegacyTargetGroupWithoutLosingTargetsOrPoolConfiguration() {
        when(config.services().rds().mock()).thenReturn(true);
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "legacy", 3306);
        proxy.setEngineFamily("MYSQL");
        proxy.setCreatedAt(null);
        proxy.setUpdatedAt(null);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "legacy");
        targetGroup.setTargetGroupName(null);
        targetGroup.setDefaultTargetGroup(false);
        targetGroup.setCreatedAt(null);
        targetGroup.setUpdatedAt(null);
        targetGroup.setMaxConnectionsPercent(71);
        targetGroup.setMaxIdleConnectionsPercent(29);
        targetGroup.setConnectionBorrowTimeout(45);
        targetGroup.setInitQuery("SET application_name = 'floci'");
        targetGroup.setSessionPinningFilters(List.of("EXCLUDE_VARIABLE_SETS"));
        DbProxyTarget target = new DbProxyTarget(
                "RDS_INSTANCE", "db1",
                "arn:aws:rds:us-east-1:123456789012:db:db1", "localhost", 5432);
        targetGroup.setTargets(List.of(target));
        proxies.put("app-proxy", proxy);
        targetGroups.put("app-proxy", targetGroup);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        DbProxy restoredProxy = service.getDbProxy("app-proxy", "us-east-1");
        DbProxyTargetGroup restoredGroup = service.describeDbProxyTargetGroups(
                "app-proxy", "default", "us-east-1").iterator().next();
        assertNotNull(restoredProxy.getCreatedAt());
        assertEquals(restoredProxy.getCreatedAt(), restoredGroup.getCreatedAt());
        assertEquals("default", restoredGroup.getTargetGroupName());
        assertTrue(restoredGroup.isDefaultTargetGroup());
        assertEquals(List.of(target), restoredGroup.getTargets());
        assertEquals(71, restoredGroup.getMaxConnectionsPercent());
        assertEquals(29, restoredGroup.getMaxIdleConnectionsPercent());
        assertEquals(45, restoredGroup.getConnectionBorrowTimeout());
        assertEquals("SET application_name = 'floci'", restoredGroup.getInitQuery());
        assertEquals(List.of("EXCLUDE_VARIABLE_SETS"),
                restoredGroup.getSessionPinningFilters());
        assertTrue(proxies.get("app-proxy").isEmpty());
        assertTrue(targetGroups.get("app-proxy").isEmpty());
    }

    @Test
    void deleteDbProxySucceedsWhenItsCanonicalTargetGroupIsStale() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "current", 5432);
        DbProxyTargetGroup staleTargetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "stale");
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", staleTargetGroup);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        assertDoesNotThrow(() -> service.deleteDbProxy("app-proxy", "us-east-1"));

        assertTrue(proxies.get("us-east-1::app-proxy").isEmpty());
        assertTrue(targetGroups.get("us-east-1::app-proxy").isEmpty());
        verify(proxyManager).stopProxy("db-proxy:" + proxy.getDbProxyArn());
    }

    @Test
    void deleteDbProxySucceedsWhenTargetGroupIsMissing() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "current", 5432);
        proxies.put("us-east-1::app-proxy", proxy);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        assertDoesNotThrow(() -> service.deleteDbProxy("app-proxy", "us-east-1"));

        assertTrue(proxies.get("us-east-1::app-proxy").isEmpty());
        assertTrue(targetGroups.get("us-east-1::app-proxy").isEmpty());
        verify(proxyManager).stopProxy("db-proxy:" + proxy.getDbProxyArn());
    }

    @Test
    void failedDbProxyDeleteKeepsPortReservedUntilRetrySucceeds() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups =
                spy(new InMemoryStorage<>());
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                instances, new InMemoryStorage<>());
        DbProxy first = service.createDbProxy(
                "first-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxyTargetGroup originalTargetGroup = targetGroups.get(
                "us-east-1::first-proxy").orElseThrow();
        originalTargetGroup.setMaxConnectionsPercent(79);
        originalTargetGroup.setMaxIdleConnectionsPercent(33);
        originalTargetGroup.setConnectionBorrowTimeout(45);
        originalTargetGroup.setInitQuery("SET application_name = 'floci'");
        originalTargetGroup.setSessionPinningFilters(List.of("EXCLUDE_VARIABLE_SETS"));
        originalTargetGroup.setTargets(List.of(new DbProxyTarget(
                "RDS_INSTANCE", "db1",
                "arn:aws:rds:us-east-1:123456789012:db:db1", "localhost", 15432)));
        DbInstance instance = persistedInstance("db1", "123456789012", "secret", 15432);
        instance.setContainerHost("localhost");
        instance.setContainerPort(15432);
        instances.put("db1", instance);
        AtomicBoolean relayRunning = new AtomicBoolean(true);
        doAnswer(invocation -> {
            relayRunning.set(false);
            return null;
        }).when(proxyManager).stopProxy("db-proxy:" + first.getDbProxyArn());
        doAnswer(invocation -> {
            relayRunning.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        IllegalStateException deleteFailure =
                new IllegalStateException("simulated post-mutation target-group delete failure");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw deleteFailure;
        }).doCallRealMethod().when(targetGroups).delete("us-east-1::first-proxy");

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.deleteDbProxy("first-proxy", "us-east-1"));
        assertSame(deleteFailure, thrown);
        assertEquals(first.getDbProxyArn(),
                service.getDbProxy("first-proxy", "us-east-1").getDbProxyArn());
        assertProxyTargetGroupState(originalTargetGroup,
                targetGroups.get("us-east-1::first-proxy").orElseThrow());
        assertTrue(relayRunning.get());

        DbProxy second = service.createDbProxy(
                "second-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertNotEquals(first.getProxyPort(), second.getProxyPort());

        assertDoesNotThrow(() -> service.deleteDbProxy("first-proxy", "us-east-1"));
        assertFalse(relayRunning.get());
        DbProxy third = service.createDbProxy(
                "third-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertEquals(first.getProxyPort(), third.getProxyPort());
    }

    @Test
    void mutateThenThrowDbProxyDeleteRestoresRetryOwnerAndKeepsPortReserved() {
        InMemoryStorage<String, DbProxy> proxies =
                spy(new InMemoryStorage<String, DbProxy>());
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                instances, new InMemoryStorage<>());
        DbProxy first = service.createDbProxy(
                "first-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        DbProxyTargetGroup originalTargetGroup = targetGroups.get(
                "us-east-1::first-proxy").orElseThrow();
        originalTargetGroup.setMaxConnectionsPercent(79);
        originalTargetGroup.setMaxIdleConnectionsPercent(33);
        originalTargetGroup.setConnectionBorrowTimeout(45);
        originalTargetGroup.setInitQuery("SET application_name = 'floci'");
        originalTargetGroup.setSessionPinningFilters(List.of("EXCLUDE_VARIABLE_SETS"));
        originalTargetGroup.setTargets(List.of(new DbProxyTarget(
                "RDS_INSTANCE", "db1",
                "arn:aws:rds:us-east-1:123456789012:db:db1", "localhost", 15432)));
        DbInstance instance = persistedInstance("db1", "123456789012", "secret", 15432);
        instance.setContainerHost("localhost");
        instance.setContainerPort(15432);
        instances.put("db1", instance);
        AtomicBoolean relayRunning = new AtomicBoolean(true);
        doAnswer(invocation -> {
            relayRunning.set(false);
            return null;
        }).when(proxyManager).stopProxy("db-proxy:" + first.getDbProxyArn());
        doAnswer(invocation -> {
            relayRunning.set(true);
            return null;
        }).when(proxyManager).startProxy(any(), any(), any(), anyBoolean(), anyInt(), any(),
                anyInt(), any(), any(), any(), any(), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        IllegalStateException deleteFailure =
                new IllegalStateException("simulated post-mutation proxy delete failure");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw deleteFailure;
        }).doCallRealMethod().when(proxies).delete("us-east-1::first-proxy");

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                service.deleteDbProxy("first-proxy", "us-east-1"));
        assertSame(deleteFailure, thrown);
        assertEquals(first.getDbProxyArn(), proxies.get(
                "us-east-1::first-proxy").orElseThrow().getDbProxyArn());
        assertProxyTargetGroupState(originalTargetGroup,
                targetGroups.get("us-east-1::first-proxy").orElseThrow());
        assertTrue(relayRunning.get());

        DbProxy second = service.createDbProxy(
                "second-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertNotEquals(first.getProxyPort(), second.getProxyPort());

        assertDoesNotThrow(() -> service.deleteDbProxy("first-proxy", "us-east-1"));
        assertFalse(relayRunning.get());
        DbProxy third = service.createDbProxy(
                "third-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        assertEquals(first.getProxyPort(), third.getProxyPort());
    }

    @Test
    void staleGenerationTargetGroupDoesNotBlockDbInstanceDeletion() {
        when(config.services().rds().mock()).thenReturn(true);
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                instances, new InMemoryStorage<>());
        DbInstance instance = service.createDbInstance(
                "db1", "postgres", "16.3", "admin", "secret", "app",
                "db.t3.micro", 20, false, null, null, null);
        DbProxy currentProxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "current", 5432);
        DbProxyTargetGroup staleTargetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "stale");
        staleTargetGroup.setTargets(List.of(new DbProxyTarget(
                "RDS_INSTANCE", "db1", instance.getDbInstanceArn(), "localhost", 5432)));
        proxies.put("us-east-1::app-proxy", currentProxy);
        targetGroups.put("us-east-1::app-proxy", staleTargetGroup);

        assertDoesNotThrow(() -> service.deleteDbInstance("db1", "us-east-1"));

        assertThrows(AwsException.class, () -> service.getDbInstance("db1", "us-east-1"));
        assertSame(staleTargetGroup,
                targetGroups.get("us-east-1::app-proxy").orElseThrow());
    }

    @Test
    void unsupportedPartitionAndMalformedTargetGroupResourceAreRejected() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "valid", 5432);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "valid");
        targetGroup.setCreatedAt(proxy.getCreatedAt());
        targetGroup.setUpdatedAt(proxy.getCreatedAt());
        targetGroup.setTargetGroupArn(
                "arn:bogus:rds:us-east-1:123456789012:target-group:prx-tg-valid:garbage");
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", targetGroup);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        AwsException missing = assertThrows(AwsException.class, () ->
                service.describeDbProxyTargets("app-proxy", "default", "us-east-1"));

        assertEquals("DBProxyTargetGroupNotFoundFault", missing.getErrorCode());
        assertSame(targetGroup, targetGroups.get("us-east-1::app-proxy").orElseThrow());
    }

    @Test
    void guardedLegacyRdsLookupsEnforceAccountOwnership() {
        String foreignAccount = "222222222222";
        String currentAccount = "333333333333";
        RegionResolver currentResolver = new RegionResolver("us-east-1", currentAccount);
        EmulatorConfig currentConfig = mock(EmulatorConfig.class);
        when(currentConfig.defaultAccountId()).thenReturn(currentAccount);

        InMemoryStorage<String, DbCluster> rawForeignClusters = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> rawForeignInstances = new InMemoryStorage<>();
        rawForeignClusters.put("cluster1", persistedCluster(foreignAccount, "secret", 7000));
        rawForeignInstances.put("instance1", persistedInstance(
                "instance1", foreignAccount, "secret", 7001));
        rawForeignClusters.put(currentAccount + "/scoped-cluster",
                persistedCluster(foreignAccount, "secret", 7002));
        rawForeignInstances.put(currentAccount + "/scoped-instance",
                persistedInstance("scoped-instance", foreignAccount, "secret", 7003));
        RdsService foreignService = proxyStoreService(
                currentResolver, currentConfig, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawForeignInstances, null, currentAccount),
                new AccountAwareStorageBackend<>(rawForeignClusters, null, currentAccount));

        assertThrows(AwsException.class, () -> foreignService.getDbCluster("cluster1"));
        assertThrows(AwsException.class, () -> foreignService.getDbInstance("instance1"));
        assertTrue(foreignService.listDbClusters(null).isEmpty());
        assertTrue(foreignService.listDbInstances(null).isEmpty());
        assertTrue(rawForeignClusters.get("cluster1").isPresent());
        assertTrue(rawForeignInstances.get("instance1").isPresent());
        assertTrue(rawForeignClusters.get(currentAccount + "/cluster1").isEmpty());
        assertTrue(rawForeignInstances.get(currentAccount + "/instance1").isEmpty());

        InMemoryStorage<String, DbCluster> rawOwnedClusters = new InMemoryStorage<>();
        InMemoryStorage<String, DbInstance> rawOwnedInstances = new InMemoryStorage<>();
        rawOwnedClusters.put("cluster1", persistedCluster(currentAccount, "secret", 7000));
        rawOwnedInstances.put("instance1", persistedInstance(
                "instance1", currentAccount, "secret", 7001));
        RdsService ownedService = proxyStoreService(
                currentResolver, currentConfig, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawOwnedInstances, null, currentAccount),
                new AccountAwareStorageBackend<>(rawOwnedClusters, null, currentAccount));

        assertEquals("cluster1", ownedService.getDbCluster("cluster1").getDbClusterIdentifier());
        assertEquals("instance1", ownedService.getDbInstance("instance1").getDbInstanceIdentifier());
        assertTrue(rawOwnedClusters.get("cluster1").isEmpty());
        assertTrue(rawOwnedInstances.get("instance1").isEmpty());
        assertTrue(rawOwnedClusters.get(
                currentAccount + "/us-east-1::cluster1").isPresent());
        assertTrue(rawOwnedInstances.get(
                currentAccount + "/us-east-1::instance1").isPresent());
    }

    @Test
    void sameNamedInstancesInDifferentAccountsUseIndependentRelayKeys() {
        String accountA = "111111111111";
        String accountB = "222222222222";
        InMemoryStorage<String, DbInstance> rawInstances = new InMemoryStorage<>();
        InMemoryStorage<String, DbCluster> rawClusters = new InMemoryStorage<>();
        RdsService serviceA = new RdsService(
                containerManager, proxyManager, ec2Service,
                new RegionResolver("us-east-1", accountA), config,
                new AccountAwareStorageBackend<>(rawInstances, null, accountA),
                new AccountAwareStorageBackend<>(rawClusters, null, accountA),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        RdsService serviceB = new RdsService(
                containerManager, proxyManager, ec2Service,
                new RegionResolver("us-east-1", accountB), config,
                new AccountAwareStorageBackend<>(rawInstances, null, accountB),
                new AccountAwareStorageBackend<>(rawClusters, null, accountB),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        DbInstance instanceA = serviceA.createDbInstance(
                "shared-db", "postgres", "16.3", "admin", "secret", "app",
                "db.t3.micro", 20, false, null, null, null);
        DbInstance instanceB = serviceB.createDbInstance(
                "shared-db", "postgres", "16.3", "admin", "secret", "app",
                "db.t3.micro", 20, false, null, null, null);
        String relayKeyA = "rds-resource:" + instanceA.getDbInstanceArn();
        String relayKeyB = "rds-resource:" + instanceB.getDbInstanceArn();

        verify(proxyManager).startProxy(eq(relayKeyA), eq(instanceA.getDbInstanceArn()),
                any(), anyBoolean(), anyInt(), any(), anyInt(), any(), any(), any(), any(), any(), any());
        verify(proxyManager).startProxy(eq(relayKeyB), eq(instanceB.getDbInstanceArn()),
                any(), anyBoolean(), anyInt(), any(), anyInt(), any(), any(), any(), any(), any(), any());

        Mockito.clearInvocations(proxyManager);
        serviceA.deleteDbInstance("shared-db");

        verify(proxyManager).stopProxy(relayKeyA);
        verify(proxyManager, never()).stopProxy(relayKeyB);
        assertTrue(rawInstances.get(accountA + "/us-east-1::shared-db").isEmpty());
        assertTrue(rawInstances.get(accountB + "/us-east-1::shared-db").isPresent());
    }

    @Test
    void sameNamedInstancesAndClustersAreIsolatedByRegion() {
        when(config.services().rds().mock()).thenReturn(true);
        String accountId = "123456789012";
        InMemoryStorage<String, DbInstance> rawInstances = new InMemoryStorage<>();
        InMemoryStorage<String, DbCluster> rawClusters = new InMemoryStorage<>();
        RdsService service = new RdsService(
                containerManager, proxyManager, ec2Service, regionResolver, config,
                new AccountAwareStorageBackend<>(rawInstances, null, accountId),
                new AccountAwareStorageBackend<>(rawClusters, null, accountId),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());

        DbInstance eastInstance = service.createDbInstance(
                "shared", "postgres", "16.3", "admin", "east-secret", "app",
                "db.t3.micro", 20, false, null, null, null, null, false,
                false, null, Map.of(), List.of(), "us-east-1");
        DbInstance westInstance = service.createDbInstance(
                "shared", "postgres", "16.3", "admin", "west-secret", "app",
                "db.t3.micro", 20, false, null, null, null, null, false,
                false, null, Map.of(), List.of(), "us-west-2");
        DbCluster eastCluster = service.createDbCluster(
                "shared", "aurora-postgresql", "16.3", "admin", "east-cluster",
                "app", false, null, null, null, false, "us-east-1");
        DbCluster westCluster = service.createDbCluster(
                "shared", "aurora-postgresql", "16.3", "admin", "west-cluster",
                "app", false, null, null, null, false, "us-west-2");

        assertEquals(eastInstance.getDbInstanceArn(),
                service.getDbInstance("shared", "us-east-1").getDbInstanceArn());
        assertEquals(westInstance.getDbInstanceArn(),
                service.getDbInstance("shared", "us-west-2").getDbInstanceArn());
        assertEquals(eastCluster.getDbClusterArn(),
                service.getDbCluster("shared", "us-east-1").getDbClusterArn());
        assertEquals(westCluster.getDbClusterArn(),
                service.getDbCluster("shared", "us-west-2").getDbClusterArn());
        assertNotEquals(eastInstance.getContainerStorageResourceId(),
                westInstance.getContainerStorageResourceId());
        assertNotEquals(eastInstance.getContainerStorageResourceId(),
                eastCluster.getContainerStorageResourceId());
        assertTrue(rawInstances.get(accountId + "/us-east-1::shared").isPresent());
        assertTrue(rawInstances.get(accountId + "/us-west-2::shared").isPresent());
        assertTrue(rawClusters.get(accountId + "/us-east-1::shared").isPresent());
        assertTrue(rawClusters.get(accountId + "/us-west-2::shared").isPresent());

        service.modifyDbInstance(
                "shared", "east-updated", null, null, List.of(), "us-east-1");
        service.modifyDbCluster(
                "shared", "east-cluster-updated", null, "us-east-1");
        service.addTagsToResource(
                eastInstance.getDbInstanceArn(), Map.of("region", "east"), "us-east-1");
        assertEquals("east-updated",
                service.getDbInstance("shared", "us-east-1").getMasterPassword());
        assertEquals("west-secret",
                service.getDbInstance("shared", "us-west-2").getMasterPassword());
        assertEquals("east-cluster-updated",
                service.getDbCluster("shared", "us-east-1").getMasterPassword());
        assertEquals("west-cluster",
                service.getDbCluster("shared", "us-west-2").getMasterPassword());
        assertEquals(Map.of("region", "east"),
                service.listTagsForResource(eastInstance.getDbInstanceArn(), "us-east-1"));
        assertEquals(Map.of(),
                service.listTagsForResource(westInstance.getDbInstanceArn(), "us-west-2"));

        service.deleteDbInstance("shared", "us-east-1");
        service.deleteDbCluster("shared", "us-east-1");
        assertThrows(AwsException.class,
                () -> service.getDbInstance("shared", "us-east-1"));
        assertThrows(AwsException.class,
                () -> service.getDbCluster("shared", "us-east-1"));
        assertEquals(westInstance.getDbInstanceArn(),
                service.getDbInstance("shared", "us-west-2").getDbInstanceArn());
        assertEquals(westCluster.getDbClusterArn(),
                service.getDbCluster("shared", "us-west-2").getDbClusterArn());
    }

    @Test
    void proxyRegistrationCannotClaimForeignLegacyTarget() {
        when(config.services().rds().mock()).thenReturn(true);
        String currentAccount = "123456789012";
        String foreignAccount = "222222222222";
        InMemoryStorage<String, DbCluster> rawClusters = new InMemoryStorage<>();
        rawClusters.put("cluster1", persistedCluster(foreignAccount, "secret", 7000));
        AccountAwareStorageBackend<DbCluster> clusters =
                new AccountAwareStorageBackend<>(rawClusters, null, currentAccount);
        RdsService service = proxyStoreService(
                regionResolver, config,
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, currentAccount),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, currentAccount),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, currentAccount),
                clusters);
        service.createDbProxy(
                "app-proxy", "POSTGRESQL", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH,
                1800, false, Map.of(), "us-east-1");

        AwsException exception = assertThrows(AwsException.class, () ->
                service.registerDbProxyTargets(
                        "app-proxy", "default", List.of("cluster1"), List.of(),
                        0, 0, "us-east-1"));

        assertEquals("DBClusterNotFoundFault", exception.getErrorCode());
        assertTrue(rawClusters.get("cluster1").isPresent());
        assertTrue(rawClusters.get(currentAccount + "/cluster1").isEmpty());
        verify(proxyManager, never()).startProxy(
                any(), any(), any(), anyBoolean(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void foreignAccountProxyRestoreDoesNotDeriveVpcFromDefaultAccount() {
        when(config.services().rds().mock()).thenReturn(true);
        String defaultAccount = "123456789012";
        String foreignAccount = "999999999999";
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "foreign-proxy", "us-east-1", foreignAccount, "foreign", 5432);
        proxy.setVpcId(null);
        rawProxies.put(foreignAccount + "/foreign-proxy", proxy);
        RdsService service = proxyStoreService(
                regionResolver, config,
                new AccountAwareStorageBackend<>(rawProxies, null, defaultAccount),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, defaultAccount),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        DbProxy restored = rawProxies.get(
                foreignAccount + "/us-east-1::foreign-proxy").orElseThrow();
        assertNull(restored.getVpcId());
    }

    @Test
    void restorePreservesSameNameLegacyAndCanonicalProxiesAcrossRegions() {
        when(config.services().rds().mock()).thenReturn(true);
        String accountId = "123456789012";
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> rawTargetGroups = new InMemoryStorage<>();
        DbProxy east = persistedProxy(
                "shared-proxy", "us-east-1", accountId, "east", 5432);
        DbProxy west = persistedProxy(
                "shared-proxy", "us-west-2", accountId, "west", 7002);
        DbProxyTargetGroup eastTargetGroup = persistedTargetGroup(
                "shared-proxy", "us-east-1", accountId, "east");
        eastTargetGroup.setCreatedAt(east.getCreatedAt());
        eastTargetGroup.setUpdatedAt(east.getCreatedAt());
        eastTargetGroup.setTargets(List.of(new DbProxyTarget(
                "TRACKED_CLUSTER", "east-cluster",
                "arn:aws:rds:us-east-1:" + accountId + ":cluster:east-cluster",
                "localhost", 5432)));
        DbProxyTargetGroup westTargetGroup = persistedTargetGroup(
                "shared-proxy", "us-west-2", accountId, "west");
        westTargetGroup.setCreatedAt(west.getCreatedAt());
        westTargetGroup.setUpdatedAt(west.getCreatedAt());
        westTargetGroup.setTargets(List.of(new DbProxyTarget(
                "TRACKED_CLUSTER", "west-cluster",
                "arn:aws:rds:us-west-2:" + accountId + ":cluster:west-cluster",
                "localhost", 5432)));
        rawProxies.put(accountId + "/shared-proxy", east);
        rawProxies.put(accountId + "/us-west-2::shared-proxy", west);
        rawTargetGroups.put(accountId + "/shared-proxy", eastTargetGroup);
        rawTargetGroups.put(accountId + "/us-west-2::shared-proxy", westTargetGroup);
        RdsService service = proxyStoreService(
                regionResolver, config,
                new AccountAwareStorageBackend<>(rawProxies, null, accountId),
                new AccountAwareStorageBackend<>(rawTargetGroups, null, accountId),
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        assertEquals("prx-east", rawProxies.get(
                accountId + "/us-east-1::shared-proxy").orElseThrow().getDbProxyResourceId());
        assertEquals("prx-west", rawProxies.get(
                accountId + "/us-west-2::shared-proxy").orElseThrow().getDbProxyResourceId());
        assertEquals("east-cluster", rawTargetGroups.get(
                accountId + "/us-east-1::shared-proxy").orElseThrow()
                .getTargets().getFirst().getRdsResourceId());
        assertEquals("west-cluster", rawTargetGroups.get(
                accountId + "/us-west-2::shared-proxy").orElseThrow()
                .getTargets().getFirst().getRdsResourceId());
        assertTrue(rawProxies.get(accountId + "/shared-proxy").isEmpty());
        assertTrue(rawTargetGroups.get(accountId + "/shared-proxy").isEmpty());
    }

    @Test
    void failedCrossEngineRestoreKeepsProxyPortReserved() {
        InMemoryStorage<String, DbCluster> clusters = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbCluster cluster = persistedCluster("123456789012", "secret", 7000);
        clusters.put("cluster1", cluster);
        DbProxy proxy = persistedProxy(
                "mysql-proxy", "us-east-1", "123456789012", "mysql", 3306);
        proxy.setEngineFamily("MYSQL");
        proxies.put("us-east-1::mysql-proxy", proxy);
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "mysql-proxy", "us-east-1", "123456789012", "mysql");
        targetGroup.setCreatedAt(proxy.getCreatedAt());
        targetGroup.setUpdatedAt(proxy.getCreatedAt());
        targetGroup.setTargets(List.of(new DbProxyTarget(
                "TRACKED_CLUSTER", "cluster1", cluster.getDbClusterArn(), "localhost", 5432)));
        targetGroups.put("us-east-1::mysql-proxy", targetGroup);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), clusters);

        service.restorePersistedRuntime();

        DbProxy failed = service.getDbProxy("mysql-proxy", "us-east-1");
        assertEquals("insufficient-resource-limits", failed.getStatus());
        verify(proxyManager, never()).startProxy(
                eq("db-proxy:" + proxy.getDbProxyArn()), any(), any(), anyBoolean(), anyInt(),
                any(), anyInt(), any(), any(), any(), any(), any(), any(),
                eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));

        DbProxy another = service.createDbProxy(
                "another-proxy", "MYSQL", true, false, "NONE", PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, 1800, false, Map.of(), "us-east-1");
        assertNotEquals(failed.getProxyPort(), another.getProxyPort());

        service.deregisterDbProxyTargets(
                "mysql-proxy", "default", List.of("cluster1"), List.of());
        service.createDbInstance(
                "mysql-db", "mysql", "8.0", "admin", "secret", "app",
                "db.t3.micro", 20, false, null, null, null);
        service.registerDbProxyTargets(
                "mysql-proxy", "default", List.of(), List.of("mysql-db"), 0, 0);

        assertEquals("available",
                service.getDbProxy("mysql-proxy", "us-east-1").getStatus());
        verify(proxyManager).startProxy(
                eq("db-proxy:" + proxy.getDbProxyArn()),
                eq("arn:aws:rds:us-east-1:123456789012:db:mysql-db"),
                eq(DatabaseEngine.MYSQL), anyBoolean(), eq(failed.getProxyPort()), any(), anyInt(),
                any(), any(), any(), any(), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
    }

    @Test
    void restoreProxyWithoutTargetsRecoversAvailableStatus() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> targetGroups = new InMemoryStorage<>();
        DbProxy proxy = persistedProxy(
                "app-proxy", "us-east-1", "123456789012", "current", 5432);
        proxy.setStatus("insufficient-resource-limits");
        DbProxyTargetGroup targetGroup = persistedTargetGroup(
                "app-proxy", "us-east-1", "123456789012", "current");
        targetGroup.setCreatedAt(proxy.getCreatedAt());
        targetGroup.setUpdatedAt(proxy.getCreatedAt());
        proxies.put("us-east-1::app-proxy", proxy);
        targetGroups.put("us-east-1::app-proxy", targetGroup);
        RdsService service = proxyStoreService(
                regionResolver, config, proxies, targetGroups,
                new InMemoryStorage<>(), new InMemoryStorage<>());

        service.restorePersistedRuntime();

        assertEquals("available",
                service.getDbProxy("app-proxy", "us-east-1").getStatus());
        verify(proxyManager, never()).startProxy(
                eq("db-proxy:" + proxy.getDbProxyArn()), any(), any(), anyBoolean(), anyInt(),
                any(), anyInt(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void proxyTargetGroupRejectsUnsupportedNameCardinalityAndEngine() {
        when(config.services().rds().mock()).thenReturn(true);
        rdsService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null);
        rdsService.createDbProxy("mysql-proxy", "MYSQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());

        AwsException missingGroup = assertThrows(AwsException.class, () ->
                rdsService.describeDbProxyTargets("mysql-proxy", "other"));
        assertEquals("DBProxyTargetGroupNotFoundFault", missingGroup.getErrorCode());

        AwsException multiple = assertThrows(AwsException.class, () ->
                rdsService.registerDbProxyTargets("mysql-proxy", "default",
                        List.of("cluster1", "cluster2"), List.of(), 0, 0));
        assertEquals("InvalidParameterCombination", multiple.getErrorCode());

        AwsException mismatch = assertThrows(AwsException.class, () ->
                rdsService.registerDbProxyTargets("mysql-proxy", "default",
                        List.of("cluster1"), List.of(), 0, 0));
        assertEquals("InvalidParameterValue", mismatch.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void restorePersistedRuntimeReArmsDbProxyRelayAcrossRestart(boolean enableDsql) {
        StorageBackend<String, DbInstance> instances = new InMemoryStorage<>();
        StorageBackend<String, DbCluster> clusters = new InMemoryStorage<>();
        StorageBackend<String, DbParameterGroup> parameterGroups = new InMemoryStorage<>();
        StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups = new InMemoryStorage<>();
        StorageBackend<String, DbSubnetGroup> subnetGroups = new InMemoryStorage<>();
        // Shared across the two RdsService instances: this is what persists a proxy over a "restart".
        StorageBackend<String, DbProxy> proxies = new InMemoryStorage<>();
        StorageBackend<String, DbProxyTargetGroup> proxyTargetGroups = new InMemoryStorage<>();

        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("initial-container", "cluster1", "localhost", 5432));

        RdsService initialService = new RdsService(containerManager, proxyManager, ec2Service,
                regionResolver, config, instances, clusters, parameterGroups, clusterParameterGroups,
                subnetGroups, null, null, proxies, proxyTargetGroups);
        initialService.createDbCluster("cluster1", "aurora-postgresql", "16.3",
                "admin", "secret", "app", false, null);
        initialService.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of(), PROXY_AUTH, Map.of());
        initialService.registerDbProxyTargets("app-proxy", null, List.of("cluster1"), List.of(), 0, 0);

        if (enableDsql) {
            configureDsqlPort(5432, true, false);
        }

        RdsContainerManager restoredContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager restoredProxyManager = mock(RdsProxyManager.class);
        when(restoredContainerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("restored-container", "cluster1", "127.0.0.1", 15432));

        RdsService restoredService = new RdsService(restoredContainerManager, restoredProxyManager, ec2Service,
                regionResolver, config, instances, clusters, parameterGroups, clusterParameterGroups,
                subnetGroups, null, null, proxies, proxyTargetGroups);
        restoredService.restorePersistedRuntime();

        // The proxy survives the restart and its relay is re-armed against the restored backend.
        DbProxy restored = restoredService.getDbProxy("app-proxy");
        assertEquals("app-proxy", restored.getDbProxyName());
        assertEquals(enableDsql ? 7001 : 5432, restored.getProxyPort());
        assertEquals(restored.getEndpointHost(), restored.getEndpoint());
        assertEquals(restored.getProxyPort(), proxies.get("us-east-1::app-proxy").orElseThrow().getProxyPort());

        verify(restoredProxyManager).startProxy(eq("db-proxy:" + restored.getDbProxyArn()),
                eq("arn:aws:rds:us-east-1:123456789012:cluster:cluster1"),
                eq(DatabaseEngine.POSTGRES), eq(false), anyInt(), eq("127.0.0.1"), eq(15432), any(),
                eq("admin"), eq("secret"), eq("app"), any(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
    }

    @Test
    void restoreDbProxyAuthCallbackKeepsTheTargetAccount() {
        String defaultAccount = "123456789012";
        String targetAccount = "999999999999";
        InMemoryStorage<String, DbInstance> rawInstances = new InMemoryStorage<>();
        InMemoryStorage<String, DbCluster> rawClusters = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxy> rawProxies = new InMemoryStorage<>();
        InMemoryStorage<String, DbProxyTargetGroup> rawTargetGroups = new InMemoryStorage<>();

        // A same-named default-account cluster makes an account-blind callback observably wrong.
        DbCluster defaultCluster = persistedCluster(
                defaultAccount, "default-secret", 7000);
        defaultCluster.setContainerStorageResourceId("cluster-DEFAULT");
        defaultCluster.setDockerVolumeName("floci-rds-default-cluster");
        DbCluster targetCluster = persistedCluster(
                targetAccount, "target-secret", 7001);
        targetCluster.setContainerStorageResourceId("cluster-TARGET");
        targetCluster.setDockerVolumeName("floci-rds-target-cluster");
        rawClusters.put(defaultAccount + "/cluster1", defaultCluster);
        rawClusters.put(targetAccount + "/cluster1", targetCluster);

        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName("app-proxy");
        proxy.setDbProxyArn("arn:aws:rds:us-east-1:" + targetAccount + ":db-proxy:prx-abc");
        proxy.setDbProxyResourceId("prx-abc");
        proxy.setEngineFamily("POSTGRESQL");
        proxy.setProxyPort(5432);
        proxy.setEndpointHost("stale-host");
        proxy.setStatus("available");
        Instant proxyCreatedAt = Instant.now();
        proxy.setCreatedAt(proxyCreatedAt);
        rawProxies.put(targetAccount + "/app-proxy", proxy);

        DbProxyTargetGroup targetGroup = new DbProxyTargetGroup();
        targetGroup.setDbProxyName("app-proxy");
        targetGroup.setTargetGroupName("default");
        targetGroup.setTargetGroupArn("arn:aws:rds:us-east-1:" + targetAccount
                + ":target-group:prx-tg-abc");
        targetGroup.setCreatedAt(proxyCreatedAt);
        targetGroup.setUpdatedAt(proxyCreatedAt);
        targetGroup.setTargets(List.of(new DbProxyTarget("TRACKED_CLUSTER", "cluster1",
                "arn:aws:rds:us-east-1:" + targetAccount + ":cluster:cluster1",
                "stale-host", 5432)));
        rawTargetGroups.put(targetAccount + "/app-proxy", targetGroup);

        RdsContainerManager restoredContainerManager = mock(RdsContainerManager.class);
        RdsProxyManager restoredProxyManager = mock(RdsProxyManager.class);
        when(restoredContainerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RdsContainerHandle("restored-container", "cluster1",
                        "127.0.0.1", 15432));

        RdsService restoredService = new RdsService(restoredContainerManager, restoredProxyManager,
                ec2Service, regionResolver, config,
                new AccountAwareStorageBackend<>(rawInstances, null, defaultAccount),
                new AccountAwareStorageBackend<>(rawClusters, null, defaultAccount),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, defaultAccount),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, defaultAccount),
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, defaultAccount),
                null, null,
                new AccountAwareStorageBackend<>(rawProxies, null, defaultAccount),
                new AccountAwareStorageBackend<>(rawTargetGroups, null, defaultAccount));

        restoredService.restorePersistedRuntime();

        ArgumentCaptor<RdsAuthProxy.MasterPasswordCheck> validator =
                ArgumentCaptor.forClass(RdsAuthProxy.MasterPasswordCheck.class);
        verify(restoredProxyManager).startProxy(eq("db-proxy:" + proxy.getDbProxyArn()),
                eq("arn:aws:rds:us-east-1:" + targetAccount + ":cluster:cluster1"),
                eq(DatabaseEngine.POSTGRES), eq(false), eq(5432), eq("127.0.0.1"), eq(15432), any(), eq("admin"),
                eq("target-secret"), eq("app"), validator.capture(), any(), eq(RdsAuthProxy.EndpointKind.STANDARD_DB_PROXY));
        assertTrue(validator.getValue().validate("admin", "target-secret"));
        assertFalse(validator.getValue().validate("admin", "default-secret"));
        assertTrue(rawProxies.get(targetAccount + "/us-east-1::app-proxy").isPresent());
        assertTrue(rawTargetGroups.get(targetAccount + "/us-east-1::app-proxy").isPresent());
        assertTrue(rawProxies.get(targetAccount + "/app-proxy").isEmpty());
        assertTrue(rawTargetGroups.get(targetAccount + "/app-proxy").isEmpty());
    }

    // ── Option Groups ─────────────────────────────────────────────────────────

    @Test
    void createOptionGroupReturnsArnAndNoOptions() {
        OptionGroup group = rdsService.createOptionGroup(
                "og1", "mysql", "8.0", "my option group");

        assertEquals("og1", group.getOptionGroupName());
        assertEquals("mysql", group.getEngineName());
        assertEquals("8.0", group.getMajorEngineVersion());
        assertEquals("my option group", group.getOptionGroupDescription());
        assertEquals("arn:aws:rds:us-east-1:123456789012:og:og1", group.getOptionGroupArn());
        assertTrue(group.isAllowsVpcAndNonVpcInstanceMemberships());
        assertTrue(group.getOptions().isEmpty());
    }

    @Test
    void createOptionGroupRejectsDuplicateName() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "first");

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.createOptionGroup("og1", "mysql", "8.0", "second"));

        assertEquals("OptionGroupAlreadyExistsFault", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
    }

    @Test
    void createOptionGroupCannotShadowAManagedDefaultName() {
        // A default group's name contains ':', which the AWS name constraint forbids, so the
        // name check rejects it before the already-exists check can ever be reached.
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.createOptionGroup(
                        "default:mysql-8-0", "mysql", "8.0", "shadowing a default"));

        assertEquals("InvalidParameterValue", exception.getErrorCode());
        assertEquals("mysql", rdsService.getOptionGroup("default:mysql-8-0").getEngineName());
    }

    @Test
    void createOptionGroupRejectsUnknownEngine() {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.createOptionGroup("og1", "cassandra", "5.0", "nope"));

        assertEquals("InvalidParameterValue", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
    }

    @ParameterizedTest
    @CsvSource({
            "1og",              // must start with a letter
            "-og",              // must start with a letter
            "og-",              // can't end with a hyphen
            "og--1",            // can't contain two consecutive hyphens
            "og_1",             // only letters, numbers and hyphens
            "og name"           // only letters, numbers and hyphens
    })
    void createOptionGroupRejectsNamesThatViolateAwsConstraints(String name) {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.createOptionGroup(name, "mysql", "8.0", "bad name"));

        assertEquals("InvalidParameterValue", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
    }

    @Test
    void createOptionGroupRejectsNameLongerThan255Characters() {
        String name = "o" + "g".repeat(255);

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.createOptionGroup(name, "mysql", "8.0", "too long"));

        assertEquals("InvalidParameterValue", exception.getErrorCode());
    }

    @Test
    void createOptionGroupAcceptsHyphenatedAlphanumericName() {
        OptionGroup group = rdsService.createOptionGroup(
                "my-og-1", "mysql", "8.0", "valid name");

        assertEquals("my-og-1", group.getOptionGroupName());
    }

    @Test
    void getOptionGroupThrowsOptionGroupNotFoundFaultForUnknownName() {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.getOptionGroup("missing"));

        assertEquals("OptionGroupNotFoundFault", exception.getErrorCode());
        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void listOptionGroupsAlwaysIncludesManagedDefaults() {
        List<String> names = rdsService.listOptionGroups(null, null, null).stream()
                .map(OptionGroup::getOptionGroupName)
                .toList();

        assertTrue(names.contains("default:mysql-8-0"), names.toString());
        assertTrue(names.contains("default:postgres-16"), names.toString());
        assertTrue(names.contains("default:mariadb-11-4"), names.toString());
    }

    @Test
    void listOptionGroupsIncludesCreatedGroupsAlongsideDefaults() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");

        List<String> names = rdsService.listOptionGroups(null, null, null).stream()
                .map(OptionGroup::getOptionGroupName)
                .toList();

        assertTrue(names.contains("og1"), names.toString());
        assertTrue(names.contains("default:mysql-8-0"), names.toString());
    }

    @Test
    void listOptionGroupsFiltersByEngineName() {
        rdsService.createOptionGroup("og-oracle", "oracle-ee", "19", "oracle");

        Collection<OptionGroup> groups = rdsService.listOptionGroups(null, "oracle-ee", null);

        assertFalse(groups.isEmpty());
        assertTrue(groups.stream().allMatch(group -> "oracle-ee".equals(group.getEngineName())));
        assertTrue(groups.stream()
                .anyMatch(group -> "og-oracle".equals(group.getOptionGroupName())));
    }

    @Test
    void listOptionGroupsFiltersByMajorEngineVersion() {
        Collection<OptionGroup> groups = rdsService.listOptionGroups(null, "mysql", "8.4");

        assertEquals(1, groups.size());
        assertEquals("default:mysql-8-4", groups.iterator().next().getOptionGroupName());
    }

    @Test
    void listOptionGroupsRejectsMajorEngineVersionWithoutEngineName() {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.listOptionGroups(null, null, "8.0"));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
    }

    @Test
    void listOptionGroupsByUnknownNameThrowsInsteadOfReturningEmptyList() {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.listOptionGroups("missing", null, null));

        assertEquals("OptionGroupNotFoundFault", exception.getErrorCode());
        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void listOptionGroupsByNameResolvesManagedDefault() {
        Collection<OptionGroup> groups =
                rdsService.listOptionGroups("default:postgres-16", null, null);

        assertEquals(1, groups.size());
        OptionGroup group = groups.iterator().next();
        assertEquals("postgres", group.getEngineName());
        assertEquals("16", group.getMajorEngineVersion());
    }

    @Test
    void modifyOptionGroupAddsOptions() {
        rdsService.createOptionGroup("og1", "mariadb", "11.4", "mine");
        OptionGroupOption option = new OptionGroupOption("MARIADB_AUDIT_PLUGIN");
        option.setPort(11211);
        option.setOptionSettings(new LinkedHashMap<>(
                Map.of("SERVER_AUDIT_EVENTS", "CONNECT")));
        option.setVpcSecurityGroupMemberships(List.of("sg-123"));

        OptionGroup group = rdsService.modifyOptionGroup("og1", List.of(option), List.of());

        assertEquals(1, group.getOptions().size());
        OptionGroupOption stored = group.getOptions().getFirst();
        assertEquals("MARIADB_AUDIT_PLUGIN", stored.getOptionName());
        assertEquals(11211, stored.getPort());
        assertEquals("CONNECT", stored.getOptionSettings().get("SERVER_AUDIT_EVENTS"));
        assertEquals(List.of("sg-123"), stored.getVpcSecurityGroupMemberships());
        assertEquals(1, rdsService.getOptionGroup("og1").getOptions().size());
    }

    @Test
    void modifyOptionGroupUpdatesAnExistingOptionInPlace() {
        rdsService.createOptionGroup("og1", "mariadb", "11.4", "mine");
        OptionGroupOption first = new OptionGroupOption("MARIADB_AUDIT_PLUGIN");
        first.setOptionSettings(new LinkedHashMap<>(
                Map.of("SERVER_AUDIT_EVENTS", "CONNECT")));
        rdsService.modifyOptionGroup("og1", List.of(first), List.of());

        OptionGroupOption update = new OptionGroupOption("MARIADB_AUDIT_PLUGIN");
        update.setOptionSettings(new LinkedHashMap<>(
                Map.of("SERVER_AUDIT_EVENTS", "CONNECT,QUERY")));
        OptionGroup group = rdsService.modifyOptionGroup("og1", List.of(update), List.of());

        assertEquals(1, group.getOptions().size());
        assertEquals("CONNECT,QUERY",
                group.getOptions().getFirst().getOptionSettings().get("SERVER_AUDIT_EVENTS"));
    }

    @Test
    void modifyOptionGroupRemovesOptions() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");
        rdsService.modifyOptionGroup(
                "og1", List.of(new OptionGroupOption("MEMCACHED")), List.of());

        OptionGroup group = rdsService.modifyOptionGroup("og1", List.of(), List.of("MEMCACHED"));

        assertTrue(group.getOptions().isEmpty());
        assertTrue(rdsService.getOptionGroup("og1").getOptions().isEmpty());
    }

    @Test
    void modifyOptionGroupThrowsForUnknownGroup() {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.modifyOptionGroup("missing", List.of(), List.of()));

        assertEquals("OptionGroupNotFoundFault", exception.getErrorCode());
        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void modifyOptionGroupRejectsManagedDefault() {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.modifyOptionGroup("default:mysql-8-0",
                        List.of(new OptionGroupOption("MEMCACHED")), List.of()));

        assertEquals("InvalidOptionGroupStateFault", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
    }

    @Test
    void deleteOptionGroupRemovesTheGroup() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");

        rdsService.deleteOptionGroup("og1");

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.getOptionGroup("og1"));
        assertEquals("OptionGroupNotFoundFault", exception.getErrorCode());
    }

    @Test
    void deleteOptionGroupThrowsForUnknownGroup() {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.deleteOptionGroup("missing"));

        assertEquals("OptionGroupNotFoundFault", exception.getErrorCode());
        assertEquals(404, exception.getHttpStatus());
    }

    @Test
    void deleteOptionGroupRejectsManagedDefault() {
        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.deleteOptionGroup("default:mysql-8-0"));

        assertEquals("InvalidOptionGroupStateFault", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
    }

    @Test
    void deleteOptionGroupRejectsGroupStillAttachedToAnInstance() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");
        createInstanceWithOptionGroup("mydb", "mysql", "8.0", "og1");

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.deleteOptionGroup("og1"));

        assertEquals("InvalidOptionGroupStateFault", exception.getErrorCode());
        assertEquals(400, exception.getHttpStatus());
    }

    @Test
    void optionGroupsAreScopedByRegion() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine", Map.of(), "us-east-1");

        AwsException exception = assertThrows(AwsException.class,
                () -> rdsService.getOptionGroup("og1", "eu-west-1"));

        assertEquals("OptionGroupNotFoundFault", exception.getErrorCode());
        assertEquals("arn:aws:rds:us-east-1:123456789012:og:og1",
                rdsService.getOptionGroup("og1", "us-east-1").getOptionGroupArn());
    }

    @Test
    void createDbInstanceStoresAttachedOptionGroup() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");

        DbInstance instance = createInstanceWithOptionGroup("mydb", "mysql", "8.0", "og1");

        assertEquals("og1", instance.getOptionGroupName());
        assertEquals("og1", rdsService.getDbInstance("mydb").getOptionGroupName());
    }

    @Test
    void createDbInstanceRejectsUnknownOptionGroup() {
        AwsException exception = assertThrows(AwsException.class,
                () -> createInstanceWithOptionGroup("mydb", "mysql", "8.0", "missing"));

        assertEquals("OptionGroupNotFoundFault", exception.getErrorCode());
    }

    @Test
    void createDbInstanceRejectsOptionGroupForAnotherEngine() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");

        AwsException exception = assertThrows(AwsException.class,
                () -> createInstanceWithOptionGroup("mydb", "postgres", "16.3", "og1"));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
    }

    @Test
    void createDbInstanceRejectsOptionGroupForAnotherMajorEngineVersion() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");

        AwsException exception = assertThrows(AwsException.class,
                () -> createInstanceWithOptionGroup("mydb", "mysql", "8.4.3", "og1"));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
    }

    @Test
    void createDbInstanceRejectsPostgresOptionGroupForAnotherMajorEngineVersion() {
        rdsService.createOptionGroup("og1", "postgres", "13", "mine");

        AwsException exception = assertThrows(AwsException.class,
                () -> createInstanceWithOptionGroup("mydb", "postgres", "16.3", "og1"));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
    }

    @Test
    void createDbInstanceAcceptsOptionGroupMatchingTheInstanceMajorEngineVersion() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");

        DbInstance instance = createInstanceWithOptionGroup("mydb", "mysql", "8.0.36", "og1");

        assertEquals("og1", instance.getOptionGroupName());
    }

    @Test
    void createDbInstanceAcceptsPostgresOptionGroupRegardlessOfTheMinorVersion() {
        rdsService.createOptionGroup("og1", "postgres", "16", "mine");

        DbInstance instance = createInstanceWithOptionGroup("mydb", "postgres", "16.3", "og1");

        assertEquals("og1", instance.getOptionGroupName());
    }

    @Test
    void createDbInstanceAcceptsManagedDefaultOptionGroup() {
        DbInstance instance =
                createInstanceWithOptionGroup("mydb", "mysql", "8.0", "default:mysql-8-0");

        assertEquals("default:mysql-8-0", instance.getOptionGroupName());
    }

    @Test
    void optionGroupIsTaggableByArn() {
        OptionGroup group = rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");

        rdsService.addTagsToResource(group.getOptionGroupArn(), Map.of("env", "dev"));

        assertEquals(Map.of("env", "dev"),
                rdsService.listTagsForResource(group.getOptionGroupArn()));
    }

    @Test
    void defaultOptionGroupCannotBeTagged() {
        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.addTagsToResource(
                        "arn:aws:rds:us-east-1:123456789012:og:default:mysql-8-0",
                        Map.of("env", "dev")));

        assertEquals("InvalidOptionGroupStateFault", exception.getErrorCode());
    }

    @Test
    void modifyDbInstanceAttachesOptionGroup() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");
        createInstanceWithOptionGroup("mydb", "mysql", "8.0", null);

        DbInstance modified = rdsService.modifyDbInstance(
                "mydb", null, null, null, List.of(), "og1", "us-east-1");

        assertEquals("og1", modified.getOptionGroupName());
        assertEquals("og1", rdsService.getDbInstance("mydb").getOptionGroupName());
    }

    @Test
    void modifyDbInstanceRejectsOptionGroupForAnotherEngine() {
        rdsService.createOptionGroup("og1", "postgres", "16", "mine");
        createInstanceWithOptionGroup("mydb", "mysql", "8.0", null);

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance(
                        "mydb", null, null, null, List.of(), "og1", "us-east-1"));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
    }

    @Test
    void modifyDbInstanceRejectsOptionGroupForAnotherMajorEngineVersion() {
        rdsService.createOptionGroup("og1", "mysql", "8.4", "mine");
        createInstanceWithOptionGroup("mydb", "mysql", "8.0.36", null);

        AwsException exception = assertThrows(AwsException.class, () ->
                rdsService.modifyDbInstance(
                        "mydb", null, null, null, List.of(), "og1", "us-east-1"));

        assertEquals("InvalidParameterCombination", exception.getErrorCode());
    }

    @Test
    void modifyDbInstanceAcceptsOptionGroupMatchingTheInstanceMajorEngineVersion() {
        rdsService.createOptionGroup("og1", "mysql", "8.0", "mine");
        createInstanceWithOptionGroup("mydb", "mysql", "8.0.36", null);

        DbInstance modified = rdsService.modifyDbInstance(
                "mydb", null, null, null, List.of(), "og1", "us-east-1");

        assertEquals("og1", modified.getOptionGroupName());
    }

    @Test
    void refreshRuntimeHealthMarksDeadContainerFailedAndStopsProxy() {
        when(rdsConfig.mock()).thenReturn(false);
        when(containerManager.probeContainer("cont-id")).thenReturn(ContainerLiveness.NOT_RUNNING);
        DbInstance instance = rdsService.createDbInstance(
                "dead-db", "postgres", "16", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false,
                null, Map.of(), List.of(), null, null, true);

        DbInstance refreshed = rdsService.refreshDbInstanceRuntimeHealth(instance);

        assertEquals(DbInstanceStatus.FAILED, refreshed.getStatus());
        verify(proxyManager).stopProxy("rds-resource:" + refreshed.getDbInstanceArn());
        List<RdsEvent> events = rdsService.describeEvents("us-east-1", "dead-db", "db-instance", null, null, 60);
        assertEquals(1, events.size());
        assertEquals(List.of("availability"), events.getFirst().eventCategories());
        assertEquals(refreshed.getDbInstanceArn(), events.getFirst().sourceArn());

        // Repeated health reads do not duplicate the transition event.
        rdsService.refreshDbInstanceRuntimeHealth(refreshed);
        assertEquals(1, rdsService.describeEvents("us-east-1", "dead-db", "db-instance", null, null, 60).size());
    }

    @Test
    void refreshRuntimeHealthKeepsAvailableStatusWhenLivenessProbeFails() {
        when(rdsConfig.mock()).thenReturn(false);
        when(containerManager.probeContainer("cont-id")).thenReturn(ContainerLiveness.UNKNOWN);
        DbInstance instance = rdsService.createDbInstance(
                "blip-db", "postgres", "16", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false,
                null, Map.of(), List.of(), null, null, true);

        DbInstance refreshed = rdsService.refreshDbInstanceRuntimeHealth(instance);

        assertEquals(DbInstanceStatus.AVAILABLE, refreshed.getStatus());
        verify(proxyManager, never()).stopProxy("rds-resource:" + refreshed.getDbInstanceArn());
        assertTrue(rdsService.describeEvents("us-east-1", "blip-db", "db-instance", null, null, 60).isEmpty());
    }

    @Test
    void refreshRuntimeHealthReprobesAfterAFailedProbeAndActsOnTheNextDefiniteAnswer() {
        when(rdsConfig.mock()).thenReturn(false);
        when(containerManager.probeContainer("cont-id"))
                .thenReturn(ContainerLiveness.UNKNOWN, ContainerLiveness.NOT_RUNNING);
        DbInstance instance = rdsService.createDbInstance(
                "recover-db", "postgres", "16", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false,
                null, Map.of(), List.of(), null, null, true);
        String proxyKey = "rds-resource:" + instance.getDbInstanceArn();

        DbInstance afterBlip = rdsService.refreshDbInstanceRuntimeHealth(instance);
        assertEquals(DbInstanceStatus.AVAILABLE, afterBlip.getStatus());
        verify(proxyManager, never()).stopProxy(proxyKey);

        DbInstance afterDefiniteAnswer = rdsService.refreshDbInstanceRuntimeHealth(afterBlip);
        assertEquals(DbInstanceStatus.FAILED, afterDefiniteAnswer.getStatus());
        verify(proxyManager).stopProxy(proxyKey);
        verify(containerManager, times(2)).probeContainer("cont-id");
        assertEquals(1, rdsService.describeEvents("us-east-1", "recover-db", "db-instance", null, null, 60).size());
    }

    @Test
    void describeEventsPrunesEventsOlderThanFourteenDays() throws Exception {
        InMemoryStorage<String, RdsEvent> eventStore = new InMemoryStorage<>();
        Field eventsField = RdsService.class.getDeclaredField("events");
        eventsField.setAccessible(true);
        eventsField.set(rdsService, eventStore);
        Instant now = Instant.now();
        RdsEvent expired = new RdsEvent("expired", "old-db", "db-instance", "old",
                List.of("availability"), now.minus(Duration.ofDays(15)), "old-arn");
        RdsEvent retained = new RdsEvent("retained", "recent-db", "db-instance", "recent",
                List.of("availability"), now.minus(Duration.ofDays(13)), "recent-arn");
        eventStore.put(expired.id(), expired);
        eventStore.put(retained.id(), retained);

        List<RdsEvent> result = rdsService.describeEvents(
                "us-east-1", null, null, now.minus(Duration.ofDays(20)), now.plusSeconds(1), null);

        assertEquals(List.of(retained), result);
        assertTrue(eventStore.get("retained").isPresent());
        assertTrue(eventStore.get("expired").isEmpty());
    }

    @Test
    void describeEventsListsOnlyTheRequestRegionsEvents() throws Exception {
        InMemoryStorage<String, RdsEvent> eventStore = new InMemoryStorage<>();
        Field eventsField = RdsService.class.getDeclaredField("events");
        eventsField.setAccessible(true);
        eventsField.set(rdsService, eventStore);
        Instant now = Instant.now();
        RdsEvent east = new RdsEvent("east", "db-east", "db-instance", "created", List.of("creation"),
                now.minusSeconds(60), "arn:aws:rds:us-east-1:123456789012:db:db-east");
        RdsEvent west = new RdsEvent("west", "db-west", "db-instance", "created", List.of("creation"),
                now.minusSeconds(60), "arn:aws:rds:eu-west-1:123456789012:db:db-west");
        eventStore.put(east.id(), east);
        eventStore.put(west.id(), west);

        assertEquals(List.of(east), rdsService.describeEvents("us-east-1", null, null, null, null, null));
        assertEquals(List.of(west), rdsService.describeEvents("eu-west-1", null, null, null, null, null));
    }

    /** It used to be of every Region that asked: the Region asking was the fallback it was compared with. */
    @ParameterizedTest
    @ValueSource(strings = {"not-an-arn", "arn:aws:rds:eu-west-1:123456789012", "arn:aws:rds::123456789012:db:db-x"})
    void anEventWhoseSourceArnNamesNoRegionIsOfTheDefaultRegionOnly(String sourceArn) throws Exception {
        InMemoryStorage<String, RdsEvent> eventStore = new InMemoryStorage<>();
        Field eventsField = RdsService.class.getDeclaredField("events");
        eventsField.setAccessible(true);
        eventsField.set(rdsService, eventStore);
        Instant now = Instant.now();
        RdsEvent malformed = new RdsEvent("malformed", "db-x", "db-instance", "created", List.of("creation"),
                now.minusSeconds(60), sourceArn);
        RdsEvent sourceless = new RdsEvent("sourceless", "db-y", "db-instance", "created", List.of("creation"),
                now.minusSeconds(30), null);
        eventStore.put(malformed.id(), malformed);
        eventStore.put(sourceless.id(), sourceless);

        assertEquals(List.of(malformed, sourceless),
                rdsService.describeEvents("us-east-1", null, null, null, null, null));
        assertEquals(List.of(sourceless), rdsService.describeEvents("eu-west-1", null, null, null, null, null));
        assertEquals(List.of(sourceless), rdsService.describeEvents("ap-south-1", null, null, null, null, null));
    }

    @Test
    void optionGroupsUseTheInjectedAccountAwareStorage() {
        String accountId = "123456789012";
        InMemoryStorage<String, OptionGroup> rawOptionGroups = new InMemoryStorage<>();
        RdsService service = optionGroupStoreService(regionResolver,
                new AccountAwareStorageBackend<>(rawOptionGroups, null, accountId));

        service.createOptionGroup("og1", "mysql", "8.0", "mine", Map.of(), "us-east-1");

        assertTrue(rawOptionGroups.get(accountId + "/us-east-1::og1").isPresent());
    }

    @Test
    void sameNamedOptionGroupsInDifferentAccountsAreIsolated() {
        String accountA = "111111111111";
        String accountB = "222222222222";
        InMemoryStorage<String, OptionGroup> rawOptionGroups = new InMemoryStorage<>();
        RdsService serviceA = optionGroupStoreService(
                new RegionResolver("us-east-1", accountA),
                new AccountAwareStorageBackend<>(rawOptionGroups, null, accountA));
        RdsService serviceB = optionGroupStoreService(
                new RegionResolver("us-east-1", accountB),
                new AccountAwareStorageBackend<>(rawOptionGroups, null, accountB));

        serviceA.createOptionGroup("og1", "mysql", "8.0", "account a", Map.of(), "us-east-1");
        serviceB.createOptionGroup("og1", "postgres", "16", "account b", Map.of(), "us-east-1");
        serviceA.deleteOptionGroup("og1", "us-east-1");

        assertThrows(AwsException.class, () -> serviceA.getOptionGroup("og1", "us-east-1"));
        assertEquals("postgres", serviceB.getOptionGroup("og1", "us-east-1").getEngineName());
    }

    private RdsService optionGroupStoreService(
            RegionResolver resolver, StorageBackend<String, OptionGroup> optionGroups) {
        return new RdsService(containerManager, proxyManager, ec2Service, resolver, config,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), null, null, null,
                new InMemoryStorage<>(), new InMemoryStorage<>(), optionGroups, null, kmsService);
    }

    private DbInstance createInstanceWithOptionGroup(
            String id, String engine, String engineVersion, String optionGroupName) {
        return rdsService.createDbInstance(id, engine, engineVersion, "admin", "password",
                "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false,
                null, Map.of(), List.of(), optionGroupName, null, true);
    }

    private RdsService newService(RdsContainerManager containerManager,
                                  RdsProxyManager proxyManager,
                                  StorageBackend<String, DbInstance> instances,
                                  StorageBackend<String, DbCluster> clusters,
                                  StorageBackend<String, DbParameterGroup> parameterGroups,
                                  StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
                                  StorageBackend<String, DbSubnetGroup> subnetGroups) {
        return new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                instances, clusters, parameterGroups, clusterParameterGroups, subnetGroups,
                null, null, null, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), null, kmsService, eventPublisher, null);
    }

    private RdsService newService(RdsContainerManager containerManager,
                                  RdsProxyManager proxyManager,
                                  StorageBackend<String, DbInstance> instances,
                                  StorageBackend<String, DbCluster> clusters,
                                  StorageBackend<String, DbParameterGroup> parameterGroups,
                                  StorageBackend<String, DbClusterParameterGroup> clusterParameterGroups,
                                  SecretsManagerService secretsManager) {
        return new RdsService(containerManager, proxyManager, ec2Service, regionResolver, config,
                instances, clusters, parameterGroups, clusterParameterGroups, new InMemoryStorage<>(),
                secretsManager, null, null, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), null, kmsService, eventPublisher, null);
    }

    private RdsService proxyStoreService(
            RegionResolver resolver, EmulatorConfig serviceConfig,
            StorageBackend<String, DbProxy> proxies,
            StorageBackend<String, DbProxyTargetGroup> targetGroups,
            StorageBackend<String, DbInstance> instances,
            StorageBackend<String, DbCluster> clusters) {
        return new RdsService(containerManager, proxyManager, ec2Service, resolver, serviceConfig,
                instances, clusters, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), null, null, proxies, targetGroups);
    }

    private static DbProxy persistedProxy(
            String name, String region, String accountId, String suffix, int proxyPort) {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName(name);
        proxy.setDbProxyArn("arn:aws:rds:" + region + ":" + accountId
                + ":db-proxy:prx-" + suffix);
        proxy.setDbProxyResourceId("prx-" + suffix);
        proxy.setEngineFamily("POSTGRESQL");
        proxy.setRoleArn("arn:aws:iam::" + accountId + ":role/proxy");
        proxy.setVpcId("vpc-default");
        proxy.setVpcSubnetIds(PROXY_SUBNET_IDS);
        proxy.setAuth(PROXY_AUTH);
        proxy.setProxyPort(proxyPort);
        proxy.setEndpointHost("localhost");
        proxy.setStatus("available");
        proxy.setCreatedAt(persistedGenerationTime(suffix));
        proxy.setUpdatedAt(proxy.getCreatedAt());
        return proxy;
    }

    private static DbProxyTargetGroup persistedTargetGroup(
            String proxyName, String region, String accountId, String suffix) {
        DbProxyTargetGroup targetGroup = new DbProxyTargetGroup();
        targetGroup.setDbProxyName(proxyName);
        targetGroup.setTargetGroupName("default");
        targetGroup.setTargetGroupArn("arn:aws:rds:" + region + ":" + accountId
                + ":target-group:prx-tg-" + suffix);
        targetGroup.setDefaultTargetGroup(true);
        targetGroup.setCreatedAt(persistedGenerationTime(suffix));
        targetGroup.setUpdatedAt(targetGroup.getCreatedAt());
        return targetGroup;
    }

    private static void assertProxyTargetGroupState(
            DbProxyTargetGroup expected, DbProxyTargetGroup actual) {
        assertEquals(expected.getDbProxyName(), actual.getDbProxyName());
        assertEquals(expected.getTargetGroupName(), actual.getTargetGroupName());
        assertEquals(expected.getTargetGroupArn(), actual.getTargetGroupArn());
        assertEquals(expected.getStatus(), actual.getStatus());
        assertEquals(expected.isDefaultTargetGroup(), actual.isDefaultTargetGroup());
        assertEquals(expected.getCreatedAt(), actual.getCreatedAt());
        assertEquals(expected.getUpdatedAt(), actual.getUpdatedAt());
        assertEquals(expected.getMaxConnectionsPercent(), actual.getMaxConnectionsPercent());
        assertEquals(expected.getMaxIdleConnectionsPercent(), actual.getMaxIdleConnectionsPercent());
        assertEquals(expected.getConnectionBorrowTimeout(), actual.getConnectionBorrowTimeout());
        assertEquals(expected.getInitQuery(), actual.getInitQuery());
        assertEquals(expected.getSessionPinningFilters(), actual.getSessionPinningFilters());
        assertEquals(expected.getTargets().size(), actual.getTargets().size());
        for (int index = 0; index < expected.getTargets().size(); index++) {
            DbProxyTarget expectedTarget = expected.getTargets().get(index);
            DbProxyTarget actualTarget = actual.getTargets().get(index);
            assertEquals(expectedTarget.getType(), actualTarget.getType());
            assertEquals(expectedTarget.getRdsResourceId(), actualTarget.getRdsResourceId());
            assertEquals(expectedTarget.getTargetArn(), actualTarget.getTargetArn());
            assertEquals(expectedTarget.getEndpoint(), actualTarget.getEndpoint());
            assertEquals(expectedTarget.getPort(), actualTarget.getPort());
            assertEquals(expectedTarget.getTargetHealth(), actualTarget.getTargetHealth());
        }
    }

    private static Instant persistedGenerationTime(String suffix) {
        return Instant.ofEpochSecond(Integer.toUnsignedLong(suffix.hashCode()));
    }

    private static DbProxyAuth proxyAuthWithUserName(String userName) {
        DbProxyAuth auth = new DbProxyAuth(
                "SECRETS", PROXY_AUTH.getFirst().getSecretArn(), "DISABLED", null, null);
        auth.setUserName(userName);
        return auth;
    }

    private static List<Subnet> defaultSubnets() {
        return List.of(
                subnet(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), "vpc-default", "us-east-1a"),
                subnet(Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000"), "vpc-default", "us-east-1b"));
    }

    private static DbInstance persistedInstance(
            String instanceId, String accountId, String password, int proxyPort) {
        DbInstance instance = new DbInstance(
                instanceId, DatabaseEngine.POSTGRES, "16.3", "admin", password,
                "app", "db.t3.micro", 20, DbInstanceStatus.AVAILABLE,
                new DbEndpoint("stale-host", proxyPort), false, null, null,
                Instant.now(), proxyPort);
        instance.setDbInstanceArn(
                "arn:aws:rds:us-east-1:" + accountId + ":db:" + instanceId);
        return instance;
    }

    private static DbCluster persistedCluster(String accountId, String password, int proxyPort) {
        DbCluster cluster = new DbCluster("cluster1", DatabaseEngine.POSTGRES, "16.3",
                "admin", password, "app", DbInstanceStatus.AVAILABLE,
                new DbEndpoint("stale-host", proxyPort), new DbEndpoint("stale-host", proxyPort),
                false, List.of(), null, Instant.now(), proxyPort);
        cluster.setDbClusterArn("arn:aws:rds:us-east-1:" + accountId + ":cluster:cluster1");
        cluster.setVolumeId("volume-" + accountId);
        return cluster;
    }

    private static Subnet subnet(String subnetId, String vpcId, String availabilityZone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(subnetId);
        subnet.setVpcId(vpcId);
        subnet.setAvailabilityZone(availabilityZone);
        return subnet;
    }

    /** Makes {@code groupIds} security groups of {@code vpcId} that the mocked EC2 reports. */
    private void securityGroupsIn(String vpcId, String... groupIds) {
        for (String groupId : groupIds) {
            securityGroups.put(groupId, securityGroup(groupId, groupId, vpcId));
        }
    }

    /** Makes {@code groupId} the default security group EC2 reports for {@code vpcId} in us-east-1. */
    private void vpcDefaultGroup(String vpcId, String groupId) {
        when(ec2Service.defaultSecurityGroupOf("us-east-1", vpcId))
                .thenReturn(Optional.of(securityGroup(groupId, "default", vpcId)));
    }

    /**
     * Group sg-first in the default VPC, and beside it vpc-app with DB subnet group app-subnets, the
     * groups sg-app and sg-app-second, and the default group sg-app-default.
     */
    private void anotherVpc() {
        securityGroupsIn("vpc-default", "sg-first");
        securityGroupsIn("vpc-app", "sg-app", "sg-app-second");
        vpcDefaultGroup("vpc-app", "sg-app-default");
        List<String> subnetIds = List.of("subnet-app-a", "subnet-app-b");
        when(ec2Service.describeSubnets(eq("us-east-1"), eq(subnetIds), eq(Map.of()))).thenReturn(List.of(
                subnet("subnet-app-a", "vpc-app", "us-east-1a"), subnet("subnet-app-b", "vpc-app", "us-east-1b")));
        rdsService.createDbSubnetGroup("app-subnets", "app", subnetIds);
    }

    /** {@link #anotherVpc()}, with instance mydb in the default VPC on sg-first. */
    private void instanceBesideAnotherVpc() {
        anotherVpc();
        createInstanceWithGroups(null, List.of("sg-first"));
    }

    /** PostgreSQL instance mydb on DB subnet group {@code subnetGroup}, the default when null. */
    private DbInstance createInstanceWithGroups(String subnetGroup, List<String> groupIds) {
        return rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, subnetGroup, null, null, false, false, null,
                Map.of(), groupIds);
    }

    @Test
    void createDbSubnetGroupStoresTheTagsItIsGiven() {
        rdsService.createDbSubnetGroup("tagged", "d", List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")), "us-east-1",
                Map.of("Name", "tagged", "env", "tst"));
        String arn = "arn:aws:rds:us-east-1:123456789012:subgrp:tagged";

        assertEquals(Map.of("Name", "tagged", "env", "tst"), rdsService.listTagsForResource(arn, "us-east-1"));

        // later tag calls build on the create-time tags rather than replacing them
        rdsService.addTagsToResource(arn, Map.of("env", "stg", "extra", "yes"), "us-east-1");
        assertEquals(Map.of("Name", "tagged", "env", "stg", "extra", "yes"),
                rdsService.listTagsForResource(arn, "us-east-1"));

        // and the tags are what a restart reads back, not a side table
        assertEquals(Map.of("Name", "tagged", "env", "stg", "extra", "yes"),
                rdsService.getDbSubnetGroup("tagged", "us-east-1").getTags());
    }

    @Test
    void createDbSubnetGroupErrorNamesMissingSubnetIds() {
        String subnetA = Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000");

        AwsException ex = assertThrows(AwsException.class, () ->
                rdsService.createDbSubnetGroup("grp", "desc",
                        List.of(subnetA, "subnet-missing"), "us-east-1"));

        assertEquals("InvalidSubnet", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("subnet-missing"),
                "message should name the missing id, was: " + ex.getMessage());
        assertFalse(ex.getMessage().contains(subnetA),
                "message should not list the id that does exist, was: " + ex.getMessage());
    }

    @Test
    void createDbInstanceKeepsTheEngineNameTheRequestGave() {
        rdsService.createDbCluster("aurora", "aurora-postgresql", null, "admin", "secret99password",
                null, false, null);
        rdsService.createDbInstance("member", "aurora-postgresql", "16",
                null, null, null, "db.t3.medium",
                20, false, null, null, "aurora", null, false);
        rdsService.createDbInstance("member-2", null, "16",
                null, null, null, "db.t3.medium",
                20, false, null, null, "aurora", null, false);
        rdsService.createDbInstance("plain", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        assertEquals("aurora-postgresql", rdsService.getDbInstance("member").getEngineIdentifier());
        // a member created without Engine takes the cluster's
        assertEquals("aurora-postgresql", rdsService.getDbInstance("member-2").getEngineIdentifier());
        assertEquals("postgres", rdsService.getDbInstance("plain").getEngineIdentifier());
    }

    @Test
    void restoreGivesAPersistedAuroraMemberItsClusterEngineName() {
        // A member written by a floci that predates engineIdentifier carries only the enum, which
        // says postgres for an aurora-postgresql cluster. The cluster still knows, and the restore
        // reads it there, so the member is reported and filtered as aurora-postgresql.
        InMemoryStorage<String, DbInstance> instances = new InMemoryStorage<>();
        InMemoryStorage<String, DbCluster> clusters = new InMemoryStorage<>();
        RdsService service = newService(containerManager, proxyManager, instances, clusters,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbCluster("aurora", "aurora-postgresql", null, "admin", "secret99password",
                null, false, null);

        DbInstance legacyMember = new DbInstance();
        legacyMember.setDbInstanceIdentifier("legacy-member");
        legacyMember.setEngine(DatabaseEngine.POSTGRES);
        legacyMember.setDbClusterIdentifier("aurora");
        legacyMember.setDbInstanceArn("arn:aws:rds:us-east-1:123456789012:db:legacy-member");
        legacyMember.setStatus(DbInstanceStatus.AVAILABLE);
        instances.put("us-east-1::legacy-member", legacyMember);
        DbInstance legacyStandalone = new DbInstance();
        legacyStandalone.setDbInstanceIdentifier("legacy-plain");
        legacyStandalone.setEngine(DatabaseEngine.MARIADB);
        legacyStandalone.setDbInstanceArn("arn:aws:rds:us-east-1:123456789012:db:legacy-plain");
        legacyStandalone.setStatus(DbInstanceStatus.AVAILABLE);
        instances.put("us-east-1::legacy-plain", legacyStandalone);

        // a member of a cluster that predates the field itself: nothing certain to write, so
        // nothing is written — the enum would persist postgres for what may be Aurora
        DbCluster nameless = new DbCluster();
        nameless.setDbClusterIdentifier("old-cluster");
        nameless.setEngine(DatabaseEngine.POSTGRES);
        nameless.setStatus(DbInstanceStatus.AVAILABLE);
        nameless.setDbClusterArn("arn:aws:rds:us-east-1:123456789012:cluster:old-cluster");
        clusters.put("us-east-1::old-cluster", nameless);
        DbInstance orphanedMember = new DbInstance();
        orphanedMember.setDbInstanceIdentifier("old-member");
        orphanedMember.setEngine(DatabaseEngine.POSTGRES);
        orphanedMember.setDbClusterIdentifier("old-cluster");
        orphanedMember.setDbInstanceArn("arn:aws:rds:us-east-1:123456789012:db:old-member");
        orphanedMember.setStatus(DbInstanceStatus.AVAILABLE);
        instances.put("us-east-1::old-member", orphanedMember);

        service.restorePersistedRuntime();

        assertEquals("aurora-postgresql", service.getDbInstance("legacy-member").getEngineIdentifier());
        assertEquals("mariadb", service.getDbInstance("legacy-plain").getEngineIdentifier());
        assertNull(service.getDbInstance("old-member").getEngineIdentifier());
    }

    private static final String KEY_ARN = "arn:aws:kms:us-east-1:123456789012:key/k1";

    private KmsKey knownKey(String... acceptedForms) {
        KmsKey key = new KmsKey();
        key.setKeyId("k1");
        key.setArn(KEY_ARN);
        key.setEnabled(true);
        key.setKeyState("Enabled");
        for (String form : acceptedForms) {
            doReturn(key).when(kmsService).describeKey(form, "us-east-1");
        }
        return key;
    }

    @Test
    void createDbInstanceResolvesEveryKmsKeyFormToTheKeyArn() {
        knownKey(KEY_ARN, "k1", "alias/rds", "arn:aws:kms:us-east-1:123456789012:alias/rds");
        int n = 0;
        for (String form : List.of("k1", "alias/rds", "arn:aws:kms:us-east-1:123456789012:alias/rds")) {
            String id = "db" + (n++);
            rdsService.createDbInstance(id, "postgres", "13", "admin", "password", "dbname",
                    "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                    Map.of(), List.of(), null, null, true,
                    new DbInstanceSettings(true, form, null, null, null, null));
            assertEquals(KEY_ARN, rdsService.getDbInstance(id).getKmsKeyId(), form);
        }
    }

    @Test
    void createDbInstanceRejectsAKmsKeyItCannotUse() {
        AwsException missing = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(true, "alias/does-not-exist", null, null, null, null)));
        assertEquals("KMSKeyNotAccessibleFault", missing.getErrorCode());
        assertEquals("The specified KMS key [alias/does-not-exist] does not exist, is not enabled "
                + "or you do not have permissions to access it.", missing.getMessage());
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("mydb"));
        // refused before any side effect: no container was started for the rejected create
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        KmsKey disabled = knownKey("k1");
        disabled.setEnabled(false);
        AwsException notEnabled = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(true, "k1", null, null, null, null)));
        assertEquals("KMSKeyNotAccessibleFault", notEnabled.getErrorCode());
    }

    @Test
    void createDbInstanceStoresStorageAndBackupSettings() {
        knownKey(KEY_ARN);
        DbInstanceSettings settings = new DbInstanceSettings(true,
                "arn:aws:kms:us-east-1:123456789012:key/k1", 7, "23:30-00:00", "Sun:03:08-Sun:03:38", true);
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, settings);

        DbInstance stored = rdsService.getDbInstance("mydb");
        assertTrue(stored.isStorageEncrypted());
        assertEquals("arn:aws:kms:us-east-1:123456789012:key/k1", stored.getKmsKeyId());
        assertEquals(7, stored.getBackupRetentionPeriod());
        assertEquals("23:30-00:00", stored.getPreferredBackupWindow());
        assertEquals("sun:03:08-sun:03:38", stored.getPreferredMaintenanceWindow());
        assertTrue(stored.isCopyTagsToSnapshot());
    }

    @Test
    void createDbInstanceWithoutSettingsUsesAwsDefaults() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        DbInstance stored = rdsService.getDbInstance("mydb");
        assertFalse(stored.isStorageEncrypted());
        assertNull(stored.getKmsKeyId());
        assertEquals(1, stored.getBackupRetentionPeriod());
        assertFalse(stored.isCopyTagsToSnapshot());
    }

    @Test
    void createDbInstanceRejectsKmsKeyWithoutEncryption() {
        DbInstanceSettings settings = new DbInstanceSettings(false,
                "arn:aws:kms:us-east-1:123456789012:key/k1", null, null, null, null);
        AwsException e = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true, settings));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("mydb"));

        // leaving StorageEncrypted out is the same as false on a live account
        AwsException omitted = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, "arn:aws:kms:us-east-1:123456789012:key/k1", null, null, null, null)));
        assertEquals("InvalidParameterCombination", omitted.getErrorCode());
    }

    @Test
    void createDbInstanceRejectsShortOrOverlappingWindows() {
        AwsException tooShort = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, "02:00-02:10", null, null)));
        assertEquals("InvalidParameterValue", tooShort.getErrorCode());
        assertEquals("Backup window must be at least 30 minutes.", tooShort.getMessage());

        AwsException overlapping = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 7, "02:00-02:30", "tue:02:15-tue:02:45", null)));
        assertEquals("The backup window and maintenance window must not overlap.", overlapping.getMessage());

        // a backup window that wraps midnight still collides with a maintenance window on the next day
        AwsException wrapping = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 7, "23:45-00:15", "wed:00:00-wed:00:30", null)));
        assertEquals("The backup window and maintenance window must not overlap.", wrapping.getMessage());

        // across the week boundary in both directions: a Sunday backup window running into Monday
        // against an early-Monday maintenance window, and a Sunday-night maintenance window running
        // into Monday against an early-Monday backup window
        AwsException sundayBackup = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 7, "23:45-00:15", "mon:00:00-mon:00:30", null)));
        assertEquals("The backup window and maintenance window must not overlap.", sundayBackup.getMessage());
        AwsException sundayMaintenance = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 7, "00:00-00:30", "sun:23:45-mon:00:15", null)));
        assertEquals("The backup window and maintenance window must not overlap.", sundayMaintenance.getMessage());
        // and the same shapes a minute apart are clear
        rdsService.createDbInstance("clear", "postgres", "13", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 7, "23:45-00:15", "mon:00:15-mon:00:45", null));

        // a window given alone is checked against the one that will be in effect: on create the
        // default, replaced by a window starting where the given one ends rather than refused,
        // since AWS would have picked a random window clear of the given one
        rdsService.createDbInstance("alone", "postgres", "13", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, "00:30-01:00", null, null));
        assertEquals("mon:01:00-mon:01:30", rdsService.getDbInstance("alone").getPreferredMaintenanceWindow());
        // a long daily window that no fixed alternate could be clear of
        rdsService.createDbInstance("long", "postgres", "13", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, "00:00-07:00", null, null));
        assertEquals("mon:07:00-mon:07:30", rdsService.getDbInstance("long").getPreferredMaintenanceWindow());
        // ending near midnight rolls the maintenance window onto the next day
        rdsService.createDbInstance("midnight", "postgres", "13", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, "02:00-23:45", null, null));
        assertEquals("mon:23:45-tue:00:15", rdsService.getDbInstance("midnight").getPreferredMaintenanceWindow());
        rdsService.createDbInstance("alone2", "postgres", "13", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, null, "mon:04:30-mon:05:00", null));
        assertEquals("05:00-05:30", rdsService.getDbInstance("alone2").getPreferredBackupWindow());

        // a window alone that leaves no 30-minute gap for the other kind, and a maintenance window
        // of a day or more — both refused with AWS's wording
        AwsException noRoom = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, "00:00-23:45", null, null)));
        assertEquals("The specified backup window overlaps all available default maintenance windows. "
                + "Shrink the backup window or specify a non-overlapping maintenance window.", noRoom.getMessage());
        AwsException noRoomForBackup = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, null, "mon:00:00-mon:23:45", null)));
        assertEquals("The specified maintenance window overlaps all available default backup windows. "
                + "Shrink the maintenance window or specify a non-overlapping backup window.", noRoomForBackup.getMessage());
        AwsException tooLong = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, null, "mon:00:00-wed:00:00", null)));
        assertEquals("Maintenance window must be less than 24 hours.", tooLong.getMessage());

        // AWS accepted a 40-day retention period, so it is not range-checked here
        rdsService.createDbInstance("mydb", "postgres", "13", "admin", "password", "dbname",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 40, "02:00-02:30", "tue:03:00-tue:03:30", null));
        assertEquals(40, rdsService.getDbInstance("mydb").getBackupRetentionPeriod());
    }

    @Test
    void createDbInstanceRejectsMalformedWindows() {
        AwsException backup = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, "25:00-26:00", null, null)));
        assertEquals("InvalidParameterValue", backup.getErrorCode());

        AwsException maintenance = assertThrows(AwsException.class, () -> rdsService.createDbInstance(
                "mydb", "postgres", "13", "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, null, null, "xxx:00:00-xxx:01:00", null)));
        assertEquals("InvalidParameterValue", maintenance.getErrorCode());
    }

    @Test
    void modifyDbInstanceAppliesGivenSettingsAndKeepsTheRest() {
        knownKey(KEY_ARN);
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(true, "arn:aws:kms:us-east-1:123456789012:key/k1", 7,
                        "23:30-00:00", "sun:03:08-sun:03:38", false));

        rdsService.modifyDbInstance("mydb", null, null, null, List.of(), null, null, null,
                new DbInstanceSettings(null, null, 3, "01:00-01:30", null, true));

        DbInstance stored = rdsService.getDbInstance("mydb");
        assertEquals(3, stored.getBackupRetentionPeriod());
        assertEquals("01:00-01:30", stored.getPreferredBackupWindow());
        assertTrue(stored.isCopyTagsToSnapshot());
        assertTrue(stored.isStorageEncrypted());
        assertEquals("arn:aws:kms:us-east-1:123456789012:key/k1", stored.getKmsKeyId());
        assertEquals("sun:03:08-sun:03:38", stored.getPreferredMaintenanceWindow());
    }

    @Test
    void modifyDbInstanceChecksAWindowAgainstTheStoredOther() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 7, "01:00-01:30", "thu:10:00-thu:10:30", null));

        AwsException maintenance = assertThrows(AwsException.class, () -> rdsService.modifyDbInstance(
                "mydb", null, null, null, List.of(), null, null, null,
                new DbInstanceSettings(null, null, null, null, "mon:01:15-mon:01:45", null)));
        assertEquals("The backup window and maintenance window must not overlap.", maintenance.getMessage());
        AwsException backup = assertThrows(AwsException.class, () -> rdsService.modifyDbInstance(
                "mydb", null, null, null, List.of(), null, null, null,
                new DbInstanceSettings(null, null, null, "10:15-10:45", null, null)));
        assertEquals("The backup window and maintenance window must not overlap.", backup.getMessage());
        assertEquals("01:00-01:30", rdsService.getDbInstance("mydb").getPreferredBackupWindow());
        assertEquals("thu:10:00-thu:10:30", rdsService.getDbInstance("mydb").getPreferredMaintenanceWindow());

        // both replaced at once: only the new pair has to be clear of each other
        rdsService.modifyDbInstance("mydb", null, null, null, List.of(), null, null, null,
                new DbInstanceSettings(null, null, null, "10:00-10:30", "mon:01:00-mon:01:30", null));
        assertEquals("10:00-10:30", rdsService.getDbInstance("mydb").getPreferredBackupWindow());
        assertEquals("mon:01:00-mon:01:30", rdsService.getDbInstance("mydb").getPreferredMaintenanceWindow());
    }

    @Test
    void modifyDbInstanceRejectsInvalidSettingsWithoutChangingTheRecord() {
        rdsService.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 7, null, null, null));

        assertThrows(AwsException.class, () -> rdsService.modifyDbInstance(
                "mydb", null, null, null, List.of(), null, null, null,
                new DbInstanceSettings(null, null, null, "bad", null, null)));

        assertEquals(7, rdsService.getDbInstance("mydb").getBackupRetentionPeriod());
    }

    @Test
    void modifyDbInstanceCannotWriteAnInstanceBackAfterDelete() throws Exception {
        // The interleaving this guards against: modify has read the instance, delete removes it,
        // modify writes its copy back. The store is held inside modify's put so the delete can be
        // run in that window, rather than hoping a loop hits it.
        PausingStorageBackend<DbInstance> instances = new PausingStorageBackend<>(new InMemoryStorage<>());
        RdsService service = newService(containerManager, proxyManager, instances,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbInstance("mydb", "postgres", "13",
                "admin", "password", "dbname", "db.t3.micro",
                20, false, null, null, null, null, false);

        instances.pauseOn(PausingStorageBackend.Call.PUT, "::mydb");
        AtomicReference<Throwable> modifyOutcome = new AtomicReference<>();
        Thread modify = new Thread(() -> {
            try {
                service.modifyDbInstance("mydb", null, null, null, List.of(), null, null, null,
                        new DbInstanceSettings(null, null, 3, null, null, null));
            } catch (Throwable t) {
                modifyOutcome.set(t);
            }
        });
        modify.start();
        instances.awaitReached();

        Thread delete = new Thread(() -> service.deleteDbInstance("mydb"));
        delete.start();
        // guarded: the delete queues on the monitor modify holds; unguarded: it runs to completion
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (delete.getState() != Thread.State.BLOCKED && delete.getState() != Thread.State.TERMINATED) {
            assertTrue(System.nanoTime() < deadline, "delete neither ran nor queued");
            Thread.onSpinWait();
        }
        instances.release();
        modify.join(5000);
        delete.join(5000);

        assertNull(modifyOutcome.get(), "modify completed before the delete");
        assertThrows(AwsException.class, () -> service.getDbInstance("mydb"),
                "the deleted instance must not come back from the modify");
    }

    // ── Read replicas ─────────────────────────────────────────────────────────

    private DbInstance createPostgresSource(String id) {
        return rdsService.createDbInstance(id, "postgres", "16.3",
                "admin", "password", "appdb", "db.t3.medium",
                50, false, null, null, null, null, false);
    }

    private static ReadReplicaRequest replicaRequest(String id, String source) {
        return replicaRequest(id, source, null);
    }

    /** A replica of {@code source} on DB subnet group {@code subnetGroup}, with nothing else named. */
    private static ReadReplicaRequest replicaRequest(String id, String source, String subnetGroup) {
        return new ReadReplicaRequest(id, source, null, null, null, null, null, null, null,
                subnetGroup, null, null, null, null, null, Map.of());
    }

    @Test
    void createReadReplicaInheritsTheSourceAndLinksBothEnds() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> new RdsContainerHandle(
                        "cont-" + invocation.getArgument(1), invocation.getArgument(1), "localhost", 5432));
        createPostgresSource("primary");
        when(containerManager.createPostgresSnapshot("cont-primary", "admin")).thenReturn("DUMP");

        DbInstance replica = rdsService.createDbInstanceReadReplica(
                replicaRequest("primary-replica", "primary"), null);

        assertEquals("primary", replica.getReadReplicaSourceDbInstanceIdentifier());
        assertTrue(replica.hasReadReplicaSource());
        assertEquals(DatabaseEngine.POSTGRES, replica.getEngine());
        assertEquals("16.3", replica.getEngineVersion());
        assertEquals("admin", replica.getMasterUsername());
        assertEquals("password", replica.getMasterPassword());
        assertEquals("appdb", replica.getDbName());
        assertEquals("db.t3.medium", replica.getDbInstanceClass());
        assertEquals(50, replica.getAllocatedStorage());
        assertEquals(0, replica.getBackupRetentionPeriod(), "a replica starts with backups off");
        assertEquals(DbInstanceStatus.AVAILABLE, replica.getStatus());
        assertNotEquals(rdsService.getDbInstance("primary").getEndpoint().port(),
                replica.getEndpoint().port(), "a replica has its own endpoint");
        assertEquals(List.of("primary-replica"),
                rdsService.getDbInstance("primary").getReadReplicaDbInstanceIdentifiers());
        // The backing copy is a dump of the source restored into the replica's own container.
        verify(containerManager).restorePostgresSnapshot("cont-primary-replica", "admin", "DUMP");
    }

    @Test
    void createReadReplicaHonoursOverridesAndResolvesAnArnSource() {
        securityGroupsIn("vpc-default", "sg-replica");
        createPostgresSource("primary");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");

        DbInstance replica = rdsService.createDbInstanceReadReplica(new ReadReplicaRequest(
                "big-replica", "arn:aws:rds:us-east-1:123456789012:db:primary",
                "db.r6g.large", "us-east-1b", false, false, null, null, true, null,
                List.of("sg-replica"), true, true, 100, null, Map.of("role", "reader")), null);

        assertEquals("primary", replica.getReadReplicaSourceDbInstanceIdentifier(),
                "a same-Region source named by ARN is still reported by identifier");
        assertEquals("db.r6g.large", replica.getDbInstanceClass());
        assertEquals(100, replica.getAllocatedStorage());
        assertEquals("us-east-1b", replica.getAvailabilityZone());
        assertFalse(replica.isMultiAz());
        assertFalse(replica.isAutoMinorVersionUpgrade());
        assertTrue(replica.isPubliclyAccessible());
        assertTrue(replica.isIamDatabaseAuthenticationEnabled());
        assertTrue(replica.isCopyTagsToSnapshot());
        assertEquals(List.of("sg-replica"), replica.getVpcSecurityGroupIds());
        assertEquals(Map.of("role", "reader"), replica.getTags());
    }

    @Test
    void standbyAvailabilityZoneComesFromTheInstancesSubnetGroup() {
        // A created instance always carries its subnet group's zones, and they need not be the
        // region's first ones, so the standby has to come from the group rather than the modelling.
        DbInstance instance = new DbInstance();
        instance.setMultiAz(true);
        instance.setAvailabilityZone("us-east-1c");
        instance.setSubnetAvailabilityZones(Map.of("subnet-c", "us-east-1c", "subnet-d", "us-east-1d"));

        assertEquals("us-east-1d", rdsService.standbyAvailabilityZone(instance));
    }

    @Test
    void standbyAvailabilityZoneFallsBackToTheRegionWithoutASubnetGroup() {
        DbInstance instance = new DbInstance();
        instance.setMultiAz(true);
        instance.setAvailabilityZone("us-east-1a");

        assertEquals("us-east-1b", rdsService.standbyAvailabilityZone(instance));
    }

    @Test
    void standbyAvailabilityZoneIsNotTheZoneReportedOutsideTheDefaultRegion() {
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAvailabilityZone()).thenReturn("us-east-1a");
        DbInstance instance = new DbInstance();
        instance.setMultiAz(true);
        instance.setDbInstanceArn("arn:aws:rds:eu-west-1:123456789012:db:standby");

        assertEquals("eu-west-1b", rdsService.standbyAvailabilityZone(instance),
                "an instance stored without a zone reports eu-west-1a, so its standby is the next one");
    }

    @Test
    void standbyAvailabilityZoneSkipsASingleAzInstance() {
        DbInstance instance = new DbInstance();
        instance.setAvailabilityZone("us-east-1a");

        assertNull(rdsService.standbyAvailabilityZone(instance));
    }

    @Test
    void standbyAvailabilityZoneSkipsAClusterMemberOrABlankClusterIdentifier() {
        // A blank identifier means standalone in dbInstanceInnerXml, so it has to mean standalone here.
        DbInstance member = new DbInstance();
        member.setMultiAz(true);
        member.setAvailabilityZone("us-east-1a");
        member.setDbClusterIdentifier("cluster-1");
        assertNull(rdsService.standbyAvailabilityZone(member));

        DbInstance blank = new DbInstance();
        blank.setMultiAz(true);
        blank.setAvailabilityZone("us-east-1a");
        blank.setDbClusterIdentifier("");
        assertEquals("us-east-1b", rdsService.standbyAvailabilityZone(blank));
    }

    @Test
    void sameRegionReplicaInheritsGroupsAndCrossRegionReplicaGetsDefaultsAndArnLinks() {
        securityGroupsIn("vpc-default", "sg-source");
        rdsService.createDbParameterGroup("primary-pg", "postgres16", "source group");
        rdsService.createDbInstance("primary", "postgres", "16.3", "admin", "password", "appdb",
                "db.t3.medium", 50, true, "primary-pg", null, null, null, false, false, null,
                Map.of(), List.of("sg-source"), null, null, true,
                new DbInstanceSettings(null, null, null, null, null, true));
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");

        DbInstance local = rdsService.createDbInstanceReadReplica(
                replicaRequest("local-replica", "primary"), null);
        assertEquals("primary-pg", local.getParameterGroupName());
        assertEquals(List.of("sg-source"), local.getVpcSecurityGroupIds());
        assertFalse(local.isIamDatabaseAuthenticationEnabled(),
                "IAM authentication is off unless the request enables it");
        assertFalse(local.isCopyTagsToSnapshot(), "tags are not copied unless the request says so");

        DbInstance remote = rdsService.createDbInstanceReadReplica(
                replicaRequest("remote-replica", "arn:aws:rds:us-east-1:123456789012:db:primary"),
                "eu-west-1");
        assertEquals("arn:aws:rds:eu-west-1:123456789012:db:remote-replica", remote.getDbInstanceArn());
        assertEquals("arn:aws:rds:us-east-1:123456789012:db:primary",
                remote.getReadReplicaSourceDbInstanceIdentifier(),
                "a cross-Region link names the source by ARN");
        assertNull(remote.getParameterGroupName(), "a cross-Region replica gets the default group");
        assertTrue(remote.getVpcSecurityGroupIds().isEmpty(), "and the default security group");
        assertEquals(List.of("local-replica", "arn:aws:rds:eu-west-1:123456789012:db:remote-replica"),
                rdsService.getDbInstance("primary").getReadReplicaDbInstanceIdentifiers());

        // A subnet group goes with a source named by ARN; with a plain identifier AWS refuses it.
        AwsException subnetGroup = assertThrows(AwsException.class, () ->
                rdsService.createDbInstanceReadReplica(replicaRequest("third", "primary", "some-subnet-group"),
                        null));
        assertEquals("DBSubnetGroupNotAllowedFault", subnetGroup.getErrorCode());
    }

    @Test
    void createReadReplicaRefusesWhatAwsRefuses() {
        createPostgresSource("primary");
        rdsService.createDbInstance("nobackups", "postgres", "16.3", "admin", "password", "appdb",
                "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of(), null, null, true,
                new DbInstanceSettings(null, null, 0, null, null, null));
        rdsService.createDbInstance("mssql", "sqlserver-se", "15.00", "admin", "Password123!", null,
                "db.t3.micro", 20, false, null, null, null, null, false);

        AwsException noSource = assertThrows(AwsException.class, () ->
                rdsService.createDbInstanceReadReplica(replicaRequest("r", null), null));
        assertEquals("InvalidParameterCombination", noSource.getErrorCode());

        AwsException unknown = assertThrows(AwsException.class, () ->
                rdsService.createDbInstanceReadReplica(replicaRequest("r", "missing"), null));
        assertEquals("DBInstanceNotFound", unknown.getErrorCode());

        AwsException backupsOff = assertThrows(AwsException.class, () ->
                rdsService.createDbInstanceReadReplica(replicaRequest("r", "nobackups"), null));
        assertEquals("InvalidDBInstanceState", backupsOff.getErrorCode());
        assertTrue(backupsOff.getMessage().contains("Automated backups are not enabled"));

        AwsException otherEngine = assertThrows(AwsException.class, () ->
                rdsService.createDbInstanceReadReplica(replicaRequest("r", "mssql"), null));
        assertEquals("InvalidDBInstanceState", otherEngine.getErrorCode());
        assertTrue(otherEngine.getMessage().contains("not supported for engine SQLSERVER"));

        AwsException replicaMode = assertThrows(AwsException.class, () ->
                rdsService.createDbInstanceReadReplica(new ReadReplicaRequest("r", "primary",
                        null, null, null, null, null, null, null, null, null, null, null, null,
                        "mounted", Map.of()), null));
        assertEquals("InvalidParameterCombination", replicaMode.getErrorCode());

        AwsException sameName = assertThrows(AwsException.class, () ->
                rdsService.createDbInstanceReadReplica(replicaRequest("primary", "primary"), null));
        assertEquals("DBInstanceAlreadyExists", sameName.getErrorCode());
        assertTrue(rdsService.getDbInstance("primary").getReadReplicaDbInstanceIdentifiers().isEmpty(),
                "a refused request leaves no dangling link on the source");
    }

    @Test
    void createReadReplicaFindsNoSourceForAnArnThatIsNotThisAccountsInstance() {
        createPostgresSource("primary");

        for (String source : List.of("arn:aws:rds:us-east-1:123456789012:db",
                "arn:aws:rds:us-east-1:999999999999:db:primary",
                "arn:aws:rds:us-east-1:123456789012:cluster:primary")) {
            AwsException notFound = assertThrows(AwsException.class, () ->
                    rdsService.createDbInstanceReadReplica(replicaRequest("r", source), null));
            assertEquals("DBInstanceNotFound", notFound.getErrorCode(), source);
        }
    }

    @Test
    void createReadReplicaCopiesMysqlAndMariadbSourcesWithTheirOwnDumpTools() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> new RdsContainerHandle(
                        "cont-" + invocation.getArgument(1), invocation.getArgument(1), "localhost", 3306));
        rdsService.createDbInstance("my", "mysql", "8.0.36", "admin", "secret", "appdb",
                "db.t3.micro", 20, false, null, null, null, null, false);
        rdsService.createDbInstance("maria", "mariadb", "11.2", "admin", "secret", "appdb",
                "db.t3.micro", 20, false, null, null, null, null, false);
        when(containerManager.createMysqlSnapshot(DatabaseEngine.MYSQL, "cont-my", "admin", "secret"))
                .thenReturn("MYDUMP");
        when(containerManager.createMysqlSnapshot(DatabaseEngine.MARIADB, "cont-maria", "admin", "secret"))
                .thenReturn("MARIADUMP");

        DbInstance my = rdsService.createDbInstanceReadReplica(replicaRequest("my-replica", "my"), null);
        DbInstance maria = rdsService.createDbInstanceReadReplica(replicaRequest("maria-replica", "maria"), null);

        assertEquals(DatabaseEngine.MYSQL, my.getEngine());
        assertEquals(DbInstanceStatus.AVAILABLE, my.getStatus());
        assertEquals("my", rdsService.getDbInstance("my-replica").getReadReplicaSourceDbInstanceIdentifier());
        assertEquals(List.of("my-replica"), rdsService.getDbInstance("my").getReadReplicaDbInstanceIdentifiers());
        assertEquals(DatabaseEngine.MARIADB, maria.getEngine());
        verify(containerManager).restoreMysqlSnapshot(
                DatabaseEngine.MYSQL, "cont-my-replica", "admin", "secret", "MYDUMP");
        verify(containerManager).restoreMysqlSnapshot(
                DatabaseEngine.MARIADB, "cont-maria-replica", "admin", "secret", "MARIADUMP");
        verify(containerManager, never()).createPostgresSnapshot(any(), any());
    }

    @Test
    void createReadReplicaRollsBackWhenTheCopyFails() {
        createPostgresSource("primary");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");
        doThrow(new RuntimeException("restore exploded"))
                .when(containerManager).restorePostgresSnapshot(any(), eq("admin"), eq("DUMP"));

        AwsException failure = assertThrows(AwsException.class, () ->
                rdsService.createDbInstanceReadReplica(replicaRequest("primary-replica", "primary"), null));

        assertEquals("InvalidDBInstanceState", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("restore exploded"));
        assertThrows(AwsException.class, () -> rdsService.getDbInstance("primary-replica"));
        assertTrue(rdsService.getDbInstance("primary").getReadReplicaDbInstanceIdentifiers().isEmpty());
    }

    @Test
    void promoteReadReplicaDetachesItAndTurnsBackupsOn() {
        createPostgresSource("primary");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");
        rdsService.createDbInstanceReadReplica(replicaRequest("primary-replica", "primary"), null);

        DbInstance promoted = rdsService.promoteReadReplica("primary-replica", 7, "03:00-03:30", null);

        assertFalse(promoted.hasReadReplicaSource());
        assertNull(promoted.getReadReplicationStatus());
        assertEquals(7, promoted.getBackupRetentionPeriod());
        assertEquals("03:00-03:30", promoted.getPreferredBackupWindow());
        assertEquals(DbInstanceStatus.AVAILABLE, promoted.getStatus());
        assertTrue(rdsService.getDbInstance("primary").getReadReplicaDbInstanceIdentifiers().isEmpty());
        assertFalse(rdsService.getDbInstance("primary-replica").hasReadReplicaSource());
        // AWS reboots the promoted instance before it is available again.
        verify(containerManager).stop(any());
        verify(containerManager, times(3)).tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        // Omitted retention means one day, as on AWS; a standalone instance cannot be promoted.
        rdsService.createDbInstanceReadReplica(replicaRequest("second-replica", "primary"), null);
        assertEquals(1, rdsService.promoteReadReplica("second-replica", null, null, null)
                .getBackupRetentionPeriod());
        AwsException notReplica = assertThrows(AwsException.class, () ->
                rdsService.promoteReadReplica("primary", null, null, null));
        assertEquals("InvalidDBInstanceState", notReplica.getErrorCode());
        AwsException badRetention = assertThrows(AwsException.class, () -> {
            rdsService.createDbInstanceReadReplica(replicaRequest("third-replica", "primary"), null);
            rdsService.promoteReadReplica("third-replica", 36, null, null);
        });
        assertEquals("InvalidParameterValue", badRetention.getErrorCode());
        assertTrue(rdsService.getDbInstance("third-replica").hasReadReplicaSource(),
                "a refused promotion leaves the replica attached");

        // A replica that has replicas of its own (backups on, as AWS requires of any source)
        // cannot turn backups off when promoted.
        rdsService.modifyDbInstance("third-replica", null, null, null, null, null, null, null,
                new DbInstanceSettings(null, null, 3, null, null, null), null);
        rdsService.createDbInstanceReadReplica(replicaRequest("cascade", "third-replica"), null);
        AwsException zeroWithReplicas = assertThrows(AwsException.class, () ->
                rdsService.promoteReadReplica("third-replica", 0, null, null));
        assertEquals("InvalidParameterCombination", zeroWithReplicas.getErrorCode());
    }

    @Test
    void deletingEitherEndOfAReplicationLinkDropsTheLink() {
        createPostgresSource("primary");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");
        rdsService.createDbInstanceReadReplica(replicaRequest("replica-a", "primary"), null);
        rdsService.createDbInstanceReadReplica(replicaRequest("replica-b", "primary"), null);

        rdsService.deleteDbInstance("replica-a");
        assertEquals(List.of("replica-b"),
                rdsService.getDbInstance("primary").getReadReplicaDbInstanceIdentifiers());

        rdsService.createDbInstanceReadReplica(
                replicaRequest("replica-c", "arn:aws:rds:us-east-1:123456789012:db:primary"),
                "eu-west-1");

        // Deleting the source promotes the same-Region replica; the cross-Region PostgreSQL
        // replica keeps its link with replication terminated, both as AWS documents.
        rdsService.deleteDbInstance("primary");
        DbInstance promoted = rdsService.getDbInstance("replica-b");
        assertFalse(promoted.hasReadReplicaSource());
        assertEquals(DbInstanceStatus.AVAILABLE, promoted.getStatus());
        DbInstance terminated = rdsService.getDbInstance("replica-c", "eu-west-1");
        assertEquals("arn:aws:rds:us-east-1:123456789012:db:primary",
                terminated.getReadReplicaSourceDbInstanceIdentifier());
        assertEquals(RdsService.READ_REPLICATION_TERMINATED, terminated.getReadReplicationStatus());
        // It can still be promoted by hand.
        assertFalse(rdsService.promoteReadReplica("replica-c", null, null, "eu-west-1")
                .hasReadReplicaSource());
    }

    @Test
    void switchoverAndClusterPromotionAnswerWithTheApiReferenceErrors() {
        createPostgresSource("primary");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");
        rdsService.createDbInstanceReadReplica(replicaRequest("primary-replica", "primary"), null);

        AwsException missing = assertThrows(AwsException.class, () ->
                rdsService.switchoverReadReplica("nope", null));
        assertEquals("DBInstanceNotFound", missing.getErrorCode());
        AwsException standalone = assertThrows(AwsException.class, () ->
                rdsService.switchoverReadReplica("primary", null));
        assertEquals("InvalidDBInstanceState", standalone.getErrorCode());
        AwsException engine = assertThrows(AwsException.class, () ->
                rdsService.switchoverReadReplica("primary-replica", null));
        assertEquals("InvalidDBInstanceState", engine.getErrorCode());
        assertTrue(engine.getMessage().contains("Oracle"));

        AwsException noCluster = assertThrows(AwsException.class, () ->
                rdsService.promoteReadReplicaDbCluster("nope", null));
        assertEquals("DBClusterNotFoundFault", noCluster.getErrorCode());
        rdsService.createDbCluster("aurora", "aurora-postgresql", "16.3",
                "admin", "password", "appdb", false, null);
        AwsException notReplicaCluster = assertThrows(AwsException.class, () ->
                rdsService.promoteReadReplicaDbCluster("aurora", null));
        assertEquals("InvalidDBClusterStateFault", notReplicaCluster.getErrorCode());
    }

    // ── Global clusters ───────────────────────────────────────────────────────

    private static final String PRIMARY_ARN = "arn:aws:rds:us-east-1:123456789012:cluster:gdb-primary";
    private static final String SECONDARY_ARN = "arn:aws:rds:eu-west-1:123456789012:cluster:gdb-secondary";

    private DbCluster createGlobalMember(String globalId, String clusterId, String region,
                                         String masterUsername, String masterPassword) {
        return rdsService.createDbClusterInGlobalCluster(globalId, clusterId, "aurora-postgresql", null,
                masterUsername, masterPassword, null, false, null, null, null, false, region,
                null, null, null, false, null, null, false);
    }

    private static List<String> writers(GlobalCluster global) {
        return global.getMembers().stream().filter(GlobalClusterMember::isWriter)
                .map(GlobalClusterMember::getDbClusterArn).toList();
    }

    @Test
    void globalClusterGrowsFromEmptyToPrimaryAndSecondary() {
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> new RdsContainerHandle(
                        "cont-" + invocation.getArgument(1), invocation.getArgument(1), "localhost", 5432));
        GlobalCluster global = rdsService.createGlobalCluster("gdb", null, "aurora-postgresql", null,
                "appdb", true, null, Map.of("team", "data"), null);
        assertEquals("gdb", global.getGlobalClusterIdentifier());
        assertEquals("arn:aws:rds::123456789012:global-cluster:gdb", global.getGlobalClusterArn());
        assertEquals("available", global.getStatus());
        assertEquals("aurora-postgresql", global.getEngine());
        assertEquals("16.3", global.getEngineVersion(), "the engine's default version when none is given");
        assertTrue(global.isStorageEncrypted());
        assertTrue(global.getMembers().isEmpty());

        DbCluster primary = createGlobalMember("gdb", "gdb-primary", null, "admin", "password");
        assertEquals("gdb", primary.getGlobalClusterIdentifier());
        assertEquals("appdb", primary.getDatabaseName(), "the global cluster's database name");
        assertTrue(primary.isStorageEncrypted());
        assertEquals(List.of(PRIMARY_ARN), writers(rdsService.describeGlobalCluster("gdb")));

        when(containerManager.createPostgresSnapshot("cont-gdb-primary", "admin")).thenReturn("DUMP");
        DbCluster secondary = createGlobalMember("gdb", "gdb-secondary", "eu-west-1", null, null);
        assertEquals("gdb", secondary.getGlobalClusterIdentifier());
        assertEquals("admin", secondary.getMasterUsername(), "a secondary takes the primary's credentials");
        assertEquals("password", secondary.getMasterPassword());
        assertEquals("appdb", secondary.getDatabaseName());
        assertEquals(SECONDARY_ARN, secondary.getDbClusterArn());
        verify(containerManager).restorePostgresSnapshot("cont-gdb-secondary", "admin", "DUMP");
        global = rdsService.describeGlobalCluster("gdb");
        assertEquals(2, global.getMembers().size());
        assertEquals(List.of(PRIMARY_ARN), writers(global));
        assertEquals(List.of(global), rdsService.listGlobalClusters());

        // What AWS refuses on a secondary: the primary's Region, a Region already used, its own
        // credentials, a different engine.
        AwsException sameRegion = assertThrows(AwsException.class, () ->
                createGlobalMember("gdb", "gdb-third", null, null, null));
        assertEquals("InvalidParameterCombination", sameRegion.getErrorCode());
        AwsException usedRegion = assertThrows(AwsException.class, () ->
                createGlobalMember("gdb", "gdb-third", "eu-west-1", null, null));
        assertEquals("InvalidParameterCombination", usedRegion.getErrorCode());
        AwsException credentials = assertThrows(AwsException.class, () ->
                createGlobalMember("gdb", "gdb-third", "ap-south-1", "admin", "password"));
        assertEquals("InvalidParameterCombination", credentials.getErrorCode());
        assertTrue(credentials.getMessage().contains("Cannot specify user name"));
        AwsException engine = assertThrows(AwsException.class, () ->
                rdsService.createDbClusterInGlobalCluster("gdb", "gdb-third", "aurora-mysql", null,
                        null, null, null, false, null, null, null, false, "ap-south-1",
                        null, null, null, false, null, null, false));
        assertEquals("InvalidParameterCombination", engine.getErrorCode());
        AwsException unknownGlobal = assertThrows(AwsException.class, () ->
                createGlobalMember("nope", "gdb-third", "ap-south-1", null, null));
        assertEquals("GlobalClusterNotFoundFault", unknownGlobal.getErrorCode());
        assertThrows(AwsException.class, () -> rdsService.getDbCluster("gdb-third", "ap-south-1"),
                "a refused secondary leaves no cluster behind");
    }

    /**
     * The membership checks run before the container starts, outside the lock, so two joins can
     * both pass them. The container start is the interleaving point: while one join's container
     * is starting, a competing join completes. The late one must be refused when it attaches, and
     * the cluster it created must be gone.
     */
    @Test
    void concurrentJoinsCannotProduceTwoPrimariesOrTwoSecondariesInOneRegion() {
        rdsService.createGlobalCluster("gdb", null, "aurora-postgresql", null, null, null, null, Map.of(), null);
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");
        when(containerManager.tryStart(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    String id = invocation.getArgument(1);
                    if ("primary-a".equals(id)) {
                        createGlobalMember("gdb", "primary-b", null, "admin", "password");
                    } else if ("secondary-a".equals(id)) {
                        createGlobalMember("gdb", "secondary-b", "eu-west-1", null, null);
                    }
                    return new RdsContainerHandle("cont-" + id, id, "localhost", 5432);
                });

        AwsException twoPrimaries = assertThrows(AwsException.class, () ->
                rdsService.createDbClusterInGlobalCluster("gdb", "primary-a", "aurora-postgresql", null,
                        "admin", "password", null, false, null, null, null, false, "us-west-2",
                        null, null, null, false, null, null, false));
        assertEquals("InvalidParameterCombination", twoPrimaries.getErrorCode());
        assertEquals(List.of("arn:aws:rds:us-east-1:123456789012:cluster:primary-b"),
                writers(rdsService.describeGlobalCluster("gdb")));
        assertThrows(AwsException.class, () -> rdsService.getDbCluster("primary-a", "us-west-2"),
                "the losing join's cluster is deleted");

        AwsException twoSecondaries = assertThrows(AwsException.class, () ->
                createGlobalMember("gdb", "secondary-a", "eu-west-1", null, null));
        assertEquals("InvalidParameterCombination", twoSecondaries.getErrorCode());
        assertEquals(2, rdsService.describeGlobalCluster("gdb").getMembers().size());
        assertEquals("gdb", rdsService.getDbCluster("secondary-b", "eu-west-1").getGlobalClusterIdentifier());
        assertThrows(AwsException.class, () -> rdsService.getDbCluster("secondary-a", "eu-west-1"));
    }

    @Test
    void globalClusterFromAnExistingClusterTakesItsSettings() {
        rdsService.createDbCluster("existing", "aurora-mysql", "8.0.mysql_aurora.3.05.2",
                "admin", "password", "shop", false, null);
        rdsService.createDbCluster("plain", "postgres", "16.3", "admin", "password", "shop", false, null);

        AwsException withEngine = assertThrows(AwsException.class, () -> rdsService.createGlobalCluster(
                "gdb", "arn:aws:rds:us-east-1:123456789012:cluster:existing", "aurora-mysql", null,
                null, null, null, Map.of(), null));
        assertEquals("InvalidParameterCombination", withEngine.getErrorCode());
        AwsException notAurora = assertThrows(AwsException.class, () -> rdsService.createGlobalCluster(
                "gdb", "plain", null, null, null, null, null, Map.of(), null));
        assertEquals("InvalidParameterValue", notAurora.getErrorCode());
        AwsException noEngine = assertThrows(AwsException.class, () -> rdsService.createGlobalCluster(
                "gdb", null, null, null, null, null, null, Map.of(), null));
        assertEquals("InvalidParameterCombination", noEngine.getErrorCode());

        GlobalCluster global = rdsService.createGlobalCluster("gdb",
                "arn:aws:rds:us-east-1:123456789012:cluster:existing", null, null, null, null, null,
                Map.of(), null);
        assertEquals("aurora-mysql", global.getEngine());
        assertEquals("8.0.mysql_aurora.3.05.2", global.getEngineVersion());
        assertEquals("shop", global.getDatabaseName());
        assertEquals(List.of("arn:aws:rds:us-east-1:123456789012:cluster:existing"), writers(global));
        assertEquals("gdb", rdsService.getDbCluster("existing").getGlobalClusterIdentifier());

        AwsException duplicate = assertThrows(AwsException.class, () -> rdsService.createGlobalCluster(
                "gdb", null, "aurora-postgresql", null, null, null, null, Map.of(), null));
        assertEquals("GlobalClusterAlreadyExistsFault", duplicate.getErrorCode());
        AwsException alreadyMember = assertThrows(AwsException.class, () -> rdsService.createGlobalCluster(
                "gdb2", "existing", null, null, null, null, null, Map.of(), null));
        assertEquals("InvalidDBClusterStateFault", alreadyMember.getErrorCode());
    }

    @Test
    void switchoverAndFailoverPromoteTheNamedSecondary() {
        rdsService.createGlobalCluster("gdb", null, "aurora-postgresql", null, null, null, null, Map.of(), null);
        createGlobalMember("gdb", "gdb-primary", null, "admin", "password");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");

        AwsException noSecondary = assertThrows(AwsException.class, () ->
                rdsService.switchoverGlobalCluster("gdb", PRIMARY_ARN, null));
        assertEquals("InvalidGlobalClusterStateFault", noSecondary.getErrorCode());

        createGlobalMember("gdb", "gdb-secondary", "eu-west-1", null, null);
        GlobalCluster switched = rdsService.switchoverGlobalCluster("gdb", SECONDARY_ARN, null);
        assertEquals(List.of(SECONDARY_ARN), writers(switched));
        assertEquals(2, switched.getMembers().size(), "the old primary stays as a secondary");

        AwsException alreadyPrimary = assertThrows(AwsException.class, () ->
                rdsService.switchoverGlobalCluster("gdb", SECONDARY_ARN, null));
        assertEquals("InvalidDBClusterStateFault", alreadyPrimary.getErrorCode());
        AwsException notMember = assertThrows(AwsException.class, () ->
                rdsService.failoverGlobalCluster("gdb", "arn:aws:rds:us-east-1:123456789012:cluster:nope",
                        true, null, null));
        assertEquals("DBClusterNotFoundFault", notMember.getErrorCode());
        AwsException bothFlags = assertThrows(AwsException.class, () ->
                rdsService.failoverGlobalCluster("gdb", PRIMARY_ARN, true, true, null));
        assertEquals("InvalidParameterCombination", bothFlags.getErrorCode());

        GlobalCluster failedOver = rdsService.failoverGlobalCluster("gdb", "gdb-primary", true, null, null);
        assertEquals(List.of(PRIMARY_ARN), writers(failedOver), "a plain identifier resolves in the request Region");
    }

    @Test
    void removalAndDeletionFollowTheDocumentedOrder() {
        rdsService.createGlobalCluster("gdb", null, "aurora-postgresql", null, null, null, true, Map.of(), null);
        createGlobalMember("gdb", "gdb-primary", null, "admin", "password");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");
        createGlobalMember("gdb", "gdb-secondary", "eu-west-1", null, null);

        AwsException primaryFirst = assertThrows(AwsException.class, () ->
                rdsService.removeFromGlobalCluster("gdb", PRIMARY_ARN, null));
        assertEquals("InvalidGlobalClusterStateFault", primaryFirst.getErrorCode());
        AwsException deletePrimary = assertThrows(AwsException.class, () ->
                rdsService.deleteDbCluster("gdb-primary"));
        assertEquals("InvalidDBClusterStateFault", deletePrimary.getErrorCode());
        AwsException withMembers = assertThrows(AwsException.class, () -> rdsService.deleteGlobalCluster("gdb"));
        assertEquals("InvalidGlobalClusterStateFault", withMembers.getErrorCode());

        GlobalCluster afterSecondary = rdsService.removeFromGlobalCluster("gdb", SECONDARY_ARN, null);
        assertEquals(1, afterSecondary.getMembers().size());
        assertNull(rdsService.getDbCluster("gdb-secondary", "eu-west-1").getGlobalClusterIdentifier(),
                "a removed cluster is standalone");
        AwsException notMember = assertThrows(AwsException.class, () ->
                rdsService.removeFromGlobalCluster("gdb", SECONDARY_ARN, null));
        assertEquals("DBClusterNotFoundFault", notMember.getErrorCode());

        // Deleting a member cluster detaches it; the primary is last and deletion protection holds.
        rdsService.deleteDbCluster("gdb-primary");
        assertTrue(rdsService.describeGlobalCluster("gdb").getMembers().isEmpty());
        AwsException protectedGlobal = assertThrows(AwsException.class, () -> rdsService.deleteGlobalCluster("gdb"));
        assertEquals("InvalidGlobalClusterStateFault", protectedGlobal.getErrorCode());
        assertTrue(protectedGlobal.getMessage().contains("deletion protection"));
        rdsService.modifyGlobalCluster("gdb", null, false, null, null);
        assertEquals("deleting", rdsService.deleteGlobalCluster("gdb").getStatus());
        AwsException gone = assertThrows(AwsException.class, () -> rdsService.describeGlobalCluster("gdb"));
        assertEquals("GlobalClusterNotFoundFault", gone.getErrorCode());
        assertTrue(rdsService.listGlobalClusters().isEmpty());
    }

    @Test
    void modifyGlobalClusterRenamesAndUpgradesItsMembers() {
        rdsService.createGlobalCluster("gdb", null, "aurora-postgresql", "15.4", null, null, null, Map.of(), null);
        createGlobalMember("gdb", "gdb-primary", null, "admin", "password");

        GlobalCluster renamed = rdsService.modifyGlobalCluster("gdb", "GDB-Renamed", true, null, null);
        assertEquals("gdb-renamed", renamed.getGlobalClusterIdentifier());
        assertEquals("arn:aws:rds::123456789012:global-cluster:gdb-renamed", renamed.getGlobalClusterArn());
        assertTrue(renamed.isDeletionProtection());
        assertEquals("gdb-renamed", rdsService.getDbCluster("gdb-primary").getGlobalClusterIdentifier());
        assertThrows(AwsException.class, () -> rdsService.describeGlobalCluster("gdb"));

        AwsException major = assertThrows(AwsException.class, () ->
                rdsService.modifyGlobalCluster("gdb-renamed", null, null, "16.3", null));
        assertEquals("InvalidParameterCombination", major.getErrorCode());
        GlobalCluster upgraded = rdsService.modifyGlobalCluster("gdb-renamed", null, null, "16.3", true);
        assertEquals("16.3", upgraded.getEngineVersion());
        assertEquals("16.3", rdsService.getDbCluster("gdb-primary").getEngineVersion());

        rdsService.createGlobalCluster("other", null, "aurora-mysql", null, null, null, null, Map.of(), null);
        AwsException taken = assertThrows(AwsException.class, () ->
                rdsService.modifyGlobalCluster("gdb-renamed", "other", null, null, null));
        assertEquals("GlobalClusterAlreadyExistsFault", taken.getErrorCode());
    }

    @Test
    void customClusterEndpointFollowsTheClusterNamesWriterAndAddress() {
        rdsService.createDbCluster("Mixed-Cluster", "aurora-postgresql", "16.3", "admin", "password", "appdb", false, null);
        for (String member : List.of("Writer-1", "Reader-1")) {
            rdsService.createDbInstance(member, "aurora-postgresql", "16.3",
                    null, null, "appdb", "db.r5.large",
                    20, false, null, null, "Mixed-Cluster", null, false, false, null,
                    Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults());
        }

        // The cluster is found under its own spelling, and a member named in other capitals is
        // stored as the cluster spells it.
        DbClusterEndpoint created = rdsService.createDbClusterEndpoint("us-east-1", "Mixed-Cluster", "reports",
                "READER", List.of("READER-1"), null, Map.of());
        assertEquals(List.of("Reader-1"), created.getStaticMembers());

        // After a failover the new writer drops out of the READER endpoint, as Aurora adjusts it.
        rdsService.failoverDbCluster("Mixed-Cluster", "Reader-1", "us-east-1");
        DbClusterEndpoint afterFailover = rdsService.describeDbClusterEndpoints("us-east-1", null, "reports",
                Map.of(), null, null).endpoints().getFirst();
        assertEquals(List.of(), afterFailover.getStaticMembers());
        // A modify that leaves the lists alone still succeeds, and a failback makes the member a
        // reader of the endpoint again, since failover never removed it from the stored list.
        DbClusterEndpoint retyped = rdsService.modifyDbClusterEndpoint("us-east-1", "reports", "READER", null, null);
        assertEquals(List.of(), retyped.getStaticMembers());
        rdsService.failoverDbCluster("Mixed-Cluster", "Writer-1", "us-east-1");
        assertEquals(List.of("Reader-1"), rdsService.describeDbClusterEndpoints("us-east-1", null, "reports",
                Map.of(), null, null).endpoints().getFirst().getStaticMembers());

        // The address follows the cluster's endpoint rather than the one stored at create.
        rdsService.getDbCluster("Mixed-Cluster").setEndpoint(new DbEndpoint("moved.example", 7099));
        DbClusterEndpoint moved = rdsService.describeDbClusterEndpoints("us-east-1", null, "reports",
                Map.of(), null, null).endpoints().getFirst();
        assertEquals("moved.example", moved.getEndpoint());
    }

    @Test
    void customClusterEndpointMutationsRequireAurora() {
        rdsService.createDbCluster("plain", "postgres", "17.5", "admin", "password", "appdb", false, null);

        AwsException createError = assertThrows(AwsException.class, () ->
                rdsService.createDbClusterEndpoint("us-east-1", "plain", "reports", "ANY",
                        List.of(), List.of(), Map.of()));
        assertEquals("InvalidParameterValue", createError.getErrorCode());
        assertEquals(Set.of("WRITER", "READER"), rdsService.describeDbClusterEndpoints(
                        "us-east-1", "plain", null, Map.of(), null, null).endpoints().stream()
                .map(DbClusterEndpoint::getEndpointType)
                .collect(Collectors.toSet()));

        DbCluster aurora = rdsService.createDbCluster(
                "aurora", "aurora-postgresql", "16.3", "admin", "password", "appdb", false, null);
        rdsService.createDbClusterEndpoint("us-east-1", "aurora", "legacy", "ANY",
                List.of(), List.of(), Map.of());
        aurora.setEngineIdentifier("postgres");

        AwsException modifyError = assertThrows(AwsException.class, () ->
                rdsService.modifyDbClusterEndpoint("us-east-1", "legacy", "READER", null, null));
        assertEquals("InvalidParameterValue", modifyError.getErrorCode());
        List<DbClusterEndpoint> existing = rdsService.describeDbClusterEndpoints(
                "us-east-1", "aurora", null, Map.of(), null, null).endpoints();
        assertEquals(Set.of("WRITER", "READER", "CUSTOM"), existing.stream()
                .map(DbClusterEndpoint::getEndpointType)
                .collect(Collectors.toSet()));
        assertEquals("deleting", rdsService.deleteDbClusterEndpoint("us-east-1", "legacy").getStatus());

        aurora.setEngineIdentifier(null);
        AwsException legacyCreateError = assertThrows(AwsException.class, () ->
                rdsService.createDbClusterEndpoint("us-east-1", "aurora", "restored", "ANY",
                        List.of(), List.of(), Map.of()));
        assertEquals("InvalidParameterValue", legacyCreateError.getErrorCode());
        assertEquals(2, rdsService.describeDbClusterEndpoints(
                "us-east-1", "aurora", null, Map.of(), null, null).endpoints().size());
    }

    @Test
    void failoverDbClusterMovesTheWriterRole() {
        rdsService.createDbCluster("aurora", "aurora-postgresql", "16.3", "admin", "password", "appdb", false, null);
        AwsException noMembers = assertThrows(AwsException.class, () ->
                rdsService.failoverDbCluster("aurora", null, null));
        assertEquals("InvalidDBClusterStateFault", noMembers.getErrorCode());

        rdsService.createDbInstance("writer", "aurora-postgresql", "16.3", null, null, null,
                "db.r6g.large", 0, false, null, null, "aurora", null, false);
        assertEquals("writer", rdsService.getDbCluster("aurora").resolveWriterIdentifier());
        AwsException noReader = assertThrows(AwsException.class, () ->
                rdsService.failoverDbCluster("aurora", null, null));
        assertEquals("InvalidDBClusterStateFault", noReader.getErrorCode());

        rdsService.createDbInstance("reader", "aurora-postgresql", "16.3", null, null, null,
                "db.r6g.large", 0, false, null, null, "aurora", null, false);
        assertEquals("writer", rdsService.getDbCluster("aurora").resolveWriterIdentifier(),
                "a second member joins as a reader");
        assertEquals("reader", rdsService.failoverDbCluster("aurora", null, null).resolveWriterIdentifier());
        assertEquals("writer", rdsService.failoverDbCluster("aurora", "writer", null).resolveWriterIdentifier());

        AwsException alreadyWriter = assertThrows(AwsException.class, () ->
                rdsService.failoverDbCluster("aurora", "writer", null));
        assertEquals("InvalidDBInstanceState", alreadyWriter.getErrorCode());
        AwsException stranger = assertThrows(AwsException.class, () ->
                rdsService.failoverDbCluster("aurora", "nope", null));
        assertEquals("InvalidDBInstanceState", stranger.getErrorCode());

        // Losing the writer promotes the remaining member.
        rdsService.deleteDbInstance("writer");
        assertEquals("reader", rdsService.getDbCluster("aurora").resolveWriterIdentifier());
    }

    // ── Certificates ──────────────────────────────────────────────────────────

    private DbInstance createInstanceWithCa(String id, String caCertificateIdentifier) {
        return rdsService.createDbInstance(id, "postgres", "16.3", "admin", "password", "appdb", "db.t3.micro",
                20, false, null, null, null, null, false, false, null, Map.of(), List.of(), null, "us-east-1",
                true, DbInstanceSettings.defaults().withCaCertificateIdentifier(caCertificateIdentifier));
    }

    private static List<String> certificateIds(RdsService.CertificatePage page) {
        return page.certificates().stream().map(RdsService.Certificate::certificateIdentifier).toList();
    }

    /** The values the AWS CLI reference's describe-certificates example gives for us-west-2. */
    @Test
    void certificatesAreTheRegionsCasAsAwsReportsThem() {
        RdsService.CertificatePage page = rdsService.describeCertificates("us-west-2", null, null, null);
        assertEquals(List.of("rds-ca-ecc384-g1", "rds-ca-rsa2048-g1", "rds-ca-rsa4096-g1"), certificateIds(page));
        assertEquals("rds-ca-rsa2048-g1", page.defaultForNewLaunches());
        assertNull(page.marker());
        RdsService.Certificate rsa2048 = page.certificates().get(1);
        assertEquals("7c40cb42714b6fdb2b296f9bbd0e8bb364436a76", rsa2048.thumbprint());
        assertEquals(Instant.parse("2021-05-24T21:59:00Z"), rsa2048.validFrom());
        assertEquals(Instant.parse("2061-05-24T22:59:00Z"), rsa2048.validTill());
        assertEquals("arn:aws:rds:us-west-2::cert:rds-ca-rsa2048-g1", rsa2048.certificateArn());
        assertFalse(rsa2048.customerOverride());
        assertNull(rsa2048.customerOverrideValidTill());
        assertEquals("2ee3dcc06e50192559b13929e73484354f23387d", page.certificates().get(0).thumbprint());
        assertEquals("19da4f2af579a8ae1f6a0fa77aa5befd874b4cab", page.certificates().get(2).thumbprint());

        // Each Region has its own CAs.
        assertNotEquals(rsa2048.thumbprint(), rdsService.describeCertificates("us-east-1", null, null, null)
                .certificates().get(1).thumbprint());
    }

    @Test
    void certificatesFilterByIdentifierWithoutRegardToCaseAndPage() {
        assertEquals(List.of("rds-ca-ecc384-g1"), certificateIds(
                rdsService.describeCertificates("us-east-1", "RDS-CA-ECC384-G1", null, null)));
        AwsException unknown = assertThrows(AwsException.class,
                () -> rdsService.describeCertificates("us-east-1", "rds-ca-2019", null, null));
        assertEquals("CertificateNotFound", unknown.getErrorCode());
        assertEquals(404, unknown.getHttpStatus());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.describeCertificates("us-east-1", null, 19, null)).getErrorCode());
        assertEquals(List.of("rds-ca-rsa4096-g1"), certificateIds(
                rdsService.describeCertificates("us-east-1", null, 20, "2")));
    }

    @Test
    void aRegionWithoutVendoredCertificatesUsesUsEast1sUnderItsOwnArn() {
        RdsService.Certificate custom = rdsService.describeCertificates("xx-custom-1", "rds-ca-rsa2048-g1", null,
                null).certificates().get(0);
        RdsService.Certificate usEast1 = rdsService.describeCertificates("us-east-1", "rds-ca-rsa2048-g1", null,
                null).certificates().get(0);
        assertEquals(usEast1.thumbprint(), custom.thumbprint());
        assertEquals("arn:aws:rds:xx-custom-1::cert:rds-ca-rsa2048-g1", custom.certificateArn());
    }

    /** The user guide lists six Regions without rds-ca-rsa4096-g1 and rds-ca-ecc384-g1; Mumbai is one. */
    @Test
    void aRegionWithoutTheNewerCasOffersOnlyRsa2048() {
        assertEquals(List.of("rds-ca-rsa2048-g1"),
                certificateIds(rdsService.describeCertificates("ap-south-1", null, null, null)));
        assertEquals("CertificateNotFound", assertThrows(AwsException.class,
                () -> rdsService.describeCertificates("ap-south-1", "rds-ca-ecc384-g1", null, null)).getErrorCode());
        assertEquals("CertificateNotFound", assertThrows(AwsException.class,
                () -> rdsService.modifyCertificates("ap-south-1", "rds-ca-rsa4096-g1", null)).getErrorCode());
    }

    @Test
    void modifyCertificatesSetsAndRemovesTheDefaultForNewInstances() {
        RdsService.Certificate set = rdsService.modifyCertificates("us-east-1", "RDS-CA-ECC384-G1", null);
        assertEquals("rds-ca-ecc384-g1", set.certificateIdentifier());
        assertTrue(set.customerOverride());
        assertEquals(set.validTill(), set.customerOverrideValidTill());

        RdsService.CertificatePage page = rdsService.describeCertificates("us-east-1", null, null, null);
        assertEquals("rds-ca-ecc384-g1", page.defaultForNewLaunches());
        assertEquals(List.of(true, false, false),
                page.certificates().stream().map(RdsService.Certificate::customerOverride).toList());
        // The override is the account's in this Region only.
        assertEquals("rds-ca-rsa2048-g1",
                rdsService.describeCertificates("us-west-2", null, null, null).defaultForNewLaunches());

        RdsService.Certificate removed = rdsService.modifyCertificates("us-east-1", null, true);
        assertEquals("rds-ca-ecc384-g1", removed.certificateIdentifier());
        assertFalse(removed.customerOverride());
        assertEquals("rds-ca-rsa2048-g1",
                rdsService.describeCertificates("us-east-1", null, null, null).defaultForNewLaunches());

        for (Executable both : List.<Executable>of(
                () -> rdsService.modifyCertificates("us-east-1", "rds-ca-rsa4096-g1", true),
                () -> rdsService.modifyCertificates("us-east-1", null, null),
                () -> rdsService.modifyCertificates("us-east-1", "", false))) {
            assertEquals("InvalidParameterCombination", assertThrows(AwsException.class, both).getErrorCode());
        }
        assertEquals("CertificateNotFound", assertThrows(AwsException.class,
                () -> rdsService.modifyCertificates("us-east-1", "rds-ca-2015", null)).getErrorCode());
        assertEquals("rds-ca-rsa2048-g1",
                rdsService.describeCertificates("us-east-1", null, null, null).defaultForNewLaunches());
    }

    @Test
    void anInstanceTakesItsCaOrTheAccountsDefaultAndCanChangeIt() {
        assertEquals("rds-ca-rsa2048-g1", createInstanceWithCa("plain", null).getCaCertificateIdentifier());
        rdsService.modifyCertificates("us-east-1", "rds-ca-ecc384-g1", null);
        assertEquals("rds-ca-ecc384-g1", createInstanceWithCa("after-override", null).getCaCertificateIdentifier());
        DbInstance explicit = createInstanceWithCa("explicit", "RDS-CA-RSA4096-G1");
        assertEquals("rds-ca-rsa4096-g1", explicit.getCaCertificateIdentifier());
        // The instance keeps the CA it was given when the default moves again.
        rdsService.modifyCertificates("us-east-1", null, true);
        assertEquals("rds-ca-ecc384-g1", rdsService.getDbInstance("after-override").getCaCertificateIdentifier());

        RdsService.InstanceCertificate details = rdsService.instanceCertificate(explicit);
        assertEquals("rds-ca-rsa4096-g1", details.caIdentifier());
        assertEquals(rdsService.describeCertificates("us-east-1", "rds-ca-rsa4096-g1", null, null)
                .certificates().get(0).validTill(), details.validTill());

        AwsException unknown = assertThrows(AwsException.class, () -> createInstanceWithCa("refused", "rds-ca-2019"));
        assertEquals("CertificateNotFound", unknown.getErrorCode());
        assertEquals("DBInstanceNotFound", assertThrows(AwsException.class,
                () -> rdsService.getDbInstance("refused")).getErrorCode());

        DbInstanceSettings change = DbInstanceSettings.unchanged().withCaCertificateIdentifier("rds-ca-ecc384-g1");
        assertEquals("rds-ca-ecc384-g1", rdsService.modifyDbInstance("plain", null, null, null, null, null,
                "us-east-1", null, change).getCaCertificateIdentifier());
        DbInstanceSettings bad = DbInstanceSettings.unchanged().withCaCertificateIdentifier("rds-ca-2019");
        assertEquals("CertificateNotFound", assertThrows(AwsException.class, () -> rdsService.modifyDbInstance(
                "plain", null, null, null, null, null, "us-east-1", null, bad)).getErrorCode());
        assertEquals("rds-ca-ecc384-g1", rdsService.getDbInstance("plain").getCaCertificateIdentifier());
        // A modify that leaves the CA out, or sends it blank, keeps it.
        assertEquals("rds-ca-ecc384-g1", rdsService.modifyDbInstance("plain", null, true, null)
                .getCaCertificateIdentifier());
        DbInstanceSettings blank = DbInstanceSettings.unchanged().withCaCertificateIdentifier("");
        assertEquals("rds-ca-ecc384-g1", rdsService.modifyDbInstance("plain", null, null, null, null, null,
                "us-east-1", null, blank).getCaCertificateIdentifier());
    }

    @Test
    void anInstanceStoredWithoutACaReportsRdsDefaultNotTheOverride() {
        DbInstance legacy = createInstanceWithCa("legacy", null);
        legacy.setCaCertificateIdentifier(null);
        // An override applies only to instances created after it.
        rdsService.modifyCertificates("us-east-1", "rds-ca-rsa4096-g1", null);
        assertEquals("rds-ca-rsa2048-g1", rdsService.instanceCertificate(legacy).caIdentifier());
    }

    @Test
    void restoresAndReplicasTakeACa() {
        createPostgresSource("ca-source");
        when(containerManager.createPostgresSnapshot(any(), eq("admin"))).thenReturn("DUMP");
        rdsService.createDbSnapshot("ca-snapshot", "ca-source");

        assertEquals("rds-ca-ecc384-g1", rdsService.restoreDbInstanceFromDbSnapshot("ca-restored", "ca-snapshot",
                null, null, false, null, List.of(), Map.of(), "us-east-1", null, null, null, "rds-ca-ecc384-g1")
                .getCaCertificateIdentifier());
        assertEquals("rds-ca-rsa2048-g1", rdsService.restoreDbInstanceFromDbSnapshot("ca-default", "ca-snapshot",
                null, null, false, null, List.of(), Map.of(), "us-east-1").getCaCertificateIdentifier());
        assertEquals("CertificateNotFound", assertThrows(AwsException.class, () ->
                rdsService.restoreDbInstanceFromDbSnapshot("ca-refused", "ca-snapshot", null, null, false, null,
                        List.of(), Map.of(), "us-east-1", null, null, null, "rds-ca-2019")).getErrorCode());

        assertEquals("rds-ca-rsa4096-g1", rdsService.createDbInstanceReadReplica(new ReadReplicaRequest(
                "ca-replica", "ca-source", null, null, null, null, null, null, null, null, null, null, null, null,
                null, Map.of(), null, "rds-ca-rsa4096-g1"), null).getCaCertificateIdentifier());

        assertEquals("rds-ca-ecc384-g1", rdsService.restoreDbInstanceToPointInTime(new PointInTimeRestoreRequest(
                "ca-pitr", "ca-source", null, null, null, true, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, Map.of(), null, "rds-ca-ecc384-g1"), "us-east-1")
                .getCaCertificateIdentifier());
    }

    // ── DB proxy endpoints ────────────────────────────────────────────────────

    private DbProxy proxyForEndpoints(String name, String engineFamily) {
        return rdsService.createDbProxy(name, engineFamily, true, false, PROXY_ROLE_ARN,
                PROXY_SUBNET_IDS, List.of("sg-proxy"), PROXY_AUTH, Map.of());
    }

    private DbProxyEndpoint addProxyEndpoint(String proxyName, String endpointName, String targetRole) {
        return rdsService.createDbProxyEndpoint("us-east-1", proxyName, endpointName, PROXY_SUBNET_IDS,
                List.of("sg-endpoint"), targetRole, null, Map.of());
    }

    private static List<String> endpointNames(RdsService.ProxyEndpointPage page) {
        return page.endpoints().stream().map(DbProxyEndpoint::getDbProxyEndpointName).toList();
    }

    @Test
    void proxyEndpointIsCreatedDescribedRenamedAndDeleted() {
        DbProxy proxy = proxyForEndpoints("app-proxy", "POSTGRESQL");

        DbProxyEndpoint reader = rdsService.createDbProxyEndpoint("us-east-1", "app-proxy", "reader",
                PROXY_SUBNET_IDS, List.of("sg-endpoint"), "READ_ONLY", null, Map.of("team", "data"));
        assertEquals("READ_ONLY", reader.getTargetRole());
        assertEquals("available", reader.getStatus());
        assertEquals("IPV4", reader.getEndpointNetworkType());
        assertEquals(proxy.getEndpoint(), reader.getEndpoint());
        assertEquals(proxy.getVpcId(), reader.getVpcId());
        assertFalse(reader.isDefault());
        assertTrue(reader.getDbProxyEndpointArn()
                .startsWith("arn:aws:rds:us-east-1:123456789012:db-proxy-endpoint:prx-endpoint-"));

        RdsService.ProxyEndpointPage page = rdsService.describeDbProxyEndpoints("us-east-1", "app-proxy", null,
                null, null);
        assertEquals(List.of("default", "reader"), endpointNames(page));
        DbProxyEndpoint byDefault = page.endpoints().get(0);
        assertTrue(byDefault.isDefault());
        assertEquals("READ_WRITE", byDefault.getTargetRole());
        assertNull(byDefault.getDbProxyEndpointArn());
        assertEquals(proxy.getEndpoint(), byDefault.getEndpoint());
        assertEquals(List.of("sg-proxy"), byDefault.getVpcSecurityGroupIds());
        assertNull(page.marker());

        DbProxyEndpoint renamed = rdsService.modifyDbProxyEndpoint("us-east-1", "reader", "analytics",
                List.of("sg-other"));
        assertEquals("analytics", renamed.getDbProxyEndpointName());
        assertEquals(List.of("sg-other"), renamed.getVpcSecurityGroupIds());
        assertEquals(reader.getDbProxyEndpointArn(), renamed.getDbProxyEndpointArn());
        AwsException oldName = assertThrows(AwsException.class,
                () -> rdsService.describeDbProxyEndpoints("us-east-1", null, "reader", null, null));
        assertEquals("DBProxyEndpointNotFoundFault", oldName.getErrorCode());

        // Leaving the security groups out keeps them.
        assertEquals(List.of("sg-other"), rdsService.modifyDbProxyEndpoint("us-east-1", "analytics", null, null)
                .getVpcSecurityGroupIds());

        assertEquals("deleting", rdsService.deleteDbProxyEndpoint("us-east-1", "analytics").getStatus());
        assertEquals(List.of("default"), endpointNames(
                rdsService.describeDbProxyEndpoints("us-east-1", "app-proxy", null, null, null)));
        AwsException gone = assertThrows(AwsException.class,
                () -> rdsService.deleteDbProxyEndpoint("us-east-1", "analytics"));
        assertEquals("DBProxyEndpointNotFoundFault", gone.getErrorCode());
    }

    /**
     * A restore can bring a proxy back on a new host. Every endpoint follows it, not only the
     * default one built from the proxy.
     */
    @Test
    void proxyEndpointsReportTheProxysHostAfterARestoreMovesIt() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        RdsService service = proxyStoreService(regionResolver, config, proxies, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        service.createDbProxy("app-proxy", "POSTGRESQL", true, false, PROXY_ROLE_ARN, PROXY_SUBNET_IDS,
                List.of(), PROXY_AUTH, Map.of());
        service.createDbProxyEndpoint("us-east-1", "app-proxy", "reader", PROXY_SUBNET_IDS, List.of(),
                "READ_ONLY", null, Map.of());

        // Each step moves the proxy to a new host first, so no answer can carry an earlier one.
        moveProxyHost(proxies, "us-east-1::app-proxy", "proxy-restored-1.internal");
        RdsService.ProxyEndpointPage page = service.describeDbProxyEndpoints("us-east-1", "app-proxy", null,
                null, null);
        assertEquals(List.of("proxy-restored-1.internal", "proxy-restored-1.internal"),
                page.endpoints().stream().map(DbProxyEndpoint::getEndpoint).toList());
        moveProxyHost(proxies, "us-east-1::app-proxy", "proxy-restored-2.internal");
        assertEquals("proxy-restored-2.internal", service.modifyDbProxyEndpoint("us-east-1", "reader", null, null)
                .getEndpoint());
        moveProxyHost(proxies, "us-east-1::app-proxy", "proxy-restored-3.internal");
        assertEquals("proxy-restored-3.internal", service.deleteDbProxyEndpoint("us-east-1", "reader").getEndpoint());
    }

    private static void moveProxyHost(InMemoryStorage<String, DbProxy> proxies, String key, String host) {
        DbProxy restored = proxies.get(key).orElseThrow();
        restored.setEndpointHost(host);
        proxies.put(key, restored);
    }

    /** A missing required member is MissingParameter, checked before any lookup, and changes nothing. */
    @Test
    void proxyEndpointRequiredMembersAreMissingParameter() {
        proxyForEndpoints("app-proxy", "POSTGRESQL");
        addProxyEndpoint("app-proxy", "kept", null);

        List<Map.Entry<String, Executable>> missing = List.of(
                Map.entry("DBProxyName", () -> rdsService.createDbProxyEndpoint("us-east-1", null, "ep",
                        PROXY_SUBNET_IDS, List.of(), null, null, Map.of())),
                Map.entry("DBProxyEndpointName", () -> rdsService.createDbProxyEndpoint("us-east-1", "app-proxy",
                        "", PROXY_SUBNET_IDS, List.of(), null, null, Map.of())),
                Map.entry("VpcSubnetIds", () -> rdsService.createDbProxyEndpoint("us-east-1", "app-proxy", "ep",
                        List.of(), List.of(), null, null, Map.of())),
                // Reported as missing before the unknown proxy is looked up.
                Map.entry("VpcSubnetIds", () -> rdsService.createDbProxyEndpoint("us-east-1", "absent", "ep",
                        null, List.of(), null, null, Map.of())),
                Map.entry("DBProxyEndpointName", () -> rdsService.modifyDbProxyEndpoint("us-east-1", null,
                        "renamed", List.of("sg-x"))),
                Map.entry("DBProxyEndpointName", () -> rdsService.deleteDbProxyEndpoint("us-east-1", " ")));
        for (Map.Entry<String, Executable> c : missing) {
            AwsException e = assertThrows(AwsException.class, c.getValue(), c.getKey());
            assertEquals("MissingParameter", e.getErrorCode(), c.getKey());
            assertEquals("The request must contain the parameter " + c.getKey() + ".", e.getMessage());
            assertEquals(400, e.getHttpStatus());
        }
        assertEquals(List.of("default", "kept"), endpointNames(
                rdsService.describeDbProxyEndpoints("us-east-1", "app-proxy", null, null, null)));
    }

    @Test
    void proxyEndpointRequestsAreCheckedAgainstTheModel() {
        proxyForEndpoints("app-proxy", "POSTGRESQL");
        proxyForEndpoints("mssql-proxy", "SQLSERVER");
        addProxyEndpoint("app-proxy", "taken", null);

        Map<String, Executable> refused = new LinkedHashMap<>();
        refused.put("DBProxyNotFoundFault", () -> addProxyEndpoint("absent", "ep", null));
        refused.put("InvalidParameterValue", () -> addProxyEndpoint("app-proxy", "1st", null));
        refused.put("DBProxyEndpointAlreadyExistsFault", () -> addProxyEndpoint("app-proxy", "taken", null));
        refused.put("InvalidParameterCombination", () -> addProxyEndpoint("mssql-proxy", "ro", "READ_ONLY"));
        refused.put("InvalidSubnet", () -> rdsService.createDbProxyEndpoint("us-east-1", "app-proxy", "ep",
                List.of("subnet-missing"), List.of(), null, null, Map.of()));
        for (Map.Entry<String, Executable> c : refused.entrySet()) {
            assertEquals(c.getKey(), assertThrows(AwsException.class, c.getValue()).getErrorCode(), c.getKey());
        }
        for (Executable invalid : List.<Executable>of(
                () -> addProxyEndpoint("app-proxy", "a--b", null),
                () -> addProxyEndpoint("app-proxy", "ends-", null),
                () -> addProxyEndpoint("app-proxy", "e".repeat(64), null),
                () -> addProxyEndpoint("app-proxy", "ep", "WRITER"),
                // The default VPC carries no IPv6 block, so an IPv6 endpoint cannot be placed in it.
                () -> rdsService.createDbProxyEndpoint("us-east-1", "app-proxy", "ep", PROXY_SUBNET_IDS,
                        List.of(), null, "IPV6", Map.of()))) {
            assertEquals("InvalidParameterValue", assertThrows(AwsException.class, invalid).getErrorCode());
        }
        // An unknown network type is refused for what it is, before any VPC check.
        AwsException networkType = assertThrows(AwsException.class, () -> rdsService.createDbProxyEndpoint(
                "us-east-1", "app-proxy", "ep", PROXY_SUBNET_IDS, List.of(), null, "IPV5", Map.of()));
        assertEquals("InvalidParameterValue", networkType.getErrorCode());
        assertTrue(networkType.getMessage().contains("EndpointNetworkType must be IPV4, IPV6, or DUAL"),
                networkType.getMessage());
        // The name is the default endpoint's, which every proxy already has.
        assertEquals("DBProxyEndpointAlreadyExistsFault", assertThrows(AwsException.class,
                () -> addProxyEndpoint("app-proxy", "default", null)).getErrorCode());
        // Names are unique across the account's proxies, not per proxy.
        assertEquals("DBProxyEndpointAlreadyExistsFault", assertThrows(AwsException.class,
                () -> addProxyEndpoint("mssql-proxy", "taken", null)).getErrorCode());
        assertEquals("READ_WRITE", addProxyEndpoint("mssql-proxy", "rw", null).getTargetRole());
    }

    @Test
    void aProxyHoldsAtMostTwentyEndpoints() {
        proxyForEndpoints("app-proxy", "POSTGRESQL");
        for (int i = 1; i < 20; i++) {
            addProxyEndpoint("app-proxy", "ep" + i, null);
        }
        addProxyEndpoint("app-proxy", "ep20", null);
        AwsException full = assertThrows(AwsException.class, () -> addProxyEndpoint("app-proxy", "ep21", null));
        assertEquals("DBProxyEndpointQuotaExceededFault", full.getErrorCode());
    }

    @Test
    void theDefaultProxyEndpointCannotBeChangedAndARenameCannotTakeAName() {
        proxyForEndpoints("app-proxy", "POSTGRESQL");
        addProxyEndpoint("app-proxy", "first", null);
        addProxyEndpoint("app-proxy", "second", null);

        assertEquals("InvalidDBProxyEndpointStateFault", assertThrows(AwsException.class,
                () -> rdsService.modifyDbProxyEndpoint("us-east-1", "default", "renamed", null)).getErrorCode());
        assertEquals("InvalidDBProxyEndpointStateFault", assertThrows(AwsException.class,
                () -> rdsService.deleteDbProxyEndpoint("us-east-1", "default")).getErrorCode());
        assertEquals("DBProxyEndpointAlreadyExistsFault", assertThrows(AwsException.class,
                () -> rdsService.modifyDbProxyEndpoint("us-east-1", "first", "second", null)).getErrorCode());
        assertEquals("DBProxyEndpointAlreadyExistsFault", assertThrows(AwsException.class,
                () -> rdsService.modifyDbProxyEndpoint("us-east-1", "first", "default", null)).getErrorCode());
        assertEquals("DBProxyEndpointNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.modifyDbProxyEndpoint("us-east-1", "absent", null, null)).getErrorCode());
        assertEquals(List.of("default", "first", "second"), endpointNames(
                rdsService.describeDbProxyEndpoints("us-east-1", "app-proxy", null, null, null)));
    }

    @Test
    void anEndpointOnAProxyThatIsNotAvailableIsRefused() {
        InMemoryStorage<String, DbProxy> proxies = new InMemoryStorage<>();
        rdsService = proxyStoreService(regionResolver, config, proxies, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>());
        proxyForEndpoints("app-proxy", "POSTGRESQL");
        addProxyEndpoint("app-proxy", "before", null);
        String key = proxies.keys().iterator().next();
        DbProxy stored = proxies.get(key).orElseThrow();
        stored.setStatus("modifying");
        proxies.put(key, stored);

        assertEquals("InvalidDBProxyStateFault", assertThrows(AwsException.class,
                () -> addProxyEndpoint("app-proxy", "ep", null)).getErrorCode());
        assertEquals("InvalidDBProxyStateFault", assertThrows(AwsException.class,
                () -> rdsService.modifyDbProxyEndpoint("us-east-1", "before", "after", null)).getErrorCode());
    }

    @Test
    void deletingAProxyDeletesItsEndpoints() {
        proxyForEndpoints("proxy-a", "POSTGRESQL");
        proxyForEndpoints("proxy-b", "POSTGRESQL");
        addProxyEndpoint("proxy-a", "shared-name", null);
        addProxyEndpoint("proxy-b", "b-endpoint", null);

        rdsService.deleteDbProxy("proxy-a", "us-east-1");

        assertEquals(List.of("default", "b-endpoint"), endpointNames(
                rdsService.describeDbProxyEndpoints("us-east-1", null, null, null, null)));
        assertEquals("DBProxyEndpointNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.deleteDbProxyEndpoint("us-east-1", "shared-name")).getErrorCode());
        // The deleted proxy's endpoint name is free again.
        assertEquals("proxy-b", addProxyEndpoint("proxy-b", "shared-name", null).getDbProxyName());
    }

    @Test
    void proxyEndpointsPageAndFilterByName() {
        proxyForEndpoints("proxy-a", "POSTGRESQL");
        proxyForEndpoints("proxy-b", "POSTGRESQL");
        for (int i = 10; i < 30; i++) {
            addProxyEndpoint("proxy-a", "a" + i, null);
        }
        for (int i = 10; i < 15; i++) {
            addProxyEndpoint("proxy-b", "b" + i, null);
        }

        RdsService.ProxyEndpointPage first = rdsService.describeDbProxyEndpoints("us-east-1", null, null, 20, null);
        assertEquals(20, first.endpoints().size());
        assertEquals("default", first.endpoints().get(0).getDbProxyEndpointName());
        assertEquals("proxy-a", first.endpoints().get(0).getDbProxyName());
        assertNotNull(first.marker());
        RdsService.ProxyEndpointPage second = rdsService.describeDbProxyEndpoints("us-east-1", null, null, 20,
                first.marker());
        assertEquals(List.of("a29", "default", "b10", "b11", "b12", "b13", "b14"), endpointNames(second));
        assertNull(second.marker());

        assertEquals(List.of("b12"), endpointNames(
                rdsService.describeDbProxyEndpoints("us-east-1", null, "b12", null, null)));
        assertEquals("DBProxyEndpointNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.describeDbProxyEndpoints("us-east-1", "proxy-a", "b12", null, null))
                .getErrorCode());
        assertEquals("DBProxyNotFoundFault", assertThrows(AwsException.class,
                () -> rdsService.describeDbProxyEndpoints("us-east-1", "absent", null, null, null)).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> rdsService.describeDbProxyEndpoints("us-east-1", null, null, 19, null)).getErrorCode());
    }

    @Test
    void proxyEndpointTagsRoundTripAndItDefaultsToTheVpcsDefaultSecurityGroup() {
        DbProxy proxy = proxyForEndpoints("app-proxy", "POSTGRESQL");
        // Picking the group out of the VPC is Ec2Service's job, covered in Ec2ServiceTest.
        vpcDefaultGroup(proxy.getVpcId(), "sg-vpc-default");

        DbProxyEndpoint endpoint = rdsService.createDbProxyEndpoint("us-east-1", "app-proxy", "ep",
                PROXY_SUBNET_IDS, List.of(), null, null, Map.of("env", "dev"));
        assertEquals(List.of("sg-vpc-default"), endpoint.getVpcSecurityGroupIds());

        String arn = endpoint.getDbProxyEndpointArn();
        assertEquals(Map.of("env", "dev"), rdsService.listTagsForResource(arn));
        rdsService.addTagsToResource(arn, Map.of("team", "data"));
        rdsService.removeTagsFromResource(arn, List.of("env"));
        assertEquals(Map.of("team", "data"), rdsService.listTagsForResource(arn));
    }

    private static final String MANAGE_CONFLICT = "MasterUserPassword and ManageMasterUserPassword are mutually "
            + "exclusive. Specify only one of these parameters.";
    private static final String KEY_WITHOUT_MANAGE = "You can't specify MasterUserSecretKmsKeyId without also "
            + "specifying ManageMasterUserPassword as true.";

    private static final String INVALID_PASSWORD_CHARACTERS = "The parameter MasterUserPassword is not a valid "
            + "password. Only printable ASCII characters besides '/', '@', '\"', ' ' may be used.";

    private static final String UNMANAGE_NEEDS_PASSWORD = "You must specify MasterUserPassword when you stop "
            + "managing the master user password with Amazon Web Services Secrets Manager.";

    private RdsService managedClusterService() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-U");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), any(), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        return managedClusterService(secretsManager, null);
    }

    private RdsService managedClusterService(SecretsManagerService secretsManager, String kmsKeyId) {
        when(config.services().rds().mock()).thenReturn(true);
        RdsService service = newService(containerManager, proxyManager,
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), secretsManager);
        service.createDbCluster("c1", "aurora-postgresql", "16.3", "admin", null,
                "omni", false, null, null, null, false, "us-east-1", null, null, null, true, kmsKeyId);
        return service;
    }

    @Test
    void modifyDbClusterRefusesUnmanagingWithoutAPassword() {
        RdsService service = managedClusterService();
        assertManagedPasswordRefusal("InvalidParameterCombination", UNMANAGE_NEEDS_PASSWORD,
                () -> service.modifyDbCluster("c1", null, null, null, null, null, false, null, "us-east-1"));
        assertNotNull(service.getDbCluster("c1", "us-east-1").getMasterUserSecretArn());
    }

    @Test
    void modifyDbClusterRefusesUnmanagingWithATooShortPasswordAndKeepsTheSecret() {
        RdsService service = managedClusterService();
        for (String shortPassword : new String[] {"", "   ", "abc"}) {
            assertManagedPasswordRefusal("InvalidParameterValue",
                    "The parameter MasterUserPassword is not a valid password because it is shorter than 8 characters.",
                    () -> service.modifyDbCluster("c1", shortPassword, null, null, null, null, false, null,
                            "us-east-1"));
            assertNotNull(service.getDbCluster("c1", "us-east-1").getMasterUserSecretArn());
        }
    }

    @Test
    void modifyDbClusterRefusesUnmanagingWithAPasswordHoldingAForbiddenCharacter() {
        RdsService service = managedClusterService();
        for (String password : new String[] {"        ", "abcd/efgh", "abcd@efgh", "abcd\"efgh", "abcd efgh",
                "abcd\u00e9efgh"}) {
            assertManagedPasswordRefusal("InvalidParameterValue", INVALID_PASSWORD_CHARACTERS,
                    () -> service.modifyDbCluster("c1", password, null, null, null, null, false, null,
                            "us-east-1"));
        }
        assertNotNull(service.getDbCluster("c1", "us-east-1").getMasterUserSecretArn());
    }

    @Test
    void modifyDbClusterReportsTheConflictBeforeAMissingCluster() {
        assertManagedPasswordRefusal("InvalidParameterValue", MANAGE_CONFLICT,
                () -> rdsService.modifyDbCluster("missing", "Other123!", null, null, null, null, true, null,
                        "us-east-1"));
    }

    @Test
    void modifyDbClusterAcceptsUnmanagingWithAPassword() {
        assertUnmanagedWith("Other123!");
    }

    @Test
    void modifyDbClusterAcceptsUnmanagingWithAnEightCharacterPassword() {
        assertUnmanagedWith("Abcd1234");
    }

    private void assertUnmanagedWith(String password) {
        SecretsManagerService secrets = realSecretsForOptOut();
        RdsService service = managedClusterService(secrets, null);
        String arn = service.getDbCluster("c1", "us-east-1").getMasterUserSecretArn();
        assertNotNull(arn);

        DbCluster modified = service.modifyDbCluster("c1", password, null, null, null, null, false, null,
                "us-east-1");

        assertAll(
                () -> assertEquals(password, modified.getMasterPassword()),
                () -> assertNull(modified.getMasterUserSecretArn()),
                () -> assertNull(modified.getMasterUserSecretStatus()),
                () -> assertNull(modified.getMasterUserSecretKmsKeyId()),
                () -> assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                        () -> secrets.getSecretValue(arn, null, null, "us-east-1")).getErrorCode()));
    }

    @Test
    void modifyDbClusterAcceptsFalseWithoutAPasswordOnAnUnmanagedCluster() {
        createUnmanagedCluster();
        assertDoesNotThrow(() -> rdsService.modifyDbCluster("c1", null, null, null, null, null, false, null,
                "us-east-1"));
    }

    private void createUnmanagedCluster() {
        rdsService.createDbCluster("c1", "aurora-postgresql", "16.3", "admin", "Secret123!",
                "omni", false, null, null, null, false, "us-east-1", null, null, null, false, null);
    }

    private void assertManagedPasswordRefusal(String code, String message, Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals(code, e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    @Test
    void createDbInstanceRefusesManagedAndSuppliedPassword() {
        assertManagedPasswordRefusal("InvalidParameterValue", MANAGE_CONFLICT,
                () -> rdsService.createDbInstance("mydb", "postgres", "13", "admin", "Secret123!",
                        "dbname", "db.t3.micro", 20, true, null, null, null, true, null));
    }

    @Test
    void createDbInstanceRefusesSecretKeyWithoutManagement() {
        assertManagedPasswordRefusal("InvalidParameterCombination", KEY_WITHOUT_MANAGE,
                () -> rdsService.createDbInstance("mydb", "postgres", "13", "admin", "Secret123!",
                        "dbname", "db.t3.micro", 20, true, null, null, null, false, "kms-key-1"));
    }

    @Test
    void createDbClusterRefusesManagedAndSuppliedPassword() {
        assertManagedPasswordRefusal("InvalidParameterValue", MANAGE_CONFLICT,
                () -> rdsService.createDbCluster("c1", "aurora-postgresql", "16.3", "admin", "Secret123!",
                        "omni", false, null, null, null, false, "us-east-1", null, null, null, true, null));
    }

    @Test
    void createDbClusterRefusesSecretKeyWithoutManagement() {
        assertManagedPasswordRefusal("InvalidParameterCombination", KEY_WITHOUT_MANAGE,
                () -> rdsService.createDbCluster("c1", "aurora-postgresql", "16.3", "admin", "Secret123!",
                        "omni", false, null, null, null, false, "us-east-1", null, null, null, false, "kms-key-1"));
    }

    @Test
    void modifyDbClusterRefusesManagedAndSuppliedPassword() {
        createUnmanagedCluster();
        assertManagedPasswordRefusal("InvalidParameterValue", MANAGE_CONFLICT,
                () -> rdsService.modifyDbCluster("c1", "Other123!", null, null, null, null, true, null, "us-east-1"));
    }

    @Test
    void modifyDbClusterRefusesSecretKeyWithoutManagement() {
        createUnmanagedCluster();
        assertManagedPasswordRefusal("InvalidParameterCombination", KEY_WITHOUT_MANAGE,
                () -> rdsService.modifyDbCluster("c1", null, null, null, null, null, null, "kms-key-1", "us-east-1"));
    }

    @Test
    void modifyDbClusterAcceptsSecretKeyOnAnAlreadyManagedCluster() {
        SecretsManagerService secretsManager = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:123456789012:secret:rds!cluster-M");
        when(secretsManager.createSecret(any(), any(), eq(null), any(), eq("kms-key-1"), any(), eq("rds"), eq("us-east-1")))
                .thenReturn(secret);
        RdsService service = managedClusterService(secretsManager, "kms-key-1");

        assertDoesNotThrow(() -> service.modifyDbCluster("c1", null, null,
                null, null, null, null, "kms-key-1", "us-east-1"));
    }
}
