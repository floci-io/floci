package io.floci.aws.services.elasticache;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerHandle;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.container.ElastiCacheMemcachedContainerManager;
import io.floci.aws.services.elasticache.container.ValkeyClusterFormation;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheClusterStatus;
import io.floci.aws.services.elasticache.model.CacheParameterGroup;
import io.floci.aws.services.elasticache.model.ClusterNode;
import io.floci.aws.services.elasticache.model.ElastiCacheUser;
import io.floci.aws.services.elasticache.model.ElastiCacheUserGroup;
import io.floci.aws.services.elasticache.model.Endpoint;
import io.floci.aws.services.elasticache.model.ParameterGroupChange;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroupSettings;
import io.floci.aws.services.elasticache.model.ReplicationGroupStatus;
import io.floci.aws.services.elasticache.proxy.ElastiCacheAuthProxy;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.core.type.TypeReference;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElastiCacheServiceTest {

    private ElastiCacheService service;
    private KmsService kmsService;
    private ElastiCacheContainerManager containerManager;
    private ElastiCacheProxyManager proxyManager;
    private EmulatorConfig config;
    private ValkeyClusterFormation clusterFormation;
    private StorageFactory storageFactory;
    private ElastiCacheMemcachedContainerManager memcachedContainerManager;
    private Ec2Service ec2Service;
    private ElastiCacheProvisioningIds provisioningIds;
    private Event<ReplicationGroupDeleted> groupDeleted;

    @BeforeEach
    void setUp() {
        containerManager = mock(ElastiCacheContainerManager.class);
        proxyManager = mock(ElastiCacheProxyManager.class);
        provisioningIds = new ElastiCacheProvisioningIds();
        storageFactory = mock(StorageFactory.class);
        config = mock(EmulatorConfig.class);

        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig ecConfig = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.elasticache()).thenReturn(ecConfig);
        when(ecConfig.proxyBasePort()).thenReturn(16379);
        when(ecConfig.proxyMaxPort()).thenReturn(16399);
        when(ecConfig.defaultImage()).thenReturn("valkey/valkey:8");
        when(ecConfig.defaultMemcachedImage()).thenReturn("memcached:1.6");
        when(config.hostname()).thenReturn(Optional.of("localhost"));

        // Keyed by file name, as the real StorageFactory is: it hands the second caller of a path
        // the first caller's backend, which is what lets the two services share one id namespace.
        Map<String, AccountAwareStorageBackend<?>> backendsByFile = new ConcurrentHashMap<>();
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                backendsByFile.computeIfAbsent(inv.getArgument(1),
                        file -> AccountAwareStorageBackend.inMemory("000000000000")));
        memcachedContainerManager = mock(ElastiCacheMemcachedContainerManager.class);
        when(memcachedContainerManager.tryStart(anyString(), anyString(), any())).thenReturn(null);
        when(containerManager.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379));
        doNothing().when(proxyManager).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());
        ec2Service = mock(Ec2Service.class);
        kmsService = mock(KmsService.class);
        when(kmsService.describeKey(any(), any())).thenThrow(
                new AwsException("NotFoundException", "Key not found", 404));
        clusterFormation = mock(ValkeyClusterFormation.class);
        groupDeleted = mock(Event.class);
        service = new ElastiCacheService(containerManager, memcachedContainerManager, proxyManager, clusterFormation,
                storageFactory, config, ec2Service, new RegionResolver("us-east-1", "000000000000"),
                kmsService, mock(CloudWatchLogsService.class), provisioningIds, groupDeleted);
    }

    @Test
    void resetStopsProxiesBeforeContainersAndReleasesPorts() {
        CacheCluster before = service.createCacheCluster(cacheClusterRequest("before-reset", "redis", 1));
        Resettable reset = assertInstanceOf(Resettable.class, service);
        reset.beforeReset();
        reset.clear();

        InOrder teardown = inOrder(proxyManager, containerManager, memcachedContainerManager);
        teardown.verify(proxyManager).stopAllForReset();
        teardown.verify(containerManager).stopAllForReset();
        teardown.verify(memcachedContainerManager).stopAllForReset();

        CacheCluster after = service.createCacheCluster(cacheClusterRequest("after-reset", "redis", 1));
        assertEquals(before.getConfigurationEndpoint().port(), after.getConfigurationEndpoint().port());
    }

    @Test
    void deletingAReplicationGroupAnnouncesItsArn() {
        ReplicationGroup group = service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");

        service.deleteReplicationGroup("grp");

        verify(groupDeleted).fire(new ReplicationGroupDeleted(group.getArn()));
        assertThrows(AwsException.class, () -> service.deleteReplicationGroup("grp"));
        verify(groupDeleted, times(1)).fire(any());
    }

    @Test
    void proxyPortExhaustionSurfacesModeledCapacityFault() {
        // A one-port range: the first replication group claims it, so the second must fail with
        // the botocore/smithy-modeled fault for CreateReplicationGroup — wire code
        // InsufficientCacheClusterCapacity at HTTP 400 (Sender) — not the invented
        // InsufficientReplicationGroupCapacity/503 that no SDK can map.
        ElastiCacheContainerManager cm = mock(ElastiCacheContainerManager.class);
        ElastiCacheProxyManager pm = mock(ElastiCacheProxyManager.class);
        StorageFactory sf = mock(StorageFactory.class);
        EmulatorConfig cfg = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig sc = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig ec = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(cfg.services()).thenReturn(sc);
        when(sc.elasticache()).thenReturn(ec);
        when(ec.proxyBasePort()).thenReturn(17000);
        when(ec.proxyMaxPort()).thenReturn(17000);
        when(ec.defaultImage()).thenReturn("valkey/valkey:8");
        when(cfg.hostname()).thenReturn(Optional.of("localhost"));
        when(sf.create(anyString(), anyString(), any())).thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        when(cm.start(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379));
        doNothing().when(pm).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());
        ElastiCacheService svc = new ElastiCacheService(cm,
                memcachedContainerManager, pm, mock(ValkeyClusterFormation.class),
                sf, cfg, mock(Ec2Service.class),
                new RegionResolver("us-east-1", "000000000000"),
                mock(KmsService.class), mock(CloudWatchLogsService.class), provisioningIds, mock(Event.class));

        svc.createReplicationGroup("g1", "d", AuthMode.PASSWORD, null, "us-east-1");

        AwsException ex = assertThrows(AwsException.class,
                () -> svc.createReplicationGroup("g2", "d", AuthMode.PASSWORD, null, "us-east-1"));
        assertEquals("InsufficientCacheClusterCapacity", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void userAndUserGroupTagsPersistAndCanBeMutatedByArn() {
        ElastiCacheUser defaultUser = service.createUser("default-user", "default", AuthMode.PASSWORD,
                List.of("password"), "on ~* +@all", "redis");
        ElastiCacheUser taggedUser = service.createUser("tagged-user", "tagged", AuthMode.PASSWORD,
                List.of("password"), "on ~* +@all", "redis", Map.of("owner", "platform"));
        assertEquals(Map.of("owner", "platform"), taggedUser.getTags());

        ElastiCacheUserGroup taggedGroup = service.createUserGroup("tagged-group", "redis",
                List.of(defaultUser.getUserId()), "us-east-1", Map.of("team", "cache"));
        assertEquals(Map.of("team", "cache"), taggedGroup.getTags());

        service.addTagsToResource(taggedUser.getArn(), Map.of("environment", "test"), "us-east-1");
        assertEquals(Map.of("owner", "platform", "environment", "test"),
                service.getUser("tagged-user").getTags());
        service.removeTagsFromResource(taggedUser.getArn(), List.of("owner"), "us-east-1");
        assertEquals(Map.of("environment", "test"), service.getUser("tagged-user").getTags());

        service.addTagsToResource(taggedGroup.getArn(), Map.of("environment", "test"), "us-east-1");
        assertEquals(Map.of("team", "cache", "environment", "test"),
                service.getUserGroup("tagged-group").getTags());
    }

    /**
     * IAM reads the tags ElastiCache keeps on a resource by its ARN, as a copy, from the resource the handlers act on:
     * a user by its id whatever Region the ARN names, a parameter group in the ARN's Region. An ARN of another account,
     * or naming nothing it holds, has none, and reading one leaves no lock.
     */
    @Test
    void storedTagsReadTheResourceTheArnNames() {
        ElastiCacheUser user = service.createUser("iam-user", "iam", AuthMode.PASSWORD,
                List.of("password"), "on ~* +@all", "redis", Map.of("team", "blue"));
        service.createCacheParameterGroup("iam-params", "redis7", "tags", Map.of("team", "red"));
        String group = "arn:aws:elasticache:us-east-1:000000000000:parametergroup:iam-params";

        assertEquals(Map.of("team", "blue"), service.storedTags(user.getArn()));
        assertEquals(Map.of("team", "red"), service.storedTags(group));
        service.storedTags(user.getArn()).put("forged", "yes");
        assertEquals(Map.of("team", "blue"), service.storedTags(user.getArn()));

        // The handlers find a user by its id whatever Region a request names, so IAM reads the one they act on.
        assertEquals(Map.of("team", "blue"), service.storedTags(user.getArn().replace(":us-east-1:", ":eu-west-1:")));

        int locks = service.heldLocks();
        assertEquals(Map.of(), service.storedTags(user.getArn().replace(":000000000000:", ":111122223333:")));
        assertEquals(Map.of(), service.storedTags(group.replace(":us-east-1:", ":eu-west-1:")));
        for (String kind : List.of("replicationgroup", "cluster", "snapshot", "subnetgroup", "parametergroup",
                "usergroup", "user", "reserved-instance")) {
            assertEquals(Map.of(), service.storedTags("arn:aws:elasticache:us-east-1:000000000000:" + kind + ":none"));
        }
        assertEquals(Map.of(), service.storedTags("not-an-arn"));
        assertEquals(locks, service.heldLocks());
    }

    /**
     * A user stored before keys carried the account is the default account's: IAM reads its tags in place, for that
     * account alone, so a request naming it, allowed or not, leaves it under its key.
     */
    @Test
    void storedTagsReadALegacyUserInPlace() {
        InMemoryStorage<String, ElastiCacheUser> raw = new InMemoryStorage<>();
        ElastiCacheUser legacy = new ElastiCacheUser("legacy-user", "legacy", AuthMode.PASSWORD, List.of("password"),
                "on ~* +@all", "redis", "active", Instant.now());
        legacy.setArn("arn:aws:elasticache:us-east-1:000000000000:user:legacy-user");
        legacy.setTags(new LinkedHashMap<>(Map.of("team", "blue")));
        raw.put("legacy-user", legacy);
        StorageFactory legacyStorage = mock(StorageFactory.class);
        when(legacyStorage.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        AccountAwareStorageBackend<ElastiCacheUser> legacyUsers = new AccountAwareStorageBackend<>(raw, null,
                "000000000000");
        when(legacyStorage.create(anyString(), eq("elasticache-users.json"), any()))
                .thenAnswer(inv -> legacyUsers);
        ElastiCacheService withLegacy = new ElastiCacheService(containerManager,
                memcachedContainerManager, proxyManager, clusterFormation,
                legacyStorage, config, ec2Service, new RegionResolver("us-east-1", "000000000000"),
                kmsService, mock(CloudWatchLogsService.class), provisioningIds, mock(Event.class));

        assertEquals(Map.of("team", "blue"), withLegacy.storedTags(legacy.getArn()));
        assertEquals(Set.of("legacy-user"), raw.keys());
    }

    @Test
    void tagResourceRejectsSameIdResourceFromAnotherRegion() {
        ElastiCacheUser user = service.createUser("regional-user", "regional", AuthMode.PASSWORD,
                List.of("password"), "on ~* +@all", "redis");
        String foreignRegionArn = user.getArn().replace(":us-east-1:", ":eu-west-1:");

        AwsException error = assertThrows(AwsException.class,
                () -> service.addTagsToResource(foreignRegionArn, Map.of("env", "test"), "eu-west-1"));

        assertEquals("UserNotFound", error.getErrorCode());
        assertTrue(service.getUser("regional-user").getTags().isEmpty());
    }

    @Test
    void tagMutationsUseAwsInvalidArnErrorCode() {
        AwsException addError = assertThrows(AwsException.class,
                () -> service.addTagsToResource("not-an-arn", Map.of("env", "test"), "us-east-1"));
        AwsException removeError = assertThrows(AwsException.class,
                () -> service.removeTagsFromResource("not-an-arn", List.of("env"), "us-east-1"));

        assertEquals("InvalidARN", addError.getErrorCode());
        assertEquals("InvalidARN", removeError.getErrorCode());
        assertEquals(400, addError.getHttpStatus());
        assertEquals(400, removeError.getHttpStatus());
    }

    @Test
    void tagMutationsReportMissingSubnetGroupWithAwsFaultCode() {
        String arn = "arn:aws:elasticache:us-east-1:000000000000:subnetgroup:missing-tag-subnet";

        AwsException addError = assertThrows(AwsException.class,
                () -> service.addTagsToResource(arn, Map.of("env", "test"), "us-east-1"));
        AwsException removeError = assertThrows(AwsException.class,
                () -> service.removeTagsFromResource(arn, List.of("env"), "us-east-1"));

        assertEquals("CacheSubnetGroupNotFoundFault", addError.getErrorCode());
        assertEquals("CacheSubnetGroupNotFoundFault", removeError.getErrorCode());
        assertEquals(400, addError.getHttpStatus());
        assertEquals(400, removeError.getHttpStatus());
    }

    @Test
    void tagWritesWaitForParameterGroupDeletion() throws Exception {
        String name = "tag-delete-race-pg";
        String arn = "arn:aws:elasticache:us-east-1:000000000000:parametergroup:" + name;
        service.createCacheParameterGroup(name, "redis7", "tagged", Map.of());

        Field locksField = ElastiCacheService.class.getDeclaredField("parameterGroupLocks");
        locksField.setAccessible(true);
        // Each group's monitor is keyed by its Region and name, as the group is.
        Object monitor = ((ConcurrentHashMap<?, ?>) locksField.get(service)).get("us-east-1::" + name);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicReference<Thread> writer = new AtomicReference<>();
        try {
            Future<String> tag;
            synchronized (monitor) {
                tag = pool.submit(() -> {
                    writer.set(Thread.currentThread());
                    try {
                        service.addTagsToResource(arn, Map.of("env", "test"), "us-east-1");
                        return "tagged";
                    } catch (AwsException error) {
                        return error.getErrorCode();
                    }
                });
                long ownerId = Thread.currentThread().threadId();
                await().atMost(Duration.ofSeconds(5)).until(() -> {
                    Thread thread = writer.get();
                    ThreadInfo info = thread == null ? null
                            : ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
                    return tag.isDone() || info != null && info.getThreadState() == Thread.State.BLOCKED
                            && info.getLockOwnerId() == ownerId && info.getLockInfo() != null
                            && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor)
                            && info.getLockInfo().getClassName().equals(monitor.getClass().getName());
                });
                assertFalse(tag.isDone(), "tagging bypassed the parameter-group lifecycle lock");
                service.deleteCacheParameterGroup(name);
            }
            assertEquals("CacheParameterGroupNotFound", tag.get(5, TimeUnit.SECONDS));
            assertTrue(service.findParameterGroup(name).isEmpty());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS), "tag writer did not terminate");
        }
    }

    @Test
    void tagResourceDerivesPartitionFromRequestedRegion() {
        ElastiCacheUserGroup group = service.createUserGroup("gov-group", "valkey", List.of(),
                "us-gov-west-1");

        service.addTagsToResource(group.getArn(), Map.of("env", "gov"), "us-gov-west-1");

        assertEquals(Map.of("env", "gov"), service.getUserGroup("gov-group").getTags());
    }

    @Test
    void tagMutationsSupportCacheClustersAndParameterGroups() {
        CacheCluster cluster = service.createCacheCluster(cacheClusterRequest("tag-cluster", "redis", 1));
        CacheParameterGroup parameterGroup = service.createCacheParameterGroup(
                "tag-pg", "redis7", "tagged parameter group", Map.of("owner", "platform"));

        service.addTagsToResource(cluster.getArn(), Map.of("environment", "test"), "us-east-1");
        service.removeTagsFromResource(cluster.getArn(), List.of("environment"), "us-east-1");
        assertTrue(service.findCacheClusters("tag-cluster").getFirst().getTags().isEmpty());

        service.addTagsToResource("arn:aws:elasticache:us-east-1:000000000000:parametergroup:tag-pg",
                Map.of("environment", "test"), "us-east-1");
        assertEquals(Map.of("owner", "platform", "environment", "test"),
                service.findParameterGroup(parameterGroup.getName()).orElseThrow().getTags());

        AwsException wrongRegion = assertThrows(AwsException.class, () -> service.addTagsToResource(
                "arn:aws:elasticache:eu-west-1:000000000000:parametergroup:tag-pg",
                Map.of("wrong", "region"), "eu-west-1"));
        assertEquals("CacheParameterGroupNotFound", wrongRegion.getErrorCode());
        assertFalse(service.findParameterGroup("tag-pg").orElseThrow().getTags().containsKey("wrong"));
    }

    @Test
    void singleArgAuthMatchesDefaultUserOnly() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");

        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUser("other-user-id", "other", AuthMode.PASSWORD,
                List.of("other-pass"), "on ~* +@all", null);

        service.modifyReplicationGroup("grp",
                List.of("default-user-id", "other-user-id"), null);

        // Single-arg AUTH with default user's password should succeed
        assertTrue(service.validatePassword("grp", null, "default-pass"));

        // Single-arg AUTH with other user's password should fail
        assertFalse(service.validatePassword("grp", null, "other-pass"),
                "AUTH <password> must only match the 'default' user per Redis 6+ ACL spec");
    }

    @Test
    void twoArgAuthMatchesNamedUser() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");

        service.createUser("other-user-id", "other", AuthMode.PASSWORD,
                List.of("other-pass"), "on ~* +@all", null);

        service.modifyReplicationGroup("grp", List.of("other-user-id"), null);

        // Two-arg AUTH with correct username + password should succeed
        assertTrue(service.validatePassword("grp", "other", "other-pass"));

        // Two-arg AUTH with wrong username should fail
        assertFalse(service.validatePassword("grp", "wrong", "other-pass"));
    }

    @Test
    void userGroupMembersAuthenticateAndMembershipChangesApplyAtOnce() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUser("app-user-id", "app", AuthMode.PASSWORD,
                List.of("app-pass"), "on ~* +@all", null);
        ElastiCacheUserGroup userGroup = service.createUserGroup("App-Group", "redis",
                List.of("default-user-id", "app-user-id"), "us-east-1");
        assertEquals("app-group", userGroup.getUserGroupId());

        service.modifyReplicationGroup("grp", List.of("App-Group"), null);
        ReplicationGroup group = service.getReplicationGroup("grp");
        assertEquals(Set.of("app-group"), group.getUserGroupIds());
        assertTrue(group.getAssociatedUserIds().isEmpty());
        assertTrue(service.validatePassword("grp", "app", "app-pass"));
        assertTrue(service.validatePassword("grp", null, "default-pass"));

        service.modifyUserGroup("app-group", null, List.of("app-user-id"), null);
        assertFalse(service.validatePassword("grp", "app", "app-pass"));
        service.modifyUserGroup("app-group", List.of("app-user-id"), null, null);
        assertTrue(service.validatePassword("grp", "app", "app-pass"));

        AwsException inUse = assertThrows(AwsException.class, () -> service.deleteUserGroup("app-group"));
        assertEquals("InvalidUserGroupState", inUse.getErrorCode());

        service.modifyReplicationGroup("grp", null, List.of("app-group"));
        assertFalse(service.validatePassword("grp", "app", "app-pass"));
        service.deleteUserGroup("app-group");
        assertEquals("UserGroupNotFound",
                assertThrows(AwsException.class, () -> service.getUserGroup("app-group")).getErrorCode());
    }

    @Test
    void setUserGroupMembersReplacesCompleteMembershipAndEngine() {
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUser("app-user-id", "app", AuthMode.PASSWORD,
                List.of("app-pass"), "on ~* +@all", null);
        service.createUser("extra-user-id", "extra", AuthMode.PASSWORD,
                List.of("extra-pass"), "on ~* +@all", null);
        service.createUserGroup("set-grp", "redis", List.of("default-user-id", "app-user-id"), "us-east-1");

        ElastiCacheUserGroup updated = service.setUserGroupMembers("set-grp",
                List.of("default-user-id", "extra-user-id"), "redis");
        assertEquals(Set.of("default-user-id", "extra-user-id"), updated.getUserIds());
        assertEquals("redis", updated.getEngine());

        ElastiCacheUserGroup fetched = service.getUserGroup("set-grp");
        assertEquals(Set.of("default-user-id", "extra-user-id"), fetched.getUserIds());
    }

    @Test
    void setUserGroupMembersRejectsInvalidEngineOrMissingDefaultUserForRedis() {
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUser("app-user-id", "app", AuthMode.PASSWORD,
                List.of("app-pass"), "on ~* +@all", null);
        service.createUserGroup("val-grp", "redis", List.of("default-user-id"), "us-east-1");

        AwsException exMissing = assertThrows(AwsException.class,
                () -> service.setUserGroupMembers("val-grp", List.of("app-user-id"), "redis"));
        assertEquals("DefaultUserRequired", exMissing.getErrorCode());

        AwsException exEngine = assertThrows(AwsException.class,
                () -> service.setUserGroupMembers("val-grp", List.of("default-user-id"), "unknown"));
        assertEquals("InvalidParameterValue", exEngine.getErrorCode());
    }

    @Test
    void userGroupNeedsInTransitEncryptionOnTheReplicationGroup() {
        service.createReplicationGroup("open", "test", AuthMode.NO_AUTH, null, "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUserGroup("grp-users", "redis", List.of("default-user-id"), "us-east-1");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.modifyReplicationGroup("open", List.of("grp-users"), null));
        assertEquals("InvalidParameterCombination", refused.getErrorCode());
        assertTrue(service.getReplicationGroup("open").getUserGroupIds().isEmpty());
    }

    @Test
    void requiredTransitEncryptionDropsTheUnencryptedConnectionsPreferredTook() {
        service.createReplicationGroup("open", "test", AuthMode.NO_AUTH, null, "us-east-1");

        service.modifyReplicationGroup("open", null, null,
                new ReplicationGroupSettings(null, null, null, null, "preferred", true));
        verify(proxyManager, never()).dropUnencryptedConnections(anyString());

        service.modifyReplicationGroup("open", null, null,
                new ReplicationGroupSettings(null, null, null, null, "required"));
        service.modifyReplicationGroup("open", null, null, ReplicationGroupSettings.unchanged());

        verify(proxyManager, times(1)).dropUnencryptedConnections("open");
    }

    @Test
    void createReplicationGroupRejectsAnUnknownUserGroupBeforeProvisioning() {
        ElastiCacheService.CreateReplicationGroupRequest request = new ElastiCacheService.CreateReplicationGroupRequest(
                "grp", "test", AuthMode.IAM, null, "us-east-1", "redis", null, null, null, null, null,
                null, null, null, null, null, null, ReplicationGroupSettings.defaults(), Map.of(),
                List.of("missing-group"), null);

        AwsException refused = assertThrows(AwsException.class, () -> service.createReplicationGroup(request));

        assertEquals("UserGroupNotFound", refused.getErrorCode());
        verify(containerManager, never()).tryStart(anyString(), anyString(), any());
    }

    @Test
    void userGroupMembersDecideEachUsersAuthenticationMode() {
        service.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest(
                "grp", "test", AuthMode.IAM, null, "us-east-1", "redis", "7.0",
                null, null, null, null, null, null, null, null, null, null, new ReplicationGroupSettings(null, null, null, null, null, true), Map.of(), null, null));
        assertFalse(service.hasMembers("grp"),
                "a cache with no users associated keeps the group level authentication mode");

        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUser("iam-app", "iam-app", AuthMode.IAM, List.of(), "on ~* +@all", null);
        service.createUserGroup("iam-users", "redis", List.of("default-user-id", "iam-app"), "us-east-1");
        service.modifyReplicationGroup("grp", List.of("iam-users"), null);

        assertTrue(service.hasMembers("grp"));
        assertEquals(AuthMode.IAM, service.memberAuthMode("grp", "iam-app"));
        assertEquals(AuthMode.PASSWORD, service.memberAuthMode("grp", "default"),
                "a password user cannot connect with an IAM token");
        assertNull(service.memberAuthMode("grp", "anyone"));

        service.modifyUserGroup("iam-users", null, List.of("iam-app"), null);
        assertNull(service.memberAuthMode("grp", "iam-app"), "removing the member revokes its access");
    }

    @Test
    void anEmptyUserGroupAdmitsNobody() {
        service.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest(
                "grp", "test", AuthMode.IAM, null, "us-east-1", "valkey", null, null, null, null, null,
                null, null, null, null, null, null, new ReplicationGroupSettings(null, null, null, null, null, true), Map.of(), null, null));
        service.createUserGroup("empty-users", "valkey", List.of(), "us-east-1");
        service.modifyReplicationGroup("grp", List.of("empty-users"), null);

        assertTrue(service.hasMembers("grp"));
        assertNull(service.memberAuthMode("grp", "default"));
        assertNull(service.memberAuthMode("grp", "anyone"));
    }

    @Test
    void aCacheOnUserGroupsNoLongerTakesItsAuthToken() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, "group-token", "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUserGroup("redis-users", "redis", List.of("default-user-id"), "us-east-1");
        assertTrue(service.validatePassword("grp", null, "group-token"));

        service.modifyReplicationGroup("grp", List.of("redis-users"), null);

        assertFalse(service.validatePassword("grp", null, "group-token"));
        assertTrue(service.validatePassword("grp", null, "default-pass"));
    }

    @Test
    void authTokenDeleteIsAllowedOnlyWhenMovingToUserGroups() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, "group-token", "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUserGroup("redis-users", "redis", List.of("default-user-id"), "us-east-1");

        AwsException refused = assertThrows(AwsException.class, () -> service.modifyReplicationGroup(
                "grp", null, null, false, true, ReplicationGroupSettings.unchanged(), null));
        assertEquals("InvalidParameterCombination", refused.getErrorCode());
        assertEquals("group-token", service.getReplicationGroup("grp").getAuthToken());

        service.modifyReplicationGroup("grp", List.of("redis-users"), null, false, true,
                ReplicationGroupSettings.unchanged(), null);
        assertNull(service.getReplicationGroup("grp").getAuthToken());

        service.modifyReplicationGroup("grp", null, List.of("redis-users"));
        ReplicationGroup group = service.getReplicationGroup("grp");
        assertEquals(AuthMode.NO_AUTH, group.getAuthMode(), "no user group and no token leaves no access control");
        assertTrue(group.isEncryptedInTransit());

        service.modifyReplicationGroup("grp", List.of("redis-users"), null);
        assertEquals(Set.of("redis-users"), service.getReplicationGroup("grp").getUserGroupIds());
    }

    @Test
    void removeUserGroupsDropsEveryUserGroupAndTheAccessControl() {
        service.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest(
                "grp", "test", AuthMode.IAM, null, "us-east-1", "redis", "7.0",
                null, null, null, null, null, null, null, null, null, null, new ReplicationGroupSettings(null, null, null, null, null, true), Map.of(), null, null));
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUserGroup("first-users", "redis", List.of("default-user-id"), "us-east-1");
        service.createUserGroup("second-users", "redis", List.of("default-user-id"), "us-east-1");
        service.modifyReplicationGroup("grp", List.of("first-users", "second-users"), null);

        service.modifyReplicationGroup("grp", null, null, true, false, ReplicationGroupSettings.unchanged(), null);

        ReplicationGroup group = service.getReplicationGroup("grp");
        assertTrue(group.getUserGroupIds().isEmpty());
        assertEquals(AuthMode.NO_AUTH, group.getAuthMode());
        assertTrue(group.isEncryptedInTransit());
        assertFalse(service.hasMembers("grp"));
    }

    @Test
    void modifyReplicationGroupReplacesSecurityGroupsOnlyWhenNamed() {
        service.createReplicationGroup("grp", "test", AuthMode.NO_AUTH, null, "us-east-1");

        service.modifyReplicationGroup("grp", null, null, false, false,
                ReplicationGroupSettings.unchanged(), List.of("sg-1", "sg-2"));
        assertEquals(List.of("sg-1", "sg-2"), service.getReplicationGroup("grp").getSecurityGroupIds());

        service.modifyReplicationGroup("grp", null, null, false, false,
                ReplicationGroupSettings.unchanged(), null);
        assertEquals(List.of("sg-1", "sg-2"), service.getReplicationGroup("grp").getSecurityGroupIds());

        service.modifyReplicationGroup("grp", null, null, false, false,
                ReplicationGroupSettings.unchanged(), List.of("sg-3"));
        assertEquals(List.of("sg-3"), service.getReplicationGroup("grp").getSecurityGroupIds());
    }

    @Test
    void aTokenKeptThroughUserGroupsAppliesAgainOnceTheyAreRemoved() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, "group-token", "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUserGroup("redis-users", "redis", List.of("default-user-id"), "us-east-1");
        service.modifyReplicationGroup("grp", List.of("redis-users"), null);

        service.modifyReplicationGroup("grp", null, List.of("redis-users"));

        assertEquals(AuthMode.PASSWORD, service.getReplicationGroup("grp").getAuthMode());
        assertTrue(service.validatePassword("grp", null, "group-token"));
    }

    @Test
    void failedCreateReleasesItsUserGroupReservation() {
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUserGroup("reserved", "redis", List.of("default-user-id"), "us-east-1");
        when(containerManager.tryStart(anyString(), anyString(), any())).thenThrow(new RuntimeException("docker down"));
        ElastiCacheService.CreateReplicationGroupRequest request = new ElastiCacheService.CreateReplicationGroupRequest(
                "grp", "test", AuthMode.IAM, null, "us-east-1", "redis", null, null, null, null, null,
                null, null, null, null, null, null, ReplicationGroupSettings.defaults(), Map.of(),
                List.of("reserved"), null);

        assertThrows(RuntimeException.class, () -> service.createReplicationGroup(request));

        service.deleteUserGroup("reserved");
        assertEquals("UserGroupNotFound",
                assertThrows(AwsException.class, () -> service.getUserGroup("reserved")).getErrorCode());
    }

    @Test
    void modifyUserCannotMoveAMemberToAnEngineItsUserGroupRejects() {
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUserGroup("redis-users", "redis", List.of("default-user-id"), "us-east-1");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.modifyUser("default-user-id", null, null, null, null, "valkey"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        assertEquals("redis", service.getUser("default-user-id").getEngine());
    }

    @Test
    void modifyUserCannotDropThePasswordOfAValkeyUserGroupMember() {
        service.createUser("valkey-user-id", "vk", AuthMode.PASSWORD,
                List.of("vk-pass"), "on ~* +@all", "valkey");
        service.createUserGroup("vk-group", "valkey", List.of("valkey-user-id"), "us-east-1");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.modifyUser("valkey-user-id", AuthMode.NO_AUTH, null, null, null, null));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
        ElastiCacheUser user = service.getUser("valkey-user-id");
        assertEquals(AuthMode.PASSWORD, user.getAuthMode());
        assertEquals(List.of("vk-pass"), user.getPasswords());
    }

    @Test
    void userGroupMembershipFollowsAwsRules() {
        service.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        service.createUser("second-default-id", "default", AuthMode.PASSWORD,
                List.of("other-pass"), "on ~* +@all", null);
        service.createUser("app-user-id", "app", AuthMode.PASSWORD,
                List.of("app-pass"), "on ~* +@all", null);
        service.createUser("valkey-user-id", "vk", AuthMode.PASSWORD,
                List.of("vk-pass"), "on ~* +@all", "valkey");
        service.createUser("open-user-id", "open", AuthMode.NO_AUTH, List.of(), "on ~* +@all", null);

        assertEquals("DefaultUserRequired", assertThrows(AwsException.class,
                () -> service.createUserGroup("no-default", "redis", List.of("app-user-id"), "us-east-1")).getErrorCode());
        assertEquals("DuplicateUserName", assertThrows(AwsException.class,
                () -> service.createUserGroup("two-defaults", "redis",
                        List.of("default-user-id", "second-default-id"), "us-east-1")).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.createUserGroup("mixed", "redis",
                        List.of("default-user-id", "valkey-user-id"), "us-east-1")).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.createUserGroup("vk-open", "valkey", List.of("open-user-id"), "us-east-1")).getErrorCode());

        // a valkey user group needs no default user
        service.createUserGroup("vk-group", "valkey", List.of("valkey-user-id", "app-user-id"), "us-east-1");
        assertEquals("UserGroupAlreadyExists", assertThrows(AwsException.class,
                () -> service.createUserGroup("VK-Group", "valkey", List.of("valkey-user-id"), "us-east-1")).getErrorCode());

        service.deleteUser("app-user-id");
        assertEquals(Set.of("valkey-user-id"), service.getUserGroup("vk-group").getUserIds());
    }

    @Test
    void userErrorsUseTheBotocoreWireCodesWithoutTheFaultSuffix() {
        service.createUser("dupe-user", "dupe", AuthMode.PASSWORD, List.of("pw"), "on ~* +@all", "redis");

        AwsException duplicate = assertThrows(AwsException.class, () -> service.createUser(
                "dupe-user", "dupe", AuthMode.PASSWORD, List.of("pw"), "on ~* +@all", "redis"));
        assertEquals("UserAlreadyExists", duplicate.getErrorCode());
        assertEquals(400, duplicate.getHttpStatus());
        assertEquals("UserNotFound", assertThrows(AwsException.class, () -> service.getUser("absent")).getErrorCode());
        assertEquals("UserNotFound",
                assertThrows(AwsException.class, () -> service.listUsers("absent", null)).getErrorCode());
        assertEquals("UserNotFound", assertThrows(AwsException.class, () -> service.deleteUser("absent")).getErrorCode());
    }

    @Test
    void everyAccountHasTheBuiltInDefaultUser() {
        ElastiCacheUser user = service.getUser("default");
        assertEquals("default", user.getUserName());
        assertEquals("redis", user.getEngine());
        assertEquals("active", user.getStatus());
        assertEquals("on ~* +@all", user.getAccessString());
        assertEquals(AuthMode.NO_AUTH, user.getAuthMode());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:user:default", user.getArn());
        assertTrue(service.listUsers(null, null).stream().anyMatch(u -> "default".equals(u.getUserId())));
        assertEquals(1, service.listUsers("default", null).size());
        assertTrue(service.listUsers(null, "redis").stream().anyMatch(u -> "default".equals(u.getUserId())));
        assertEquals("UserAlreadyExists", assertThrows(AwsException.class, () -> service.createUser(
                "default", "default", AuthMode.NO_AUTH, List.of(), "on ~* +@all", "redis")).getErrorCode());
    }

    @Test
    void theBuiltInDefaultUserJoinsARedisUserGroupAndCannotBeDeleted() {
        service.createUser("app-user", "app", AuthMode.PASSWORD, List.of("pw"), "on ~* +@all", "redis");
        service.createUserGroup("with-default", "redis", List.of("default", "app-user"), "us-east-1");
        assertEquals(Set.of("default", "app-user"), service.getUserGroup("with-default").getUserIds());

        AwsException ex = assertThrows(AwsException.class, () -> service.deleteUser("default"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("default", service.getUser("default").getUserId());
        assertTrue(service.getUserGroup("with-default").getUserIds().contains("default"));

        // a custom user named default still replaces the built-in one in a group
        service.createUser("my-default", "default", AuthMode.PASSWORD, List.of("pw"), "on ~* +@all", "redis");
        service.createUserGroup("custom-default", "redis", List.of("my-default"), "us-east-1");
        assertEquals("DuplicateUserName", assertThrows(AwsException.class, () -> service.createUserGroup(
                "both-defaults", "redis", List.of("default", "my-default"), "us-east-1")).getErrorCode());
    }

    @Test
    void theBuiltInDefaultUserIsSeparatePerAccount() {
        AtomicReference<String> account = new AtomicReference<>("111111111111");
        ElastiCacheService svc = serviceWith(storageFollowing(account), containerManager, proxyManager,
                clusterFormation);
        svc.createUser("app-user", "app", AuthMode.PASSWORD, List.of("pw"), "on ~* +@all", "redis");
        ElastiCacheUser first = svc.getUser("default");

        account.set("222222222222");
        // each account holds its own record, seeded on its own first touch
        assertNotSame(first, svc.getUser("default"));
        assertEquals(List.of("default"), svc.listUsers(null, null).stream().map(ElastiCacheUser::getUserId).toList());

        account.set("111111111111");
        assertSame(first, svc.getUser("default"));
        assertEquals(Set.of("default", "app-user"), svc.listUsers(null, null).stream()
                .map(ElastiCacheUser::getUserId).collect(Collectors.toSet()));
    }

    @Test
    void createUserAsAnAccountsFirstCallFindsTheBuiltInDefaultUser() {
        ElastiCacheService svc = serviceWith(storageFollowing(new AtomicReference<>("333333333333")),
                containerManager, proxyManager, clusterFormation);
        assertEquals("UserAlreadyExists", assertThrows(AwsException.class, () -> svc.createUser(
                "default", "default", AuthMode.PASSWORD, List.of("pw"), "off -@all", "redis")).getErrorCode());
        assertEquals("on ~* +@all", svc.getUser("default").getAccessString());
    }

    @Test
    void theBuiltInDefaultUserCannotBeModified() {
        AwsException ex = assertThrows(AwsException.class, () -> service.modifyUser(
                "default", AuthMode.PASSWORD, List.of("secret"), "off -@all", null, null));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        ElastiCacheUser user = service.getUser("default");
        assertEquals(AuthMode.NO_AUTH, user.getAuthMode());
        assertEquals("on ~* +@all", user.getAccessString());

        // a custom user named default is an ordinary user
        service.createUser("my-default", "default", AuthMode.PASSWORD, List.of("pw"), "on ~* +@all", "redis");
        assertEquals("off -@all", service.modifyUser("my-default", null, null, "off -@all", null, null)
                .getAccessString());
    }

    @Test
    void singleArgAuthFallsBackToGroupAuthToken() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, "group-token", "us-east-1");

        // Single-arg AUTH with group auth token should succeed
        assertTrue(service.validatePassword("grp", null, "group-token"));
        assertTrue(service.validatePassword("grp", "default", "group-token"));

        // Single-arg AUTH with wrong password should fail
        assertFalse(service.validatePassword("grp", null, "wrong-token"));
    }

    @Test
    void validatePasswordAdmitsNoAuthUserWithAnyPassword() {
        service.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest(
                "grp-nopass", "test", AuthMode.IAM, null, "us-east-1", "redis", "7.0",
                null, null, null, null, null, null, null, null, null, null, new ReplicationGroupSettings(null, null, null, null, null, true), Map.of(), null, null));
        service.createUser("nopass-user-id", "nopass-user", AuthMode.NO_AUTH,
                List.of(), "on ~* +@all", null);
        service.modifyReplicationGroup("grp-nopass", List.of("nopass-user-id"), null);

        assertTrue(service.hasMembers("grp-nopass"));
        assertEquals(AuthMode.NO_AUTH, service.memberAuthMode("grp-nopass", "nopass-user"));
        assertTrue(service.validatePassword("grp-nopass", "nopass-user", "any-password"));
        assertTrue(service.validatePassword("grp-nopass", "nopass-user", ""));
    }

    @Test
    void memberAuthModeResolvesPasswordIamAndNoAuthUsers() {
        service.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest(
                "grp-mixed", "test", AuthMode.IAM, null, "us-east-1", "redis", "7.0",
                null, null, null, null, null, null, null, null, null, null, new ReplicationGroupSettings(null, null, null, null, null, true), Map.of(), null, null));
        service.createUser("u-def", "default", AuthMode.PASSWORD, List.of("def-pass"), "on ~* +@all", null);
        service.createUser("iam-user", "iam-user", AuthMode.IAM, List.of(), "on ~* +@all", null);
        service.createUser("u-nopass", "nopass-user", AuthMode.NO_AUTH, List.of(), "on ~* +@all", null);
        service.modifyReplicationGroup("grp-mixed", List.of("u-def", "iam-user", "u-nopass"), null);

        assertTrue(service.hasMembers("grp-mixed"));
        assertEquals(AuthMode.PASSWORD, service.memberAuthMode("grp-mixed", "default"));
        assertEquals(AuthMode.PASSWORD, service.memberAuthMode("grp-mixed", null));
        assertEquals(AuthMode.IAM, service.memberAuthMode("grp-mixed", "iam-user"));
        assertEquals(AuthMode.NO_AUTH, service.memberAuthMode("grp-mixed", "nopass-user"));
        assertNull(service.memberAuthMode("grp-mixed", "unknown-user"));
    }

    @Test
    void disabledUserCannotAuthenticateAndHasNoMemberAuthMode() {
        service.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest(
                "grp-disabled", "test", AuthMode.IAM, null, "us-east-1", "redis", "7.0",
                null, null, null, null, null, null, null, null, null, null, new ReplicationGroupSettings(null, null, null, null, null, true), Map.of(), null, null));
        service.createUser("u-def-off", "default", AuthMode.NO_AUTH, List.of(), "off -@all", null);
        service.createUser("u-pass-off", "disabled-pass", AuthMode.PASSWORD, List.of("secret"), "off -@all", null);
        service.createUser("disabled-iam", "disabled-iam", AuthMode.IAM, List.of(), "off -@all", null);
        service.createUser("u-pass-on", "enabled-pass", AuthMode.PASSWORD, List.of("secret"), "on ~* +@all", null);
        service.modifyReplicationGroup("grp-disabled",
                List.of("u-def-off", "u-pass-off", "disabled-iam", "u-pass-on"), null);

        assertTrue(service.hasMembers("grp-disabled"));

        // Disabled users have no effective memberAuthMode
        assertNull(service.memberAuthMode("grp-disabled", "default"));
        assertNull(service.memberAuthMode("grp-disabled", null));
        assertNull(service.memberAuthMode("grp-disabled", "disabled-pass"));
        assertNull(service.memberAuthMode("grp-disabled", "disabled-iam"));

        // Enabled user resolves normally
        assertEquals(AuthMode.PASSWORD, service.memberAuthMode("grp-disabled", "enabled-pass"));

        // Disabled users cannot validate password
        assertFalse(service.validatePassword("grp-disabled", "default", "any-password"));
        assertFalse(service.validatePassword("grp-disabled", null, "any-password"));
        assertFalse(service.validatePassword("grp-disabled", "disabled-pass", "secret"));

        // Enabled user validates password successfully
        assertTrue(service.validatePassword("grp-disabled", "enabled-pass", "secret"));
    }

    @Test
    void deleteUserCleansUpGroupAssociationAndHasMembers() {
        service.createReplicationGroup("grp-stale", "test", AuthMode.NO_AUTH, null, "us-east-1");
        service.createUser("uid-stale", "user-stale", AuthMode.PASSWORD, List.of("pass123"), "on ~* +@all", null);
        service.modifyReplicationGroup("grp-stale", List.of("uid-stale"), null);

        assertTrue(service.hasMembers("grp-stale"));
        assertTrue(service.getReplicationGroup("grp-stale").getAssociatedUserIds().contains("uid-stale"));

        service.deleteUser("uid-stale");

        assertFalse(service.hasMembers("grp-stale"));
        assertFalse(service.getReplicationGroup("grp-stale").getAssociatedUserIds().contains("uid-stale"));
    }

    @Test
    void modifyReplicationGroupRejectsDuplicateUserNames() {
        service.createReplicationGroup("grp-dup", "test", AuthMode.NO_AUTH, null, "us-east-1");
        service.createUser("uid-1", "same-name", AuthMode.PASSWORD, List.of("pass1"), "on ~* +@all", null);
        service.createUser("uid-2", "same-name", AuthMode.NO_AUTH, List.of(), "on ~* +@all", null);

        // Attempting to associate both users in the same call must fail with DuplicateUserName
        AwsException ex = assertThrows(AwsException.class,
                () -> service.modifyReplicationGroup("grp-dup", List.of("uid-1", "uid-2"), null));
        assertEquals("DuplicateUserName", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());

        // Associate uid-1 first
        service.modifyReplicationGroup("grp-dup", List.of("uid-1"), null);
        assertTrue(service.getReplicationGroup("grp-dup").getAssociatedUserIds().contains("uid-1"));

        // Attempting to add uid-2 with the same username must also fail
        AwsException ex2 = assertThrows(AwsException.class,
                () -> service.modifyReplicationGroup("grp-dup", List.of("uid-2"), null));
        assertEquals("DuplicateUserName", ex2.getErrorCode());
        assertEquals(400, ex2.getHttpStatus());

        // Validate password must not allow bypassing password check
        assertTrue(service.validatePassword("grp-dup", "same-name", "pass1"));
        assertFalse(service.validatePassword("grp-dup", "same-name", "wrong-pass"));
    }

    @Test
    void failedProvisioningRollsBackContainerAndReleasesProxyPort() {
        ElastiCacheContainerHandle handle =
                new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379);
        when(containerManager.tryStart(anyString(), anyString(), any())).thenReturn(handle);

        // Proxy startup blows up after the port is reserved and the container is started.
        doThrow(new RuntimeException("proxy boom"))
                .when(proxyManager).startProxy(eq("grp"), any(), anyInt(), anyString(), anyInt(), any());

        // The original failure must propagate to the caller (we clean up, then rethrow).
        assertThrows(RuntimeException.class,
                () -> service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1"));

        // Rollback stops by the exact handle, not a fresh by-id lookup.
        verify(proxyManager).stopProxy("grp");
        verify(containerManager).stop(handle);
        verify(containerManager, never()).stopByGroupId(anyString());

        // The reserved proxy port was released: a subsequent successful create reuses the base port
        // instead of skipping to the next one (which is what a leak would cause).
        doNothing().when(proxyManager)
                .startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());
        ReplicationGroup recovered =
                service.createReplicationGroup("grp2", "test", AuthMode.PASSWORD, null, "us-east-1");
        assertEquals(16379, recovered.getProxyPort(),
                "Port from the failed create must be released so the next group reuses it");
    }

    @Test
    void failedContainerStartupCleansUpContainerByIdAndReleasesPort() {
        // Models a readiness timeout: start() throws without ever returning a handle.
        doThrow(new RuntimeException("readiness boom"))
                .when(containerManager).tryStart(eq("grp"), anyString(), any());

        assertThrows(RuntimeException.class,
                () -> service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1"));

        verify(proxyManager, never()).stopProxy(anyString());
        verify(containerManager).stopByGroupId("grp");

        // The reserved proxy port was still released: a subsequent successful create reuses the base port.
        when(containerManager.tryStart(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "grp2", "localhost", 6379));
        ReplicationGroup recovered =
                service.createReplicationGroup("grp2", "test", AuthMode.PASSWORD, null, "us-east-1");
        assertEquals(16379, recovered.getProxyPort(),
                "Port from the failed create must be released so the next group reuses it");
    }

    private static ElastiCacheService.CreateReplicationGroupRequest clusterRequest(
            String groupId, Integer numNodeGroups, Integer replicasPerNodeGroup) {
        return new ElastiCacheService.CreateReplicationGroupRequest(groupId, "test",
                AuthMode.NO_AUTH, null, "us-east-1", "valkey", "8.2", "cache.t4g.micro",
                "default.valkey8.cluster.on", null, null, numNodeGroups, replicasPerNodeGroup,
                null, true, null, null, ReplicationGroupSettings.defaults(), Map.of(), null, null);
    }

    private static ElastiCacheService.CreateReplicationGroupRequest singleNodeRequest(
            String groupId, Integer port) {
        return new ElastiCacheService.CreateReplicationGroupRequest(groupId, "test",
                AuthMode.NO_AUTH, null, "us-east-1", null, null, null, null, null, null,
                null, null, null, null, null, port, ReplicationGroupSettings.defaults(), Map.of(), null, null);
    }

    // botocore models Port as an optional input on CreateReplicationGroup ("the port number on
    // which each member of the replication group accepts connections"). Ignoring it made every
    // caller that pins a port read back a different one, which Terraform treats as
    // replacement-forcing and reports as permanent drift.
    @Test
    void requestedPortIsHonoredWhenFreeAndInRange() {
        ReplicationGroup group = service.createReplicationGroup(singleNodeRequest("grp", 16390));

        assertEquals(16390, group.getProxyPort(),
                "A free, in-range requested Port must be the port the group reports");
        assertEquals(16390, group.getConfigurationEndpoint().port());
    }

    @Test
    void unpinnedCreateStillAllocatesFromTheBasePort() {
        ReplicationGroup group = service.createReplicationGroup(singleNodeRequest("grp", null));

        assertEquals(16379, group.getProxyPort(),
                "A create with no Port keeps the previous behavior of taking the base port");
    }

    @Test
    void aSecondGroupOnATakenPortIsServedElsewhereRatherThanRefused() {
        // AWS gives each cache a DNS name of its own, so 6379 is shared routinely and two groups
        // on it coexist. Floci has one host and one port namespace, so the second group cannot
        // have the port; refusing it diverged from AWS on an ordinary request, and reporting the
        // pinned port while listening elsewhere would point its endpoint at the FIRST group's
        // listener. It is served on a port of its own, and reports that port.
        service.createReplicationGroup(singleNodeRequest("grp1", 16390));

        ReplicationGroup second = service.createReplicationGroup(singleNodeRequest("grp2", 16390));

        assertEquals(16379, second.getProxyPort(),
                "The second group takes a free port rather than being refused");
        assertEquals(second.getProxyPort(), second.getConfigurationEndpoint().port(),
                "and its endpoint reports the port it is actually on, never the other group's");
    }

    @Test
    void aPortOutsideTheProxyRangeIsServedElsewhereRatherThanRefused() {
        // The range bounds what Floci may listen on. It never bounded what AWS accepts.
        ReplicationGroup group = service.createReplicationGroup(singleNodeRequest("grp", 9999));

        assertEquals(16379, group.getProxyPort());
        assertEquals(16379, group.getConfigurationEndpoint().port(),
                "An endpoint never advertises a port nothing is listening on");
    }

    // Both arms of the one range check that is left. The bound is RdsService's, applied to the
    // same argument; nothing here establishes it is ElastiCache's real AWS limit.
    @Test
    void aPortBelowTheAcceptedRangeIsRejected() {
        AwsException thrown = assertThrows(AwsException.class,
                () -> service.createReplicationGroup(singleNodeRequest("grp", 80)));

        assertEquals("InvalidParameterValue", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("1150"));
    }

    @Test
    void aPortAboveTheAcceptedRangeIsRejected() {
        AwsException thrown = assertThrows(AwsException.class,
                () -> service.createReplicationGroup(singleNodeRequest("grp", 70000)));

        assertEquals("InvalidParameterValue", thrown.getErrorCode());
        assertTrue(thrown.getMessage().contains("65535"));
    }

    @Test
    void anUnpinnedCreateStillFallsBackWhenTheBasePortIsTaken() {
        service.createReplicationGroup(singleNodeRequest("grp1", 16379));

        ReplicationGroup second = service.createReplicationGroup(singleNodeRequest("grp2", null));

        assertEquals(16380, second.getProxyPort());
    }

    @Test
    void clusterModeHonorsTheRequestedPortOnTheFirstNode() {
        // The group's Port is reported from the first node's proxy port, so that is the only
        // node whose port a caller can pin; the remaining members take whatever is free.
        stubPerNodeContainers();

        ReplicationGroup group = service.createReplicationGroup(
                new ElastiCacheService.CreateReplicationGroupRequest("grp", "test",
                        AuthMode.NO_AUTH, null, "us-east-1", "valkey", "8.2", "cache.t4g.micro",
                        "default.valkey8.cluster.on", null, null, 2, 1,
                        null, true, null, 16390, ReplicationGroupSettings.defaults(), Map.of(), null, null));

        assertEquals(16390, group.getConfigurationEndpoint().port());
        assertEquals(16390, group.getClusterNodes().getFirst().getProxyPort());
        assertEquals(4, group.getClusterNodes().stream()
                        .map(ClusterNode::getProxyPort).distinct().count(),
                "Each node must still own its own proxy port");
    }

    private void stubPerNodeContainers() {
        when(containerManager.start(anyString(), anyString(), any(), any())).thenAnswer(inv ->
                new ElastiCacheContainerHandle("cid-" + inv.getArgument(0, String.class),
                        inv.getArgument(0, String.class), "localhost", 6379));
    }

    @Test
    void clusterModeCreateStartsOneContainerAndProxyPerNode() {
        stubPerNodeContainers();

        ReplicationGroup group = service.createReplicationGroup(clusterRequest("grp", 2, 1));

        assertTrue(group.isClusterEnabled());
        assertEquals(2, group.getNumNodeGroups());
        assertEquals(1, group.getReplicasPerNodeGroup());
        assertEquals(4, group.getClusterNodes().size());

        List<ClusterNode> nodes = group.getClusterNodes();
        assertEquals("grp-0001-001", nodes.get(0).getMemberClusterId());
        assertEquals("grp-0001-002", nodes.get(1).getMemberClusterId());
        assertEquals("grp-0002-001", nodes.get(2).getMemberClusterId());
        assertEquals("grp-0002-002", nodes.get(3).getMemberClusterId());
        assertTrue(nodes.get(0).isPrimary());
        assertFalse(nodes.get(1).isPrimary());
        assertEquals("0-8191", nodes.get(0).getSlots());
        assertEquals("8192-16383", nodes.get(2).getSlots());
        assertEquals(4, nodes.stream().map(ClusterNode::getProxyPort).distinct().count(),
                "Each node must own its own proxy port");
        assertEquals(16379, group.getConfigurationEndpoint().port());

        verify(clusterFormation).form(eq("grp"), any(), eq(2));
        verify(containerManager, times(4)).start(anyString(), anyString(), any(), any());
        verify(proxyManager, times(4)).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());
    }

    @Test
    void aClusterModeGroupGetsItsReplicationPasswordOnlyWhenAUserFirstSignsInToANode() {
        stubPerNodeContainers();

        service.createReplicationGroup(clusterRequest("grp", 2, 1));

        // Until then every session is the node's unrestricted default user, which could read the password.
        verify(clusterFormation, never()).secureReplication(anyString(), any());
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validators =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager, times(4)).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(),
                validators.capture());
        validators.getAllValues().get(0).prepareClusterReplication();
        validators.getAllValues().get(2).prepareClusterReplication();

        Endpoint node = new Endpoint("localhost", 6379);
        verify(clusterFormation, times(1)).secureReplication("grp", List.of(node, node, node, node));
    }

    @Test
    void clusterOnParameterGroupEnablesClusterModeForSingleShard() {
        stubPerNodeContainers();

        ReplicationGroup group = service.createReplicationGroup(clusterRequest("grp", 1, 0));

        assertTrue(group.isClusterEnabled());
        assertEquals(1, group.getClusterNodes().size());
        assertEquals("0-16383", group.getClusterNodes().getFirst().getSlots());
    }

    @Test
    void numNodeGroupsBeyondQuotaSurfacesModeledQuotaFault() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createReplicationGroup(clusterRequest("grp", 501, 0)));

        assertEquals("NodeGroupsPerReplicationGroupQuotaExceeded", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        verify(containerManager, never()).start(anyString(), anyString(), any(), any());
    }

    @Test
    void plainCreateStaysClusterModeDisabled() {
        ReplicationGroup group =
                service.createReplicationGroup("grp", "test", AuthMode.NO_AUTH, null, "us-east-1");

        assertFalse(group.isClusterEnabled());
        assertTrue(group.getClusterNodes().isEmpty());
        assertEquals(List.of("grp-001"),
                service.memberCacheClusters(group).stream()
                        .map(ElastiCacheService.MemberCacheCluster::cacheClusterId).toList());
        verify(containerManager, never()).start(anyString(), anyString(), any(), any());
    }

    @Test
    void clusterFormationFailureRollsBackAllNodesAndReleasesPorts() {
        stubPerNodeContainers();
        doThrow(new RuntimeException("formation boom"))
                .when(clusterFormation).form(anyString(), any(), anyInt());

        assertThrows(RuntimeException.class,
                () -> service.createReplicationGroup(clusterRequest("grp", 2, 1)));

        verify(containerManager, times(4)).stop(any());
        verify(proxyManager, never()).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());

        ReplicationGroup recovered =
                service.createReplicationGroup("grp2", "test", AuthMode.PASSWORD, null, "us-east-1");
        assertEquals(16379, recovered.getProxyPort(),
                "Ports from the failed cluster create must be released for the next group");
    }

    @Test
    void deleteClusterModeGroupStopsEveryNodeAndReleasesPorts() {
        stubPerNodeContainers();
        service.createReplicationGroup(clusterRequest("grp", 2, 0));

        service.deleteReplicationGroup("grp");

        verify(proxyManager).stopProxy("grp-0001-001");
        verify(proxyManager).stopProxy("grp-0002-001");
        verify(containerManager, times(2)).stop(any());

        ReplicationGroup recovered =
                service.createReplicationGroup("grp2", "test", AuthMode.PASSWORD, null, "us-east-1");
        assertEquals(16379, recovered.getProxyPort(),
                "Ports from the deleted cluster group must be released for the next group");
    }

    @Test
    void clusterNodesAnnounceTheConfiguredHostnameAsPreferredEndpoint() {
        stubPerNodeContainers();

        service.createReplicationGroup(clusterRequest("grp", 1, 0));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> flags = ArgumentCaptor.forClass(List.class);
        verify(containerManager).start(eq("grp-0001-001"), anyString(), flags.capture(), any());
        List<String> captured = flags.getValue();
        assertEquals("localhost", flagValue(captured, "--cluster-announce-hostname"));
        assertEquals("hostname", flagValue(captured, "--cluster-preferred-endpoint-type"));
        assertEquals("16379", flagValue(captured, "--cluster-announce-port"));
    }

    @Test
    void clusterAnnounceHostnameOverrideIsAnnouncedAndReported() {
        when(config.services().elasticache().clusterAnnounceHostname())
                .thenReturn(Optional.of("localhost.floci.io"));
        stubPerNodeContainers();

        ReplicationGroup group = service.createReplicationGroup(clusterRequest("grp", 1, 0));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> flags = ArgumentCaptor.forClass(List.class);
        verify(containerManager).start(eq("grp-0001-001"), anyString(), flags.capture(), any());
        assertEquals("localhost.floci.io", flagValue(flags.getValue(), "--cluster-announce-hostname"));
        assertEquals("localhost.floci.io", group.getConfigurationEndpoint().address());
    }

    private static String flagValue(List<String> flags, String flag) {
        int index = flags.indexOf(flag);
        assertTrue(index >= 0 && index + 1 < flags.size(), "Missing flag " + flag + " in " + flags);
        return flags.get(index + 1);
    }

    private static StorageFactory sharedStorageFactory() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        Map<String, Object> backends = new ConcurrentHashMap<>();
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                backends.computeIfAbsent(inv.getArgument(1, String.class),
                        key -> AccountAwareStorageBackend.inMemory("000000000000")));
        return storageFactory;
    }

    private static ElastiCacheService serviceWith(StorageFactory storageFactory,
                                                  ElastiCacheContainerManager containerManager,
                                                  ElastiCacheProxyManager proxyManager,
                                                  ValkeyClusterFormation clusterFormation) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.ElastiCacheServiceConfig ecConfig = mock(EmulatorConfig.ElastiCacheServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.elasticache()).thenReturn(ecConfig);
        when(ecConfig.proxyBasePort()).thenReturn(16379);
        when(ecConfig.proxyMaxPort()).thenReturn(16399);
        when(ecConfig.defaultImage()).thenReturn("valkey/valkey:8");
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        return new ElastiCacheService(containerManager,
                mock(ElastiCacheMemcachedContainerManager.class), proxyManager, clusterFormation,
                storageFactory, config, mock(Ec2Service.class),
                new RegionResolver("us-east-1", "000000000000"), mock(KmsService.class), mock(CloudWatchLogsService.class), new ElastiCacheProvisioningIds(), mock(Event.class));
    }

    private static void stubPerNodeContainers(ElastiCacheContainerManager containerManager) {
        when(containerManager.start(anyString(), anyString(), any(), any())).thenAnswer(inv ->
                new ElastiCacheContainerHandle("cid-" + inv.getArgument(0, String.class),
                        inv.getArgument(0, String.class), "localhost", 6379));
        when(containerManager.start(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379));
    }

    private static void stubSingleNodeContainer(ElastiCacheContainerManager containerManager) {
        when(containerManager.tryStart(anyString(), anyString(), any())).thenAnswer(inv ->
                new ElastiCacheContainerHandle("cid-" + inv.getArgument(0, String.class),
                        inv.getArgument(0, String.class), "localhost", 6379));
    }

    private static StorageFactory storageWithSingleNodeGroup(String groupId) {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(beforeRestart);
        serviceWith(storageFactory, beforeRestart, mock(ElastiCacheProxyManager.class),
                mock(ValkeyClusterFormation.class))
                .createReplicationGroup(groupId, "test", AuthMode.PASSWORD, null, "us-east-1");
        return storageFactory;
    }

    @Test
    void restorePersistedRuntimeReprovisionsSingleNodeGroups() {
        StorageFactory storageFactory = storageWithSingleNodeGroup("grp");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(restartedContainers);
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        verify(restartedContainers).tryStart(eq("grp"), anyString(), any());
        verify(restartedProxies).startProxy(eq("grp"), eq(AuthMode.PASSWORD), eq(16379),
                eq("localhost"), eq(6379), any());
        ReplicationGroup restored = restarted.getReplicationGroup("grp");
        assertEquals(ReplicationGroupStatus.AVAILABLE, restored.getStatus());
        assertEquals(16379, restored.getConfigurationEndpoint().port());
        assertEquals("cid-grp", restored.getContainerId(),
                "A restored group must track the container it actually has");

        ReplicationGroup next =
                restarted.createReplicationGroup("grp2", "test", AuthMode.NO_AUTH, null, "us-east-1");
        assertEquals(16380, next.getProxyPort(),
                "A restored group's port must be reserved again so new groups cannot take it");
    }

    @Test
    void restorePersistedRuntimeRestoresEveryAccountUnderItsOwnAccount() {
        String other = "111111111111";
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(beforeRestart);
        ElastiCacheService before = serviceWith(storageFactory, beforeRestart,
                mock(ElastiCacheProxyManager.class), mock(ValkeyClusterFormation.class));
        before.createReplicationGroup("grp", "test", AuthMode.NO_AUTH, null, "us-east-1");
        before.createCacheCluster(cacheClusterRequest("cc", "redis", 1));
        // Move both records to a non-default account, as a request under that account would have stored them.
        AccountAwareStorageBackend<ReplicationGroup> groups =
                storageFactory.<ReplicationGroup>create("elasticache", "elasticache-groups.json", null);
        AccountAwareStorageBackend<CacheCluster> clusters =
                storageFactory.<CacheCluster>create("elasticache", "elasticache-redis-clusters.json", null);
        groups.putForAccount(other, "grp", groups.getForAccount("000000000000", "grp").orElseThrow());
        groups.deleteForAccount("000000000000", "grp");
        clusters.putForAccount(other, "cc", clusters.getForAccount("000000000000", "cc").orElseThrow());
        clusters.deleteForAccount("000000000000", "cc");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(restartedContainers);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                mock(ElastiCacheProxyManager.class), mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        verify(restartedContainers).tryStart(eq("grp"), anyString(), any());
        verify(restartedContainers).tryStart(eq("cc"), anyString(), any());
        assertEquals(ReplicationGroupStatus.AVAILABLE,
                groups.getForAccount(other, "grp").orElseThrow().getStatus());
        assertEquals(CacheClusterStatus.AVAILABLE,
                clusters.getForAccount(other, "cc").orElseThrow().getCacheClusterStatus());
        assertTrue(groups.getForAccount("000000000000", "grp").isEmpty(),
                "A restore must not copy another account's group into the default account");
        assertTrue(clusters.getForAccount("000000000000", "cc").isEmpty(),
                "A restore must not copy another account's cluster into the default account");

        ReplicationGroup next =
                restarted.createReplicationGroup("grp2", "test", AuthMode.NO_AUTH, null, "us-east-1");
        assertEquals(16381, next.getProxyPort(),
                "Both restored records' ports (16379, 16380) must be reserved again");
    }

    @Test
    void restoreMigratesUnprefixedLegacyRecordsInsteadOfRestoringThemEveryBoot() {
        InMemoryStorage<String, Object> rawGroups = new InMemoryStorage<>();
        InMemoryStorage<String, Object> rawClusters = new InMemoryStorage<>();
        StorageFactory storageFactory = mock(StorageFactory.class);
        Map<String, Object> backends = new ConcurrentHashMap<>();
        backends.put("elasticache-groups.json", new AccountAwareStorageBackend<>(rawGroups, null, "000000000000"));
        backends.put("elasticache-redis-clusters.json",
                new AccountAwareStorageBackend<>(rawClusters, null, "000000000000"));
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                backends.computeIfAbsent(inv.getArgument(1, String.class),
                        key -> AccountAwareStorageBackend.inMemory("000000000000")));
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(beforeRestart);
        ElastiCacheService before = serviceWith(storageFactory, beforeRestart,
                mock(ElastiCacheProxyManager.class), mock(ValkeyClusterFormation.class));
        before.createReplicationGroup("grp", "test", AuthMode.NO_AUTH, null, "us-east-1");
        before.createCacheCluster(cacheClusterRequest("cc", "redis", 1));
        // Rewrite both records under the unprefixed key data from before account prefixing used.
        rawGroups.put("grp", rawGroups.get("000000000000/grp").orElseThrow());
        rawGroups.delete("000000000000/grp");
        rawClusters.put("cc", rawClusters.get("000000000000/cc").orElseThrow());
        rawClusters.delete("000000000000/cc");

        for (int boot = 1; boot <= 2; boot++) {
            ElastiCacheContainerManager containers = mock(ElastiCacheContainerManager.class);
            stubSingleNodeContainer(containers);
            serviceWith(storageFactory, containers, mock(ElastiCacheProxyManager.class),
                    mock(ValkeyClusterFormation.class)).restorePersistedRuntime().join();
            verify(containers, times(1)).tryStart(eq("grp"), anyString(), any());
            verify(containers, times(1)).tryStart(eq("cc"), anyString(), any());
        }
        assertEquals(Set.of("000000000000/grp"), rawGroups.keys(),
                "The legacy key must be migrated, not left beside the restored copy");
        assertEquals(Set.of("000000000000/cc"), rawClusters.keys(),
                "The legacy key must be migrated, not left beside the restored copy");
    }

    /**
     * Storage whose implicit account is whatever {@code account} holds, as a request's context
     * sets it, so a test can act as another account and then fall back to the default one, the
     * way the proxy thread does.
     */
    private static StorageFactory storageFollowing(AtomicReference<String> account) {
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(inv -> account.get());
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        when(requestContextInstance.get()).thenReturn(requestContext);
        StorageFactory storageFactory = mock(StorageFactory.class);
        Map<String, Object> backends = new ConcurrentHashMap<>();
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                backends.computeIfAbsent(inv.getArgument(1, String.class), key ->
                        new AccountAwareStorageBackend<>(new InMemoryStorage<>(), requestContextInstance,
                                "000000000000")));
        return storageFactory;
    }

    private static void seedPasswordGroup(StorageFactory storageFactory, String accountId, int port) {
        ReplicationGroup group = new ReplicationGroup();
        group.setReplicationGroupId("grp");
        group.setStatus(ReplicationGroupStatus.AVAILABLE);
        group.setProxyPort(port);
        group.setAuthMode(AuthMode.PASSWORD);
        group.setAuthToken("secret-token");
        storageFactory.<ReplicationGroup>create("elasticache", "elasticache-groups.json", null)
                .putForAccount(accountId, "grp", group);
    }

    @Test
    void restoredGroupOfAnotherAccountAcceptsItsPassword() {
        StorageFactory storageFactory = storageFollowing(new AtomicReference<>("000000000000"));
        ElastiCacheService svc = serviceWith(storageFactory, containerManager, proxyManager, clusterFormation);
        seedPasswordGroup(storageFactory, "111111111111", 16379);

        svc.restorePersistedRuntime().join();

        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager).startProxy(eq("grp"), eq(AuthMode.PASSWORD), eq(16379), anyString(), anyInt(),
                validator.capture());
        assertTrue(validator.getValue().validatePassword(null, "secret-token"));
        assertEquals("111111111111", validator.getValue().ownerAccountId(),
                "IAM tokens must be checked against the restored group's own account");
    }

    @Test
    void deletingSameNamedRestoredGroupsOfTwoAccountsReleasesBothPorts() {
        AtomicReference<String> account = new AtomicReference<>("000000000000");
        StorageFactory storageFactory = storageFollowing(account);
        ElastiCacheService svc = serviceWith(storageFactory, containerManager, proxyManager, clusterFormation);
        seedPasswordGroup(storageFactory, "000000000000", 16379);
        seedPasswordGroup(storageFactory, "111111111111", 16380);
        svc.restorePersistedRuntime().join();

        svc.deleteReplicationGroup("grp");
        account.set("111111111111");
        svc.deleteReplicationGroup("grp");

        assertEquals(16379, svc.createReplicationGroup("new1", "test", AuthMode.NO_AUTH, null,
                "us-east-1").getProxyPort());
        assertEquals(16380, svc.createReplicationGroup("new2", "test", AuthMode.NO_AUTH, null,
                "us-east-1").getProxyPort());
    }

    @Test
    void restoredCacheClusterOfAnotherAccountAcceptsItsPassword() {
        StorageFactory storageFactory = storageFollowing(new AtomicReference<>("000000000000"));
        ElastiCacheService svc = serviceWith(storageFactory, containerManager, proxyManager, clusterFormation);
        CacheCluster cluster = new CacheCluster();
        cluster.setCacheClusterId("cc");
        cluster.setCacheClusterStatus(CacheClusterStatus.AVAILABLE);
        cluster.setConfigurationEndpoint(new Endpoint("localhost", 16379));
        cluster.setAuthMode(AuthMode.PASSWORD);
        cluster.setAuthToken("secret-token");
        storageFactory.<CacheCluster>create("elasticache", "elasticache-redis-clusters.json", null)
                .putForAccount("111111111111", "cc", cluster);

        svc.restorePersistedRuntime().join();

        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager).startProxy(eq("cc"), eq(AuthMode.PASSWORD), eq(16379), anyString(), anyInt(),
                validator.capture());
        assertTrue(validator.getValue().validatePassword(null, "secret-token"));
    }

    @Test
    void groupCreatedUnderAnotherAccountAcceptsItsPasswordOutsideTheRequest() {
        AtomicReference<String> account = new AtomicReference<>("111111111111");
        ElastiCacheService svc = serviceWith(storageFollowing(account), containerManager, proxyManager,
                clusterFormation);
        svc.createReplicationGroup("grp", "test", AuthMode.PASSWORD, "secret-token", "us-east-1");
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager).startProxy(eq("grp"), eq(AuthMode.PASSWORD), anyInt(), anyString(), anyInt(),
                validator.capture());

        // The proxy authenticates on its own thread, where the store falls back to the default account.
        account.set("000000000000");
        assertTrue(validator.getValue().validatePassword(null, "secret-token"));
        assertEquals("111111111111", validator.getValue().ownerAccountId());
    }

    /**
     * "The IAM identity needs an associated policy to grant the elasticache:Connect action to the ElastiCache cache and
     * ElastiCache user": a token signing in as a member connects to the group and that member, read in the group's own
     * account outside any request, by the ARN the member is reported with, and to nothing for a name the group holds no
     * user of.
     */
    @Test
    void anIamTokenConnectsToTheGroupAndTheMemberItSignsInAs() {
        AtomicReference<String> account = new AtomicReference<>("111111111111");
        ElastiCacheService svc = serviceWith(storageFollowing(account), containerManager, proxyManager,
                clusterFormation);
        ReplicationGroup group = svc.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");
        svc.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        ElastiCacheUser member = svc.createUser("iam-app", "iam-app", AuthMode.IAM, List.of(), "on ~* +@all", null);
        svc.createUserGroup("app-group", "redis", List.of("default-user-id", "iam-app"), "us-east-1");
        svc.modifyReplicationGroup("grp", List.of("app-group"), null);
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager).startProxy(eq("grp"), any(), anyInt(), anyString(), anyInt(), validator.capture());

        account.set("000000000000");
        assertEquals(List.of(group.getArn(), member.getArn()), validator.getValue().connectResources("iam-app"));
        assertEquals(List.of(), validator.getValue().connectResources("anyone"));
        member.setArn(null);
        assertEquals(List.of(group.getArn(), "arn:aws:elasticache:us-east-1:111111111111:user:iam-app"),
                validator.getValue().connectResources("iam-app"));
    }

    @Test
    void userGroupMemberOfAnotherAccountAuthenticatesOutsideTheRequest() {
        AtomicReference<String> account = new AtomicReference<>("111111111111");
        ElastiCacheService svc = serviceWith(storageFollowing(account), containerManager, proxyManager,
                clusterFormation);
        svc.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");
        svc.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        svc.createUser("app-user-id", "app", AuthMode.PASSWORD, List.of("app-pass"), "on ~* +@all", null);
        svc.createUserGroup("app-group", "redis", List.of("default-user-id", "app-user-id"), "us-east-1");
        svc.modifyReplicationGroup("grp", List.of("app-group"), null);
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager).startProxy(eq("grp"), any(), anyInt(), anyString(), anyInt(), validator.capture());

        // The proxy authenticates on its own thread, where the store falls back to the default account.
        account.set("000000000000");
        assertTrue(validator.getValue().validatePassword("app", "app-pass"));
        assertEquals("on ~* +@all", validator.getValue().accessString("app"));
        assertNull(validator.getValue().accessString("unknown"));
        account.set("111111111111");
        svc.modifyUser("app-user-id", null, null, "on ~allowed:* -@all +get", null, null);
        account.set("000000000000");
        assertEquals("on ~allowed:* -@all +get", validator.getValue().accessString("app"));
        account.set("111111111111");
        svc.modifyUser("app-user-id", null, null, "off -@all", null, null);
        account.set("000000000000");
        assertEquals("off -@all", validator.getValue().accessString("app"));
        assertFalse(validator.getValue().validatePassword("app", "app-pass"));
        assertNull(validator.getValue().memberAuthMode("app"));
    }

    @Test
    void modifyUserAccessStringIsAppliedToTheOpenSessionsOfTheGroupsThatHoldTheUser() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");
        service.createReplicationGroup("other", "test", AuthMode.PASSWORD, null, "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        service.createUser("app-user-id", "app", AuthMode.PASSWORD, List.of("app-pass"), "on ~* +@all", null);
        service.createUserGroup("app-group", "redis", List.of("default-user-id", "app-user-id"), "us-east-1");
        service.modifyReplicationGroup("grp", List.of("app-group"), null);

        service.modifyUser("app-user-id", null, null, "on ~allowed:* -@all +get", null, null);

        verify(proxyManager).refreshUser("grp", "app");
        verify(proxyManager, never()).refreshUser(eq("other"), anyString());
    }

    @Test
    void modifyUserAppendedAccessStringIsAppliedToTheOpenSessions() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        service.createUserGroup("app-group", "redis", List.of("default-user-id"), "us-east-1");
        service.modifyReplicationGroup("grp", List.of("app-group"), null);

        service.modifyUser("default-user-id", null, null, null, "-flushall", null);

        verify(proxyManager).refreshUser("grp", "default");
    }

    @Test
    void modifyUserWithoutAnAccessStringChangeLeavesTheOpenSessionsAlone() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        service.createUserGroup("app-group", "redis", List.of("default-user-id"), "us-east-1");
        service.modifyReplicationGroup("grp", List.of("app-group"), null);

        service.modifyUser("default-user-id", AuthMode.PASSWORD, List.of("new-pass"), null, null, null);

        verify(proxyManager, never()).refreshUser(anyString(), anyString());
    }

    @Test
    void modifyUserDisablingUserAppliesToTheOpenSessions() {
        service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1");
        service.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        service.createUser("app-user-id", "app", AuthMode.PASSWORD, List.of("app-pass"), "on ~* +@all", null);
        service.createUserGroup("app-group", "redis", List.of("default-user-id", "app-user-id"), "us-east-1");
        service.modifyReplicationGroup("grp", List.of("app-group"), null);

        service.modifyUser("app-user-id", null, null, "off -@all", null, null);

        verify(proxyManager).refreshUser("grp", "app");
    }

    @Test
    void modifyUserAccessStringIsAppliedToAssociatedServerlessCaches() {
        ElastiCacheService.CreateCacheClusterRequest req = new ElastiCacheService.CreateCacheClusterRequest(
                "serverless-backing", "valkey", null, null, 1, null, AuthMode.NO_AUTH, null, null, null,
                0, null, null, null, null, null, null, false, "us-east-1", Map.of());
        service.createServerlessBacking(req, "my-serverless", "000000000000", "app-group");

        service.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        service.createUser("app-user-id", "app", AuthMode.PASSWORD, List.of("app-pass"), "on ~* +@all", null);
        service.createUserGroup("app-group", "valkey", List.of("default-user-id", "app-user-id"), "us-east-1");

        service.modifyUser("app-user-id", null, null, "on ~allowed:* -@all +get", null, null);

        verify(proxyManager).refreshUser("serverless-backing", "app");
    }

    /** A token signing in to a serverless cache connects to the cache, by the ARN its serverless cache has, and the user. */
    @Test
    void anIamTokenConnectsToTheServerlessCacheAndTheMemberItSignsInAs() {
        ElastiCacheService.CreateCacheClusterRequest req = new ElastiCacheService.CreateCacheClusterRequest(
                "serverless-backing", "valkey", null, null, 1, null, AuthMode.NO_AUTH, null, null, null,
                0, null, null, null, null, null, null, false, "us-east-1", Map.of());
        service.createServerlessBacking(req, "my-serverless", "000000000000", "app-group");
        service.createUser("iam-app", "iam-app", AuthMode.IAM, List.of(), "on ~* +@all", null);
        service.createUserGroup("app-group", "valkey", List.of("iam-app"), "us-east-1");
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager).startProxy(eq("serverless-backing"), eq(AuthMode.NO_AUTH), anyInt(), anyString(),
                anyInt(), validator.capture(), eq("my-serverless"));

        assertEquals(List.of("arn:aws:elasticache:us-east-1:000000000000:serverlesscache:my-serverless",
                        "arn:aws:elasticache:us-east-1:000000000000:user:iam-app"),
                validator.getValue().connectResources("iam-app"));
    }

    @Test
    void modifyUserAccessStringIsAppliedOnEveryNodeOfAClusterModeGroup() {
        stubPerNodeContainers();
        service.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        service.createUser("app-user-id", "app", AuthMode.PASSWORD, List.of("app-pass"), "on ~* +@all", null);
        service.createUserGroup("app-group", "valkey", List.of("default-user-id", "app-user-id"), "us-east-1");
        service.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest("grp", "test",
                AuthMode.PASSWORD, null, "us-east-1", "valkey", "8.2", "cache.t4g.micro",
                "default.valkey8.cluster.on", null, null, 2, 1,
                null, true, null, null, ReplicationGroupSettings.defaults(), Map.of(), List.of("app-group"), null));

        service.modifyUser("app-user-id", null, null, "on ~allowed:* -@all +get", null, null);

        // Each node has a proxy and a backend ACL of its own, so each one installs the new rules.
        for (String node : List.of("grp-0001-001", "grp-0001-002", "grp-0002-001", "grp-0002-002")) {
            verify(proxyManager).refreshUser(node, "app");
        }
    }

    @Test
    void groupOfAnotherAccountDroppingItsLastUserGroupChangesTheProxyAuthModeOutsideTheRequest() {
        AtomicReference<String> account = new AtomicReference<>("111111111111");
        ElastiCacheService svc = serviceWith(storageFollowing(account), containerManager, proxyManager,
                clusterFormation);
        svc.createReplicationGroup("grp", "test", AuthMode.PASSWORD, "group-token", "us-east-1");
        svc.createUser("default-user-id", "default", AuthMode.PASSWORD, List.of("default-pass"),
                "on ~* +@all", null);
        svc.createUserGroup("redis-users", "redis", List.of("default-user-id"), "us-east-1");
        svc.modifyReplicationGroup("grp", List.of("redis-users"), null, false, true,
                ReplicationGroupSettings.unchanged(), null);
        svc.modifyReplicationGroup("grp", null, List.of("redis-users"));
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager).startProxy(eq("grp"), eq(AuthMode.PASSWORD), anyInt(), anyString(), anyInt(),
                validator.capture());

        // ModifyReplicationGroup does not restart the proxy, which reads the mode on its own
        // thread, where the store falls back to the default account.
        account.set("000000000000");
        assertEquals(AuthMode.NO_AUTH, validator.getValue().authMode());
    }

    @Test
    void cacheClusterCreatedUnderAnotherAccountAcceptsItsPasswordOutsideTheRequest() {
        AtomicReference<String> account = new AtomicReference<>("111111111111");
        ElastiCacheService svc = serviceWith(storageFollowing(account), containerManager, proxyManager,
                clusterFormation);
        svc.createCacheCluster(cacheClusterRequest("cc", "redis", null, AuthMode.PASSWORD, "secret-token", null));
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> validator =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(proxyManager).startProxy(eq("cc"), eq(AuthMode.PASSWORD), anyInt(), anyString(), anyInt(),
                validator.capture());

        // The proxy authenticates on its own thread, where the store falls back to the default account.
        account.set("000000000000");
        assertTrue(validator.getValue().validatePassword(null, "secret-token"));
    }

    @Test
    void singleNodeRestoreFailureReportsCreateFailedAndReleasesThePort() {
        StorageFactory storageFactory = storageWithSingleNodeGroup("grp");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        // Only the restore fails: the create that checks the port was freed must still get through.
        when(restartedContainers.tryStart(eq("grp"), anyString(), any()))
                .thenThrow(new RuntimeException("container failed"));
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        ReplicationGroup failed = restarted.getReplicationGroup("grp");
        assertEquals(ReplicationGroupStatus.CREATE_FAILED, failed.getStatus());
        assertNull(failed.getConfigurationEndpoint(),
                "A group whose data plane is gone must not advertise an endpoint");
        verify(restartedProxies, never()).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());

        ReplicationGroup next =
                restarted.createReplicationGroup("grp2", "test", AuthMode.NO_AUTH, null, "us-east-1");
        assertEquals(16379, next.getProxyPort(),
                "The failed restore's port must be released for the next group");
    }

    @Test
    void singleNodeRestoreWithoutADockerDaemonKeepsTheGroupAvailable() {
        StorageFactory storageFactory = storageWithSingleNodeGroup("grp");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        when(restartedContainers.tryStart(anyString(), anyString(), any())).thenReturn(null);
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        ReplicationGroup restored = restarted.getReplicationGroup("grp");
        assertEquals(ReplicationGroupStatus.AVAILABLE, restored.getStatus(),
                "No reachable daemon is the create path's documented degraded mode, not a failure");
        assertNull(restored.getContainerId());
        verify(restartedProxies, never()).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());
    }

    @Test
    void restoreDoesNotResurrectAGroupDeletedWhileItWasRestoring() {
        StorageFactory storageFactory = storageWithSingleNodeGroup("grp");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));
        ElastiCacheContainerHandle restoredHandle =
                new ElastiCacheContainerHandle("cid-grp-restored", "grp", "localhost", 6379);
        // The delete lands in the window the group's monitor closes: the container is up, the
        // record has not been written back yet.
        when(restartedContainers.tryStart(eq("grp"), anyString(), any())).thenAnswer(inv -> {
            restarted.deleteReplicationGroup("grp");
            // Takes the port that delete just freed, so a restore that released it a second
            // time would hand the same port out twice.
            restarted.createReplicationGroup("grp2", "test", AuthMode.NO_AUTH, null, "us-east-1");
            return restoredHandle;
        });

        restarted.restorePersistedRuntime().join();

        assertThrows(AwsException.class, () -> restarted.getReplicationGroup("grp"),
                "A group deleted while it was restoring must stay deleted");
        verify(restartedProxies, never()).startProxy(eq("grp"), any(), anyInt(), anyString(), anyInt(), any());
        verify(restartedContainers).stop(restoredHandle);

        ReplicationGroup next =
                restarted.createReplicationGroup("grp3", "test", AuthMode.NO_AUTH, null, "us-east-1");
        assertEquals(16380, next.getProxyPort(),
                "The abandoned restore must leave grp2 holding the port the delete released");
    }

    @Test
    void restorePersistedRuntimeSkipsGroupsBeingDeleted() {
        StorageFactory storageFactory = storageWithSingleNodeGroup("grp");
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(beforeRestart);
        ElastiCacheService before = serviceWith(storageFactory, beforeRestart,
                mock(ElastiCacheProxyManager.class), mock(ValkeyClusterFormation.class));
        // The in-memory backend hands back the stored instance, so this is the persisted record.
        before.getReplicationGroup("grp").setStatus(ReplicationGroupStatus.DELETING);

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(restartedContainers);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                mock(ElastiCacheProxyManager.class), mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        verify(restartedContainers, never()).tryStart(anyString(), anyString(), any());
        assertEquals(ReplicationGroupStatus.DELETING, restarted.getReplicationGroup("grp").getStatus());
    }

    @Test
    void restorePersistedRuntimeReprovisionsClusterModeGroups() {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubPerNodeContainers(beforeRestart);
        serviceWith(storageFactory, beforeRestart, mock(ElastiCacheProxyManager.class),
                mock(ValkeyClusterFormation.class))
                .createReplicationGroup(clusterRequest("grp", 2, 1));

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        stubPerNodeContainers(restartedContainers);
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ValkeyClusterFormation restartedFormation = mock(ValkeyClusterFormation.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, restartedFormation);

        restarted.restorePersistedRuntime().join();

        verify(restartedContainers, times(4)).start(anyString(), anyString(), any(), any());
        verify(restartedFormation).form(eq("grp"), any(), eq(2));
        verify(restartedProxies, times(4)).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());
        ReplicationGroup restored = restarted.getReplicationGroup("grp");
        assertEquals(ReplicationGroupStatus.AVAILABLE, restored.getStatus());
        assertEquals(16379, restored.getConfigurationEndpoint().port());
        assertEquals("cid-grp-0001-001", restored.getClusterNodes().getFirst().getContainerId());

        ReplicationGroup next =
                restarted.createReplicationGroup("grp2", "test", AuthMode.NO_AUTH, null, "us-east-1");
        assertEquals(16383, next.getProxyPort(),
                "Restored node ports must be reserved again so new groups cannot take them");
    }

    @Test
    void restoreFailureReportsCreateFailedAndReleasesPorts() {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubPerNodeContainers(beforeRestart);
        serviceWith(storageFactory, beforeRestart, mock(ElastiCacheProxyManager.class),
                mock(ValkeyClusterFormation.class))
                .createReplicationGroup(clusterRequest("grp", 2, 0));

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        when(restartedContainers.start(anyString(), anyString(), any(), any()))
                .thenThrow(new RuntimeException("docker down"));
        when(restartedContainers.start(anyString(), anyString(), any()))
                .thenReturn(new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379));
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        ReplicationGroup failed = restarted.getReplicationGroup("grp");
        assertEquals(ReplicationGroupStatus.CREATE_FAILED, failed.getStatus());
        assertNull(failed.getConfigurationEndpoint(),
                "A group whose data plane is gone must not advertise an endpoint");
        verify(restartedProxies, never()).startProxy(anyString(), any(), anyInt(), anyString(), anyInt(), any());

        ReplicationGroup next =
                restarted.createReplicationGroup("grp2", "test", AuthMode.NO_AUTH, null, "us-east-1");
        assertEquals(16379, next.getProxyPort(),
                "Ports from the failed restore must be released for the next group");
    }

    @Test
    void restoreRunsInBackgroundAndReportsCreatingUntilDone() throws InterruptedException {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubPerNodeContainers(beforeRestart);
        serviceWith(storageFactory, beforeRestart, mock(ElastiCacheProxyManager.class),
                mock(ValkeyClusterFormation.class))
                .createReplicationGroup(clusterRequest("grp", 2, 0));

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        CountDownLatch restoreStarted = new CountDownLatch(1);
        CountDownLatch releaseRestore = new CountDownLatch(1);
        when(restartedContainers.start(anyString(), anyString(), any(), any())).thenAnswer(inv -> {
            restoreStarted.countDown();
            releaseRestore.await(5, TimeUnit.SECONDS);
            return new ElastiCacheContainerHandle("cid-" + inv.getArgument(0, String.class),
                    inv.getArgument(0, String.class), "localhost", 6379);
        });
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                mock(ElastiCacheProxyManager.class), mock(ValkeyClusterFormation.class));

        CompletableFuture<Void> restore = restarted.restorePersistedRuntime();

        assertTrue(restoreStarted.await(5, TimeUnit.SECONDS));
        assertFalse(restore.isDone(), "Restore must not block the caller while the data plane comes up");
        assertEquals(ReplicationGroupStatus.CREATING, restarted.getReplicationGroup("grp").getStatus(),
                "Groups must report creating while their restore is in flight");
        releaseRestore.countDown();
        restore.join();
        assertEquals(ReplicationGroupStatus.AVAILABLE, restarted.getReplicationGroup("grp").getStatus());
    }

    @Test
    void concurrentCreateForSameGroupIdIsRejectedWhileFirstIsProvisioning() throws InterruptedException {
        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        when(containerManager.tryStart(anyString(), anyString(), any())).thenAnswer(inv -> {
            startedLatch.countDown();
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS), "test timed out waiting for release");
            return new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379);
        });

        Thread firstRequest = new Thread(() ->
                service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1"));
        firstRequest.start();
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "first request never reached container start");

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createReplicationGroup("grp", "test", AuthMode.PASSWORD, null, "us-east-1"));
        assertEquals("ReplicationGroupAlreadyExists", ex.jsonType());
        verify(containerManager, never()).stop(any());
        verify(containerManager, never()).stopByGroupId(anyString());

        releaseLatch.countDown();
        firstRequest.join(5000);

        assertEquals("grp", service.getReplicationGroup("grp").getReplicationGroupId());
    }

    private static final String KEY_ARN = "arn:aws:kms:us-east-1:000000000000:key/k1";

    private KmsKey knownKey(String... forms) {
        KmsKey key = new KmsKey();
        key.setKeyId("k1");
        key.setArn(KEY_ARN);
        key.setEnabled(true);
        key.setKeyState("Enabled");
        for (String form : forms) {
            doReturn(key).when(kmsService).describeKey(form, "us-east-1");
        }
        return key;
    }

    @Test
    void createReplicationGroupStoresEncryptionSnapshotSettingsAndTags() {
        knownKey("alias/cache");
        ReplicationGroup group = service.createReplicationGroup("g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(true, "alias/cache", 7, "06:30-07:30"),
                Map.of("Name", "g1", "env", "tst"));

        ReplicationGroup stored = service.getReplicationGroup("g1");
        assertTrue(stored.isAtRestEncryptionEnabled());
        assertEquals(KEY_ARN, stored.getKmsKeyId());
        assertEquals(7, stored.getSnapshotRetentionLimit());
        assertEquals("06:30-07:30", stored.getSnapshotWindow());
        assertEquals(Map.of("Name", "g1", "env", "tst"), stored.getTags());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:replicationgroup:g1", group.getArn());
    }

    @Test
    void createReplicationGroupWithoutSettingsKeepsAwsDefaults() {
        service.createReplicationGroup("g1", "d", AuthMode.NO_AUTH, null, "us-east-1");
        ReplicationGroup stored = service.getReplicationGroup("g1");
        assertFalse(stored.isAtRestEncryptionEnabled());
        assertNull(stored.getKmsKeyId());
        assertEquals(0, stored.getSnapshotRetentionLimit());
        assertTrue(stored.getTags().isEmpty());
        assertEquals(ReplicationGroupSettings.DEFAULT_SNAPSHOT_WINDOW, stored.getSnapshotWindow());
    }

    @Test
    void createReplicationGroupRejectsAKeyItCannotUseBeforeStartingAContainer() {
        AwsException missing = assertThrows(AwsException.class, () -> service.createReplicationGroup(
                "g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(true, "alias/does-not-exist", null, null), Map.of()));
        assertEquals("InvalidParameterValue", missing.getErrorCode());
        assertEquals("KMS key does not exist with key id: alias/does-not-exist", missing.getMessage());
        assertThrows(AwsException.class, () -> service.getReplicationGroup("g1"));
        verify(containerManager, never()).start(anyString(), anyString(), any());

        AwsException combination = assertThrows(AwsException.class, () -> service.createReplicationGroup(
                "g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(false, KEY_ARN, null, null), Map.of()));
        assertEquals("InvalidParameterCombination", combination.getErrorCode());
        assertEquals("Please enable encryption at rest to use Customer Managed CMK", combination.getMessage());
        // leaving AtRestEncryptionEnabled out is false on a live account, refused the same way
        AwsException omitted = assertThrows(AwsException.class, () -> service.createReplicationGroup(
                "g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(null, KEY_ARN, null, null), Map.of()));
        assertEquals("InvalidParameterCombination", omitted.getErrorCode());

        AwsException retention = assertThrows(AwsException.class, () -> service.createReplicationGroup(
                "g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(null, null, 36, null), Map.of()));
        assertEquals("Invalid snapshot retention limit: 36. Retention limit must be between 0 and 35.", retention.getMessage());
        AwsException window = assertThrows(AwsException.class, () -> service.createReplicationGroup(
                "g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(null, null, null, "25:00-26:00"), Map.of()));
        assertEquals("Invalid backup window format. Should be specified as a range hh24:mi-hh24:mi (24H Clock UTC). Example: 03:15-08:15", window.getMessage());
        AwsException shortWindow = assertThrows(AwsException.class, () -> service.createReplicationGroup(
                "g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(null, null, null, "05:00-05:30"), Map.of()));
        assertEquals("Snapshot window must be at least 60 minutes.", shortWindow.getMessage());
        // equal start and end is an empty window, not a full day
        AwsException emptyWindow = assertThrows(AwsException.class, () -> service.createReplicationGroup(
                "g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(null, null, null, "05:00-05:00"), Map.of()));
        assertEquals("Snapshot window must be at least 60 minutes.", emptyWindow.getMessage());
        // while a window wrapping midnight is measured across it
        service.createReplicationGroup("wrap", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(null, null, null, "23:30-00:30"), Map.of());
        assertEquals("23:30-00:30", service.getReplicationGroup("wrap").getSnapshotWindow());
    }

    @Test
    void modifyReplicationGroupChangesSnapshotSettingsAndKeepsEncryption() {
        knownKey(KEY_ARN);
        service.createReplicationGroup("g1", "d", AuthMode.NO_AUTH, null, "us-east-1",
                new ReplicationGroupSettings(true, KEY_ARN, 7, "06:30-07:30"), Map.of());

        service.modifyReplicationGroup("g1", null, null, new ReplicationGroupSettings(null, null, 3, "01:00-02:00"));

        ReplicationGroup stored = service.getReplicationGroup("g1");
        assertEquals(3, stored.getSnapshotRetentionLimit());
        assertEquals("01:00-02:00", stored.getSnapshotWindow());
        assertTrue(stored.isAtRestEncryptionEnabled());
        assertEquals(KEY_ARN, stored.getKmsKeyId());

        assertThrows(AwsException.class, () -> service.modifyReplicationGroup("g1", null, null,
                new ReplicationGroupSettings(null, null, null, "25:00-26:00")));
        assertEquals("01:00-02:00", service.getReplicationGroup("g1").getSnapshotWindow());

        // a refusal later in the same request must not leave the earlier part applied: the store
        // hands out its own object, so settings applied before the user group check would stay visible
        AwsException unknownUserGroup = assertThrows(AwsException.class, () -> service.modifyReplicationGroup(
                "g1", List.of("no-such-user-group"), null, new ReplicationGroupSettings(null, null, 9, "03:00-04:00")));
        assertEquals("UserGroupNotFound", unknownUserGroup.getErrorCode());
        assertEquals(3, service.getReplicationGroup("g1").getSnapshotRetentionLimit());
        assertEquals("01:00-02:00", service.getReplicationGroup("g1").getSnapshotWindow());
    }

    @Test
    void modifyReplicationGroupCannotWriteAGroupBackAfterDelete() throws Exception {
        // modify has read the group, delete removes it, modify writes its copy back — the store is
        // held inside modify's put so the delete can be run in exactly that window
        PausingStorageBackend<ReplicationGroup> pausing = new PausingStorageBackend<>(new InMemoryStorage<>());
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), eq("elasticache-groups.json"), any()))
                .thenAnswer(inv -> new AccountAwareStorageBackend<>(pausing, null, "000000000000"));
        when(factory.create(anyString(), argThat(f -> !"elasticache-groups.json".equals(f)), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        ElastiCacheService svc = new ElastiCacheService(containerManager,
                memcachedContainerManager, proxyManager, clusterFormation,
                factory, config, mock(Ec2Service.class),
                new RegionResolver("us-east-1", "000000000000"), kmsService, mock(CloudWatchLogsService.class), provisioningIds, mock(Event.class));
        svc.createReplicationGroup("g1", "d", AuthMode.NO_AUTH, null, "us-east-1");

        pausing.pauseOn(PausingStorageBackend.Call.PUT, "g1");
        AtomicReference<Throwable> modifyOutcome = new AtomicReference<>();
        Thread modify = new Thread(() -> {
            try {
                svc.modifyReplicationGroup("g1", null, null, new ReplicationGroupSettings(null, null, 3, null));
            } catch (Throwable t) {
                modifyOutcome.set(t);
            }
        });
        modify.start();
        pausing.awaitReached();

        Thread delete = new Thread(() -> svc.deleteReplicationGroup("g1"));
        delete.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (delete.getState() != Thread.State.BLOCKED && delete.getState() != Thread.State.TERMINATED) {
            assertTrue(System.nanoTime() < deadline, "delete neither ran nor queued");
            Thread.onSpinWait();
        }
        pausing.release();
        modify.join(5000);
        delete.join(5000);

        assertNull(modifyOutcome.get(), "modify completed before the delete");
        assertThrows(AwsException.class, () -> svc.getReplicationGroup("g1"),
                "the deleted group must not come back from the modify");
    }

    private static ElastiCacheService.CreateReplicationGroupRequest requestWithParameterGroup(
            String groupId, String parameterGroupName) {
        return new ElastiCacheService.CreateReplicationGroupRequest(groupId, "test",
                AuthMode.NO_AUTH, null, "us-east-1", null, null, null,
                parameterGroupName, null, null, null, null,
                null, null, null, null, ReplicationGroupSettings.defaults(), Map.of(), null, null);
    }

    @Test
    void createReferencingAnUnknownParameterGroupIsRefusedBeforeProvisioning() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createReplicationGroup(requestWithParameterGroup("grp", "absent-pg")));

        assertEquals("CacheParameterGroupNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
        verify(containerManager, never()).start(anyString(), anyString(), any());
        verify(containerManager, never()).start(anyString(), anyString(), any(), any());
        assertThrows(AwsException.class, () -> service.getReplicationGroup("grp"));
    }

    @Test
    void aParameterGroupStillReferencedByAReplicationGroupCannotBeDeleted() {
        service.createCacheParameterGroup("custom-pg", "redis7", "in use", Map.of());
        service.createReplicationGroup(requestWithParameterGroup("grp", "custom-pg"));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.deleteCacheParameterGroup("custom-pg"));
        assertEquals("InvalidCacheParameterGroupState", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(service.findParameterGroup("custom-pg").isPresent(),
                "a refused delete must leave the group in place");

        service.deleteReplicationGroup("grp");
        service.deleteCacheParameterGroup("custom-pg");
        assertTrue(service.findParameterGroup("custom-pg").isEmpty());
    }

    @Test
    void aModifiedReplicationGroupUsesItsNewParameterGroupAndLetsGoOfTheOldOne() {
        service.createCacheParameterGroup("old-pg", "valkey8", "before", Map.of());
        service.createCacheParameterGroup("new-pg", "valkey8", "after", Map.of());
        service.createReplicationGroup(requestWithParameterGroup("grp", "old-pg"));

        useParameterGroup("grp", "new-pg");
        service.modifyReplicationGroup("grp", null, null, ReplicationGroupSettings.unchanged());

        assertEquals("new-pg", service.getReplicationGroup("grp").getCacheParameterGroupName());
        service.deleteCacheParameterGroup("old-pg");
        assertEquals("InvalidCacheParameterGroupState",
                assertThrows(AwsException.class, () -> service.deleteCacheParameterGroup("new-pg")).getErrorCode());
    }

    @Test
    void aModifyNamingAnUnknownParameterGroupIsRefusedAndChangesNothing() {
        service.createCacheParameterGroup("old-pg", "valkey8", "before", Map.of());
        service.createReplicationGroup(requestWithParameterGroup("grp", "old-pg"));

        assertRefused("CacheParameterGroupNotFound", 404, "CacheParameterGroup absent-pg not found.",
                () -> service.modifyReplicationGroup("grp", null, null,
                        new ReplicationGroupSettings(null, null, 7, null, null, null,
                                ParameterGroupChange.of("absent-pg", null, null))));

        ReplicationGroup group = service.getReplicationGroup("grp");
        assertEquals("old-pg", group.getCacheParameterGroupName());
        assertEquals(0, group.getSnapshotRetentionLimit());
    }

    /** The parameter group is held only while the modify runs, so a refused one leaves it free to delete. */
    @ParameterizedTest
    @ValueSource(strings = {"default.valkey8", "default.valkey8.cluster.on"})
    void aModifyCannotTurnClusterModeOnOrOff(String current) {
        stubPerNodeContainers();
        boolean clusterMode = current.endsWith(".cluster.on");
        service.createCacheParameterGroup("other-mode", "valkey8", "the other mode", Map.of());
        service.modifyCacheParameterGroup("other-mode", Map.of("cluster-enabled", clusterMode ? "no" : "yes"));
        service.createReplicationGroup(requestWithParameterGroup("grp", current));
        assertEquals(clusterMode, service.getReplicationGroup("grp").isClusterEnabled());

        assertRefused("InvalidParameterValue", "The parameter cluster-enabled has a different value in the "
                + "requested parameter group than the current parameter group. This parameter value cannot be changed "
                + "for a cache cluster.", () -> useParameterGroup("grp", "other-mode"));

        assertEquals(current, service.getReplicationGroup("grp").getCacheParameterGroupName());
        service.deleteCacheParameterGroup("other-mode");
    }

    /** Its nodes decide, not the parameter group it has, whose cluster-enabled can change after the create. */
    @Test
    void aClusterModeGroupCanMoveToAClusterModeParameterGroupWhateverItsCurrentOneSays() {
        stubPerNodeContainers();
        service.createCacheParameterGroup("edited-pg", "valkey8", "edited later", Map.of());
        service.modifyCacheParameterGroup("edited-pg", Map.of("cluster-enabled", "yes"));
        service.createReplicationGroup(requestWithParameterGroup("grp", "edited-pg"));
        service.modifyCacheParameterGroup("edited-pg", Map.of("cluster-enabled", "no"));

        useParameterGroup("grp", "default.valkey8.cluster.on");

        assertEquals("default.valkey8.cluster.on", service.getReplicationGroup("grp").getCacheParameterGroupName());
    }

    @ParameterizedTest
    @CsvSource({"default.redis7, , , redis7, valkey8", "default.valkey7, , , valkey7, valkey8",
            "default.redis7, '', '', redis7, valkey8",
            "default.valkey8, valkey, 9.0, valkey8, valkey9"})
    void aModifyRefusesAParameterGroupOfAnotherFamily(String name, String engine, String version, String found,
                                                      String expected) {
        service.createReplicationGroup(requestWithParameterGroup("grp", "default.valkey8"));

        assertRefused("InvalidParameterCombination", "Expected a parameter group of family " + expected
                        + " but found one of family " + found,
                () -> useParameterGroup("grp", ParameterGroupChange.of(name, engine, version)));

        assertEquals("default.valkey8", service.getReplicationGroup("grp").getCacheParameterGroupName());
    }

    /** AWS takes the parameter group of the version the same request upgrades to. Floci keeps the version. */
    @Test
    void anUpgradeTakesTheParameterGroupOfItsNewVersion() {
        service.createReplicationGroup(requestWithParameterGroup("grp", "default.valkey8"));

        useParameterGroup("grp", ParameterGroupChange.of("default.valkey9", null, "9.0"));

        assertEquals("default.valkey9", service.getReplicationGroup("grp").getCacheParameterGroupName());
    }

    /** On AWS the group has the new version by then, so its family stays valid without naming the version again. */
    @Test
    void afterAnUpgradeAnotherParameterGroupOfTheNewFamilyIsTaken() {
        service.createCacheParameterGroup("other-valkey9", "valkey9", "the new family", Map.of());
        service.createReplicationGroup(requestWithParameterGroup("grp", "default.valkey8"));
        useParameterGroup("grp", ParameterGroupChange.of("default.valkey9", null, "9.0"));

        useParameterGroup("grp", "other-valkey9");

        assertEquals("other-valkey9", service.getReplicationGroup("grp").getCacheParameterGroupName());
    }

    private void useParameterGroup(String groupId, String parameterGroupName) {
        useParameterGroup(groupId, ParameterGroupChange.of(parameterGroupName, null, null));
    }

    private void useParameterGroup(String groupId, ParameterGroupChange change) {
        service.modifyReplicationGroup(groupId, null, null,
                new ReplicationGroupSettings(null, null, null, null, null, null, change));
    }

    @Test
    void aParameterGroupNamedByAProvisioningCreateCannotBeDeleted() throws InterruptedException {
        service.createCacheParameterGroup("custom-pg", "redis7", "in use", Map.of());
        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        when(containerManager.tryStart(anyString(), anyString(), any())).thenAnswer(inv -> {
            startedLatch.countDown();
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS), "test timed out waiting for release");
            return new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379);
        });

        Thread create = new Thread(() ->
                service.createReplicationGroup(requestWithParameterGroup("grp", "custom-pg")));
        create.start();
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "create never reached container start");

        // The replication group is not stored yet: only the reservation can refuse this.
        AwsException ex = assertThrows(AwsException.class,
                () -> service.deleteCacheParameterGroup("custom-pg"));
        assertEquals("InvalidCacheParameterGroupState", ex.getErrorCode());
        assertTrue(service.findParameterGroup("custom-pg").isPresent());

        releaseLatch.countDown();
        create.join(5000);

        assertEquals("custom-pg", service.getReplicationGroup("grp").getCacheParameterGroupName());
        assertEquals("InvalidCacheParameterGroupState",
                assertThrows(AwsException.class, () -> service.deleteCacheParameterGroup("custom-pg"))
                        .getErrorCode());

        service.deleteReplicationGroup("grp");
        service.deleteCacheParameterGroup("custom-pg");
        assertTrue(service.findParameterGroup("custom-pg").isEmpty());
    }

    @Test
    void aClaimHeldByOneAccountDoesNotBlockAnotherAccountsDeleteOfItsOwnSameNamedGroup()
            throws InterruptedException {
        // Storage prefixes keys with the account of the calling thread; the default account
        // applies to a thread that never registered one.
        ConcurrentHashMap<Thread, String> accountByThread = new ConcurrentHashMap<>();
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(inv -> accountByThread.get(Thread.currentThread()));
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        when(requestContextInstance.get()).thenReturn(requestContext);
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), requestContextInstance, "000000000000"));
        ElastiCacheService svc = new ElastiCacheService(containerManager,
                memcachedContainerManager, proxyManager, clusterFormation,
                factory, config, mock(Ec2Service.class),
                new RegionResolver("us-east-1", "000000000000"), kmsService, mock(CloudWatchLogsService.class), provisioningIds, mock(Event.class));

        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        when(containerManager.tryStart(anyString(), anyString(), any())).thenAnswer(inv -> {
            startedLatch.countDown();
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS), "test timed out waiting for release");
            return new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379);
        });

        // Account A: owns shared-pg and is provisioning a replication group that names it.
        Thread accountA = new Thread(() -> {
            accountByThread.put(Thread.currentThread(), "111111111111");
            svc.createCacheParameterGroup("shared-pg", "redis7", "account A", Map.of());
            svc.createReplicationGroup(requestWithParameterGroup("grp", "shared-pg"));
        });
        accountA.start();
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "create never reached container start");

        // Account B: owns an unrelated shared-pg of its own; account A's claim must not hold it.
        accountByThread.put(Thread.currentThread(), "222222222222");
        svc.createCacheParameterGroup("shared-pg", "redis7", "account B", Map.of());
        svc.deleteCacheParameterGroup("shared-pg");
        assertTrue(svc.findParameterGroup("shared-pg").isEmpty());

        // Account A's own group is still held by its in-flight create.
        accountByThread.put(Thread.currentThread(), "111111111111");
        assertEquals("InvalidCacheParameterGroupState",
                assertThrows(AwsException.class, () -> svc.deleteCacheParameterGroup("shared-pg"))
                        .getErrorCode());

        releaseLatch.countDown();
        accountA.join(5000);
        assertEquals("shared-pg", svc.getReplicationGroup("grp").getCacheParameterGroupName());
    }

    @Test
    void aUserGroupClaimHeldByOneAccountDoesNotBlockAnotherAccountsDeleteOfItsOwnSameNamedGroup()
            throws InterruptedException {
        ConcurrentHashMap<Thread, String> accountByThread = new ConcurrentHashMap<>();
        RequestContext requestContext = mock(RequestContext.class);
        when(requestContext.getAccountId()).thenAnswer(inv -> accountByThread.get(Thread.currentThread()));
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requestContextInstance = mock(Instance.class);
        when(requestContextInstance.get()).thenReturn(requestContext);
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), requestContextInstance, "000000000000"));
        ElastiCacheService svc = new ElastiCacheService(containerManager,
                memcachedContainerManager, proxyManager, clusterFormation,
                factory, config, mock(Ec2Service.class),
                new RegionResolver("us-east-1", "000000000000"), kmsService, mock(CloudWatchLogsService.class), provisioningIds, mock(Event.class));

        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        when(containerManager.tryStart(anyString(), anyString(), any())).thenAnswer(inv -> {
            startedLatch.countDown();
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS), "test timed out waiting for release");
            return new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379);
        });

        // Account A: owns shared-ug and is provisioning a replication group that names it.
        Thread accountA = new Thread(() -> {
            accountByThread.put(Thread.currentThread(), "111111111111");
            svc.createUser("default-user-id", "default", AuthMode.PASSWORD,
                    List.of("default-pass"), "on ~* +@all", null);
            svc.createUserGroup("shared-ug", "redis", List.of("default-user-id"), "us-east-1");
            svc.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest(
                    "grp", "test", AuthMode.IAM, null, "us-east-1", "redis", "7.0", null, null, null, null,
                    null, null, null, null, null, null, new ReplicationGroupSettings(null, null, null, null, null, true), Map.of(),
                    List.of("shared-ug"), null));
        });
        accountA.start();
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "create never reached container start");

        // Account B: owns an unrelated shared-ug of its own; account A's claim must not hold it.
        accountByThread.put(Thread.currentThread(), "222222222222");
        svc.createUser("default-user-id", "default", AuthMode.PASSWORD,
                List.of("default-pass"), "on ~* +@all", null);
        svc.createUserGroup("shared-ug", "redis", List.of("default-user-id"), "us-east-1");
        svc.deleteUserGroup("shared-ug");

        // Account A's own user group is still held by its in-flight create.
        accountByThread.put(Thread.currentThread(), "111111111111");
        assertEquals("InvalidUserGroupState",
                assertThrows(AwsException.class, () -> svc.deleteUserGroup("shared-ug")).getErrorCode());

        releaseLatch.countDown();
        accountA.join(5000);
        assertEquals(Set.of("shared-ug"), svc.getReplicationGroup("grp").getUserGroupIds());
    }

    @Test
    void aFailedCreateReleasesItsClaimOnTheParameterGroup() {
        service.createCacheParameterGroup("custom-pg", "redis7", "in use", Map.of());
        when(containerManager.tryStart(anyString(), anyString(), any()))
                .thenThrow(new RuntimeException("docker is down"));

        assertThrows(RuntimeException.class,
                () -> service.createReplicationGroup(requestWithParameterGroup("grp", "custom-pg")));

        service.deleteCacheParameterGroup("custom-pg");
        assertTrue(service.findParameterGroup("custom-pg").isEmpty());
    }

    @Test
    void aCreateThatFailsBeforeProvisioningStillReleasesItsClaimOnTheParameterGroup() {
        service.createCacheParameterGroup("custom-pg", "redis7", "in use", Map.of());
        service.createReplicationGroup("grp", "test", AuthMode.NO_AUTH, null, "us-east-1");

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createReplicationGroup(requestWithParameterGroup("grp", "custom-pg")));
        assertEquals("ReplicationGroupAlreadyExists", ex.jsonType());

        service.deleteCacheParameterGroup("custom-pg");
        assertTrue(service.findParameterGroup("custom-pg").isEmpty());
    }

    // ── CreateCacheCluster: single-node redis/valkey ──────────────────────────

    private static ElastiCacheService.CreateCacheClusterRequest cacheClusterRequest(
            String clusterId, String engine, Integer numCacheNodes) {
        return cacheClusterRequest(clusterId, engine, numCacheNodes, AuthMode.NO_AUTH, null, null);
    }

    private static ElastiCacheService.CreateCacheClusterRequest cacheClusterRequest(
            String clusterId, String engine, Integer numCacheNodes, AuthMode authMode,
            String authToken, String parameterGroupName) {
        return new ElastiCacheService.CreateCacheClusterRequest(clusterId, engine, null, null,
                numCacheNodes, null, authMode, authToken, parameterGroupName, null,
                null, null, null, null, null, null, null, null, "us-east-1", Map.of());
    }

    @Test
    void singleNodeRedisClusterIsBackedByAValkeyContainerBehindAProxy() {
        // The point of the path: terraform's aws_elasticache_cluster with engine "redis" sends
        // this call, and the endpoint it reads back has to answer. That means a container and a
        // proxy on the port the describe reports, not a metadata-only record.
        CacheCluster cluster = service.createCacheCluster(cacheClusterRequest("tf-redis", "redis", 1));

        assertEquals("redis", cluster.getEngine());
        assertEquals("7.1", cluster.getEngineVersion());
        assertEquals("cache.t4g.micro", cluster.getCacheNodeType());
        assertEquals(1, cluster.getNumCacheNodes());
        assertEquals(CacheClusterStatus.AVAILABLE, cluster.getCacheClusterStatus());
        assertEquals("localhost", cluster.getConfigurationEndpoint().address());
        assertEquals(16379, cluster.getConfigurationEndpoint().port());
        assertEquals("arn:aws:elasticache:us-east-1:000000000000:cluster:tf-redis", cluster.getArn());

        verify(containerManager).tryStart(eq("tf-redis"), eq("valkey/valkey:8"), any());
        verify(proxyManager).startProxy(eq("tf-redis"), eq(AuthMode.NO_AUTH), eq(16379),
                eq("localhost"), eq(6379), any());

        // read back through a separate call, not the create's own return value
        assertEquals("tf-redis", service.findCacheClusters("tf-redis").getFirst().getCacheClusterId());
    }

    @Test
    void valkeyCacheClusterTakesTheValkeyEngineVersionDefault() {
        assertEquals("8.1", service.createCacheCluster(cacheClusterRequest("tf-valkey", "valkey", null))
                .getEngineVersion());
    }

    @Test
    void redisCacheClusterWithMoreThanOneNodeIsRefusedAsOnAws() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createCacheCluster(cacheClusterRequest("too-big", "redis", 2)));

        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals("NumCacheNodes should be 1 if engine is redis", ex.getMessage());
        verify(containerManager, never()).tryStart(eq("too-big"), anyString(), any());
        assertTrue(service.findCacheClusters("too-big").isEmpty());
    }

    @Test
    void createCacheClusterWithAuthTokenAndTransitEncryptionDisabledIsRefused() {
        ElastiCacheService.CreateCacheClusterRequest req = new ElastiCacheService.CreateCacheClusterRequest(
                "no-tls-auth", "redis", null, null,
                1, null, AuthMode.PASSWORD, "secret-auth-token", null, null,
                null, null, null, null, null, null, null, null, "us-east-1", Map.of(), null, false);

        AwsException ex = assertThrows(AwsException.class, () -> service.createCacheCluster(req));

        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("Transit encryption must be enabled to use an auth token.", ex.getMessage());
        verify(containerManager, never()).tryStart(eq("no-tls-auth"), anyString(), any());
        assertTrue(service.findCacheClusters("no-tls-auth").isEmpty());
    }

    @Test
    void duplicateCacheClusterIdIsRefused() {
        service.createCacheCluster(cacheClusterRequest("dupe", "redis", 1));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createCacheCluster(cacheClusterRequest("dupe", "redis", 1)));
        // botocore elasticache/2015-02-02 codes this CacheClusterAlreadyExists: the Fault suffix
        // is the shape name, not the wire code, and an SDK matches on the code.
        assertEquals("CacheClusterAlreadyExists", ex.getErrorCode());
    }

    @Test
    void deletingACacheClusterStopsItsProxyAndContainerAndFreesThePort() {
        service.createCacheCluster(cacheClusterRequest("cc", "redis", 1));

        service.deleteCacheCluster("cc");

        verify(proxyManager).stopProxy("cc");
        verify(containerManager).stop(any());
        assertTrue(service.findCacheClusters("cc").isEmpty());
        assertEquals("CacheClusterNotFound",
                assertThrows(AwsException.class, () -> service.deleteCacheCluster("cc")).getErrorCode());

        // the freed proxy port goes to the next cluster rather than being leaked
        assertEquals(16379, service.createCacheCluster(cacheClusterRequest("cc2", "redis", 1))
                .getConfigurationEndpoint().port());
    }

    @Test
    void aCacheClusterAndAReplicationGroupNeverShareAProxyPort() {
        service.createReplicationGroup("grp", "d", AuthMode.NO_AUTH, null, "us-east-1");

        assertEquals(16380, service.createCacheCluster(cacheClusterRequest("cc", "redis", 1))
                .getConfigurationEndpoint().port());
    }

    @Test
    void aCacheClusterHoldsItsParameterGroupAgainstDeletion() {
        service.createCacheParameterGroup("cc-pg", "redis7", "in use", Map.of());
        service.createCacheCluster(
                cacheClusterRequest("cc", "redis", 1, AuthMode.NO_AUTH, null, "cc-pg"));

        assertEquals("InvalidCacheParameterGroupState",
                assertThrows(AwsException.class, () -> service.deleteCacheParameterGroup("cc-pg"))
                        .getErrorCode());
    }

    @Test
    void aMemcachedClusterHoldsItsParameterGroupAgainstDeletion() {
        ElastiCacheMemcachedService memcached = memcachedService();
        service.createCacheParameterGroup("mc-pg", "memcached1.6", "in use", Map.of());
        memcached.createCacheCluster(cacheClusterRequest("mc", "memcached", 1, AuthMode.NO_AUTH, null, "mc-pg"));

        assertEquals("InvalidCacheParameterGroupState",
                assertThrows(AwsException.class, () -> service.deleteCacheParameterGroup("mc-pg"))
                        .getErrorCode());

        memcached.deleteCacheCluster("mc");
        service.deleteCacheParameterGroup("mc-pg");
        assertTrue(service.findParameterGroup("mc-pg").isEmpty());
    }

    @Test
    void anAuthTokenOnACacheClusterIsValidatedAgainstThatClusterAlone() {
        service.createCacheCluster(
                cacheClusterRequest("auth-cc", "redis", 1, AuthMode.PASSWORD, "s3cret-token", null));

        assertTrue(service.validateCacheClusterPassword("auth-cc", null, "s3cret-token"));
        assertFalse(service.validateCacheClusterPassword("auth-cc", null, "wrong"));
        assertFalse(service.validateCacheClusterPassword("other-cc", null, "s3cret-token"));
    }

    @Test
    void aCacheClusterCannotTakeTheIdOfALiveReplicationGroup() {
        // Not a cosmetic clash. Both name their container valkey-<id> and register their proxy
        // under the id, so letting this through would have ElastiCacheContainerManager.start
        // removeIfExists the group's running container and the proxy registry overwrite its
        // entry, leaving a listener bound that nothing can stop.
        service.createReplicationGroup("shared", "d", AuthMode.NO_AUTH, null, "us-east-1");

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createCacheCluster(cacheClusterRequest("shared", "redis", 1)));

        assertEquals("CacheClusterAlreadyExists", ex.getErrorCode());
        // the live group kept its container and its proxy: nothing was started or removed for the
        // refused request
        verify(containerManager, times(1)).tryStart(eq("shared"), anyString(), any());
        verify(containerManager, never()).stopByGroupId("shared");
        verify(proxyManager, times(1)).startProxy(eq("shared"), any(), anyInt(), anyString(), anyInt(), any());
        assertEquals("shared", service.getReplicationGroup("shared").getReplicationGroupId());
    }

    @Test
    void aReplicationGroupCannotTakeTheIdOfALiveCacheCluster() {
        service.createCacheCluster(cacheClusterRequest("shared", "redis", 1));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createReplicationGroup("shared", "d", AuthMode.NO_AUTH, null, "us-east-1"));

        assertEquals("ReplicationGroupAlreadyExists", ex.getErrorCode());
        verify(containerManager, times(1)).tryStart(eq("shared"), anyString(), any());
        verify(containerManager, never()).stopByGroupId("shared");
        assertEquals("shared", service.findCacheClusters("shared").getFirst().getCacheClusterId());
    }

    @Test
    void twoConcurrentCreatesOfOneIdCannotBothProvisionIt() throws Exception {
        // The stored-record check alone cannot separate them: neither create has stored anything
        // while the other is inside tryStart, so both would pass it, and the loser's rollback
        // would stopByGroupId the winner's container out from under it.
        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        when(containerManager.tryStart(eq("raced"), anyString(), any())).thenAnswer(inv -> {
            startedLatch.countDown();
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS), "test timed out waiting for release");
            return new ElastiCacheContainerHandle("cid", "raced", "localhost", 6379);
        });

        Thread winner = new Thread(() -> service.createCacheCluster(cacheClusterRequest("raced", "redis", 1)));
        winner.start();
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "create never reached container start");

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createCacheCluster(cacheClusterRequest("raced", "redis", 1)));
        assertEquals("CacheClusterAlreadyExists", ex.getErrorCode());
        // the loser must not have reached for the container the winner is still starting
        verify(containerManager, never()).stopByGroupId("raced");

        releaseLatch.countDown();
        winner.join(5000);
        assertEquals("raced", service.findCacheClusters("raced").getFirst().getCacheClusterId());
        verify(containerManager, times(1)).tryStart(eq("raced"), anyString(), any());
    }

    @Test
    void aReplicationGroupCreateIsBlockedByAnInFlightCacheClusterCreateOfThatId() throws Exception {
        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        when(containerManager.tryStart(eq("raced"), anyString(), any())).thenAnswer(inv -> {
            startedLatch.countDown();
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS), "test timed out waiting for release");
            return new ElastiCacheContainerHandle("cid", "raced", "localhost", 6379);
        });

        Thread cacheCluster = new Thread(() -> service.createCacheCluster(cacheClusterRequest("raced", "redis", 1)));
        cacheCluster.start();
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "create never reached container start");

        assertEquals("ReplicationGroupAlreadyExists",
                assertThrows(AwsException.class, () -> service.createReplicationGroup(
                        "raced", "d", AuthMode.NO_AUTH, null, "us-east-1")).getErrorCode());
        verify(containerManager, never()).stopByGroupId("raced");

        releaseLatch.countDown();
        cacheCluster.join(5000);
    }

    @Test
    void theOptionalMembersARequestCarriesAreStoredAndTheRestDefaulted() {
        // Every one of these is an optional aws_elasticache_cluster argument. Dropping any of them
        // reads back as unset on the next plan, which is a diff terraform can never settle.
        CacheCluster cluster = service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                "settings-cc", "redis", null, null, 1, null, AuthMode.NO_AUTH, null, null, null,
                5, "03:00-05:00", "Tue:04:00-Tue:05:00", "us-east-1b", List.of("sg-123"),
                "ipv4", "ipv4", true, "us-east-1", Map.of()));

        assertEquals(5, cluster.getSnapshotRetentionLimit());
        assertEquals("03:00-05:00", cluster.getSnapshotWindow());
        assertEquals("tue:04:00-tue:05:00", cluster.getPreferredMaintenanceWindow());
        assertEquals("us-east-1b", cluster.getPreferredAvailabilityZone());
        assertEquals(List.of("sg-123"), cluster.getSecurityGroupIds());
        assertTrue(cluster.isAtRestEncryptionEnabled());

        // and a request that carries none of them still reads back concrete values, not zeroes
        CacheCluster bare = service.createCacheCluster(cacheClusterRequest("bare-cc", "redis", 1));
        assertEquals(0, bare.getSnapshotRetentionLimit());
        assertEquals("00:00-01:00", bare.getSnapshotWindow());
        assertEquals("mon:00:00-mon:03:00", bare.getPreferredMaintenanceWindow());
        assertEquals("us-east-1a", bare.getPreferredAvailabilityZone());
        assertEquals("ipv4", bare.getNetworkType());
        assertEquals("ipv4", bare.getIpDiscovery());
        assertFalse(bare.isAtRestEncryptionEnabled());
    }

    @Test
    void theSnapshotMembersTakeTheReplicationGroupsChecks() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                        "bad-cc", "redis", null, null, 1, null, AuthMode.NO_AUTH, null, null, null,
                        99, null, null, null, null, null, null, null, "us-east-1", Map.of())));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("Retention limit must be between 0 and 35"), ex.getMessage());

        assertEquals("InvalidParameterValue",
                assertThrows(AwsException.class,
                        () -> service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                                "bad-cc", "redis", null, null, 1, null, AuthMode.NO_AUTH, null, null, null,
                                null, null, "notaday:04:00-notaday:05:00", null, null, null, null, null,
                                "us-east-1", Map.of()))).getErrorCode());

        // a refused request provisions nothing
        verify(containerManager, never()).tryStart(eq("bad-cc"), anyString(), any());
        assertTrue(service.findCacheClusters("bad-cc").isEmpty());
    }

    @Test
    void aStandaloneClusterIsListedAsAnExplorerResource() {
        service.createCacheCluster(cacheClusterRequest("explorer-cc", "redis", 1));

        assertTrue(service.getResources().stream().anyMatch(r ->
                        "arn:aws:elasticache:us-east-1:000000000000:cluster:explorer-cc".equals(r.arn())),
                "the standalone cluster must appear in the resource explorer alongside groups");
    }

    /** A second service over the same stores: what a restart leaves behind, minus the runtime. */
    private ElastiCacheService serviceAfterRestart() {
        return new ElastiCacheService(containerManager, memcachedContainerManager, proxyManager, clusterFormation,
                storageFactory, config, ec2Service, new RegionResolver("us-east-1", "000000000000"),
                kmsService, mock(CloudWatchLogsService.class), provisioningIds, mock(Event.class));
    }

    private ElastiCacheMemcachedService memcachedService() {
        return new ElastiCacheMemcachedService(memcachedContainerManager, storageFactory, config, provisioningIds,
                ElastiCacheMemcachedServiceTest.REGION_RESOLVER);
    }

    @Test
    void aPersistedClusterKeepsItsPortAcrossARestart() {
        // Before this, nothing re-added the port to usedPorts on startup: the restored cluster
        // went on advertising 16379 while the next create was handed the same 16379, and the
        // first delete then freed the second cluster's reservation.
        assertEquals(16379, service.createCacheCluster(cacheClusterRequest("persisted", "redis", 1))
                .getConfigurationEndpoint().port());

        ElastiCacheService restarted = serviceAfterRestart();
        restarted.restorePersistedRuntime().join();

        assertEquals(16380, restarted.createCacheCluster(cacheClusterRequest("after", "redis", 1))
                .getConfigurationEndpoint().port());
        assertEquals(16379, restarted.findCacheClusters("persisted").getFirst()
                .getConfigurationEndpoint().port());
    }

    private static StorageFactory storageWithStandaloneCluster(String clusterId) {
        StorageFactory storageFactory = sharedStorageFactory();
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(beforeRestart);
        serviceWith(storageFactory, beforeRestart, mock(ElastiCacheProxyManager.class),
                mock(ValkeyClusterFormation.class))
                .createCacheCluster(cacheClusterRequest(clusterId, "redis", 1, AuthMode.PASSWORD,
                        "a-long-enough-auth-token", null));
        return storageFactory;
    }

    @Test
    void restorePersistedRuntimeReprovisionsStandaloneCacheClusters() {
        // The shape aws_elasticache_cluster actually creates. Left unrestored it is the exact
        // state #4094 fixed for every other shape: available with nothing behind the endpoint.
        StorageFactory storageFactory = storageWithStandaloneCluster("tf-redis");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(restartedContainers);
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        verify(restartedContainers).tryStart(eq("tf-redis"), anyString(), any());
        verify(restartedProxies).startProxy(eq("tf-redis"), eq(AuthMode.PASSWORD), eq(16379),
                eq("localhost"), eq(6379), any());
        CacheCluster restored = restarted.findCacheClusters("tf-redis").getFirst();
        assertEquals(CacheClusterStatus.AVAILABLE, restored.getCacheClusterStatus());
        assertEquals(16379, restored.getConfigurationEndpoint().port());
        assertEquals("cid-tf-redis", restored.getContainerId(),
                "A restored cluster must track the container it actually has");
    }

    @Test
    void standaloneClusterRestoreFailureReportsRestoreFailedAndReleasesThePort() {
        StorageFactory storageFactory = storageWithStandaloneCluster("tf-redis");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        // Only the restore fails: the create that checks the port was freed must still get through.
        when(restartedContainers.tryStart(eq("tf-redis"), anyString(), any()))
                .thenThrow(new RuntimeException("container failed"));
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        CacheCluster failed = restarted.findCacheClusters("tf-redis").getFirst();
        assertEquals(CacheClusterStatus.RESTORE_FAILED, failed.getCacheClusterStatus(),
                "restore-failed is the value CacheClusterStatus models; create-failed is not");
        assertNull(failed.getConfigurationEndpoint(),
                "A cluster whose data plane is gone must not advertise an endpoint");
        verify(restartedProxies, never()).startProxy(anyString(), any(), anyInt(), anyString(),
                anyInt(), any());

        CacheCluster next = restarted.createCacheCluster(cacheClusterRequest("next", "redis", 1));
        assertEquals(16379, next.getConfigurationEndpoint().port(),
                "The failed restore's port must be released for the next cluster");
    }

    @Test
    void standaloneClusterRestoreWithoutADockerDaemonKeepsTheClusterAvailable() {
        StorageFactory storageFactory = storageWithStandaloneCluster("tf-redis");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        when(restartedContainers.tryStart(anyString(), anyString(), any())).thenReturn(null);
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        CacheCluster restored = restarted.findCacheClusters("tf-redis").getFirst();
        assertEquals(CacheClusterStatus.AVAILABLE, restored.getCacheClusterStatus(),
                "No reachable daemon is the create path's documented degraded mode, not a failure");
        assertNull(restored.getContainerId());
        verify(restartedProxies, never()).startProxy(anyString(), any(), anyInt(), anyString(),
                anyInt(), any());
    }

    @Test
    void restorePersistedRuntimeSkipsStandaloneClustersBeingDeleted() {
        StorageFactory storageFactory = storageWithStandaloneCluster("tf-redis");
        ElastiCacheContainerManager beforeRestart = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(beforeRestart);
        ElastiCacheService before = serviceWith(storageFactory, beforeRestart,
                mock(ElastiCacheProxyManager.class), mock(ValkeyClusterFormation.class));
        // The in-memory backend hands back the stored instance, so this is the persisted record.
        before.findCacheClusters("tf-redis").getFirst()
                .setCacheClusterStatus(CacheClusterStatus.DELETING);

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        stubSingleNodeContainer(restartedContainers);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                mock(ElastiCacheProxyManager.class), mock(ValkeyClusterFormation.class));

        restarted.restorePersistedRuntime().join();

        verify(restartedContainers, never()).tryStart(anyString(), anyString(), any());
        assertEquals(CacheClusterStatus.DELETING,
                restarted.findCacheClusters("tf-redis").getFirst().getCacheClusterStatus());
    }

    @Test
    void restoreDoesNotResurrectAStandaloneClusterDeletedWhileItWasRestoring() {
        StorageFactory storageFactory = storageWithStandaloneCluster("tf-redis");

        ElastiCacheContainerManager restartedContainers = mock(ElastiCacheContainerManager.class);
        ElastiCacheProxyManager restartedProxies = mock(ElastiCacheProxyManager.class);
        ElastiCacheService restarted = serviceWith(storageFactory, restartedContainers,
                restartedProxies, mock(ValkeyClusterFormation.class));
        ElastiCacheContainerHandle restoredHandle =
                new ElastiCacheContainerHandle("cid-restored", "tf-redis", "localhost", 6379);
        // The delete lands in the window the cluster's monitor closes: the container is up, the
        // record has not been written back yet.
        when(restartedContainers.tryStart(eq("tf-redis"), anyString(), any())).thenAnswer(inv -> {
            restarted.deleteCacheCluster("tf-redis");
            // Takes the port that delete just freed, so a restore that released it a second
            // time would hand the same port out twice.
            restarted.createCacheCluster(cacheClusterRequest("after", "redis", 1));
            return restoredHandle;
        });

        restarted.restorePersistedRuntime().join();

        assertTrue(restarted.findCacheClusters("tf-redis").isEmpty(),
                "A cluster deleted while it was restoring must stay deleted");
        verify(restartedProxies, never()).startProxy(eq("tf-redis"), any(), anyInt(), anyString(),
                anyInt(), any());
        verify(restartedContainers).stop(restoredHandle);

        CacheCluster next = restarted.createCacheCluster(cacheClusterRequest("third", "redis", 1));
        assertEquals(16380, next.getConfigurationEndpoint().port(),
                "The abandoned restore must leave 'after' holding the port the delete released");
    }

    @Test
    void deletingARestoredClusterFreesThePortItActuallyHolds() {
        service.createCacheCluster(cacheClusterRequest("persisted", "redis", 1));
        ElastiCacheService restarted = serviceAfterRestart();
        restarted.restorePersistedRuntime().join();
        restarted.createCacheCluster(cacheClusterRequest("after", "redis", 1));

        restarted.deleteCacheCluster("persisted");

        // 16379 is free again because that record owned it; 16380 is still the other cluster's
        assertEquals(16379, restarted.createCacheCluster(cacheClusterRequest("third", "redis", 1))
                .getConfigurationEndpoint().port());
        assertEquals(16380, restarted.findCacheClusters("after").getFirst()
                .getConfigurationEndpoint().port());
    }

    @Test
    void deletingARecordThatNeverHeldItsPortDoesNotFreeTheHoldersPort() {
        // Two records advertising one port: only one can hold it. Here the holder is the created
        // cluster and the other record never reserved anything, so its delete must leave the
        // reservation alone rather than hand a live cluster's port to the next create.
        service.createCacheCluster(cacheClusterRequest("holder", "redis", 1));
        AccountAwareStorageBackend<CacheCluster> store = storageFactory.create("elasticache",
                "elasticache-redis-clusters.json", new TypeReference<Map<String, CacheCluster>>() {});
        store.put("squatter", new CacheCluster("squatter", CacheClusterStatus.AVAILABLE, "redis",
                "7.1", new Endpoint("localhost", 16379), Instant.now()));

        service.deleteCacheCluster("squatter");

        assertEquals(16380, service.createCacheCluster(cacheClusterRequest("next", "redis", 1))
                        .getConfigurationEndpoint().port(),
                "16379 is still held by the cluster that actually reserved it");
    }

    @Test
    void deletingAGroupThatNeverHeldItsPortDoesNotFreeTheHoldersPort() {
        // The same asymmetry on the replication-group side: a group written straight into the
        // store advertises 16379 without ever reserving it, so its delete must not free the
        // reservation the cluster is holding.
        service.createCacheCluster(cacheClusterRequest("holder", "redis", 1));
        AccountAwareStorageBackend<ReplicationGroup> store = storageFactory.create("elasticache",
                "elasticache-groups.json", new TypeReference<Map<String, ReplicationGroup>>() {});
        store.put("squatter", new ReplicationGroup("squatter", "d", ReplicationGroupStatus.AVAILABLE,
                AuthMode.NO_AUTH, new Endpoint("localhost", 16379), Instant.now(), 16379));

        service.deleteReplicationGroup("squatter");

        assertEquals(16380, service.createCacheCluster(cacheClusterRequest("next", "redis", 1))
                        .getConfigurationEndpoint().port(),
                "16379 is still held by the cluster that actually reserved it");
    }

    @Test
    void deletingAGroupCreatedInProcessFreesItsPort() {
        // The ordinary path, which the squatter and restored-group tests both step around: a
        // group created here holds its port, so its delete has to give it back.
        service.createReplicationGroup("grp", "d", AuthMode.NO_AUTH, null, "us-east-1");

        service.deleteReplicationGroup("grp");

        assertEquals(16379, service.createCacheCluster(cacheClusterRequest("next", "redis", 1))
                .getConfigurationEndpoint().port());
    }

    @Test
    void deletingARestoredGroupFreesThePortItActuallyHolds() {
        service.createReplicationGroup("persisted", "d", AuthMode.NO_AUTH, null, "us-east-1");
        ElastiCacheService restarted = serviceAfterRestart();
        restarted.restorePersistedRuntime().join();
        restarted.createCacheCluster(cacheClusterRequest("after", "redis", 1));

        restarted.deleteReplicationGroup("persisted");

        // 16379 is free again because that group owned it; 16380 is still the cluster's.
        assertEquals(16379, restarted.createCacheCluster(cacheClusterRequest("third", "redis", 1))
                .getConfigurationEndpoint().port());
    }

    @Test
    void aReplicationGroupCannotTakeTheIdOfAMemcachedCluster() {
        // The third store counts too: CreateReplicationGroup would otherwise name a group after
        // a live memcached cluster and take over its container and proxy registration.
        memcachedService().createCacheCluster(ElastiCacheMemcachedServiceTest.request("shared-id"));

        AwsException ex = assertThrows(AwsException.class, () -> service.createReplicationGroup(
                "shared-id", "d", AuthMode.NO_AUTH, null, "us-east-1"));

        assertEquals("ReplicationGroupAlreadyExists", ex.getErrorCode());
        verify(containerManager, never()).tryStart(eq("shared-id"), anyString(), any());
    }

    @Test
    void aPersistedReplicationGroupAlsoKeepsItsPortAcrossARestart() {
        service.createReplicationGroup("grp", "d", AuthMode.NO_AUTH, null, "us-east-1");

        ElastiCacheService restarted = serviceAfterRestart();
        restarted.restorePersistedRuntime().join();

        assertEquals(16380, restarted.createCacheCluster(cacheClusterRequest("after", "redis", 1))
                .getConfigurationEndpoint().port());
    }

    @Test
    void aCacheClusterCannotTakeTheIdOfAMemcachedCluster() {
        // One namespace: DescribeCacheClusters answers from every store, so two records sharing
        // an id would have it reported twice, each with a different engine.
        memcachedService().createCacheCluster(ElastiCacheMemcachedServiceTest.request("shared-id"));

        AwsException ex = assertThrows(AwsException.class,
                () -> service.createCacheCluster(cacheClusterRequest("shared-id", "redis", 1)));

        assertEquals("CacheClusterAlreadyExists", ex.getErrorCode());
        verify(containerManager, never()).tryStart(eq("shared-id"), anyString(), any());
    }

    @Test
    void aMemcachedClusterCannotTakeTheIdOfARedisClusterOrAGroup() {
        ElastiCacheMemcachedService memcached = memcachedService();
        service.createCacheCluster(cacheClusterRequest("redis-id", "redis", 1));
        service.createReplicationGroup("group-id", "d", AuthMode.NO_AUTH, null, "us-east-1");

        assertEquals("CacheClusterAlreadyExists",
                assertThrows(AwsException.class, () -> memcached.createCacheCluster(ElastiCacheMemcachedServiceTest.request("redis-id")))
                        .getErrorCode());
        assertEquals("CacheClusterAlreadyExists",
                assertThrows(AwsException.class, () -> memcached.createCacheCluster(ElastiCacheMemcachedServiceTest.request("group-id")))
                        .getErrorCode());
        verify(memcachedContainerManager, never()).tryStart(eq("redis-id"), anyString(), any());
        verify(memcachedContainerManager, never()).tryStart(eq("group-id"), anyString(), any());
    }

    @Test
    void aMemcachedCreateIsRefusedWhileAReplicationGroupCreateHoldsTheSameIdInFlight()
            throws InterruptedException {
        // The stores were the only thing the memcached path consulted, and neither path writes
        // its record until its container has started. Held in that window, a group create and a
        // memcached create for one id both saw three empty stores and both went on to write,
        // leaving the id in two stores with one describe reporting it twice.
        ElastiCacheMemcachedService memcached = memcachedService();
        CountDownLatch startedLatch = new CountDownLatch(1);
        CountDownLatch releaseLatch = new CountDownLatch(1);
        when(containerManager.tryStart(anyString(), anyString(), any())).thenAnswer(inv -> {
            startedLatch.countDown();
            assertTrue(releaseLatch.await(5, TimeUnit.SECONDS), "test timed out waiting for release");
            return new ElastiCacheContainerHandle("cid", "grp", "localhost", 6379);
        });

        Thread groupCreate = new Thread(() ->
                service.createReplicationGroup("shared-id", "d", AuthMode.NO_AUTH, null, "us-east-1"));
        groupCreate.start();
        assertTrue(startedLatch.await(5, TimeUnit.SECONDS), "create never reached container start");

        AwsException ex = assertThrows(AwsException.class,
                () -> memcached.createCacheCluster(ElastiCacheMemcachedServiceTest.request("shared-id")));
        assertEquals("CacheClusterAlreadyExists", ex.getErrorCode());
        verify(memcachedContainerManager, never()).tryStart(eq("shared-id"), anyString(), any());

        releaseLatch.countDown();
        groupCreate.join(5000);

        // One record for the id, in the store the winning create writes.
        assertEquals("shared-id", service.getReplicationGroup("shared-id").getReplicationGroupId());
        assertTrue(memcached.listCacheClusters(null).isEmpty(),
                "the refused memcached create must not have written a second record for the id");
    }

    @Test
    void anUnknownCacheSubnetGroupIsRefused() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                        "sng-cc", "redis", null, null, 1, null, AuthMode.NO_AUTH, null, null,
                        "no-such-group", null, null, null, null, null, null, null, null,
                        "us-east-1", Map.of())));

        assertEquals("CacheSubnetGroupNotFoundFault", ex.getErrorCode());
        // and nothing was provisioned against the name that does not resolve
        verify(containerManager, never()).tryStart(eq("sng-cc"), anyString(), any());
        assertTrue(service.findCacheClusters("sng-cc").isEmpty());
    }

    @Test
    void aKnownCacheSubnetGroupIsAcceptedAndReported() {
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-1");
        subnet.setVpcId("vpc-1");
        subnet.setAvailabilityZone("us-east-1a");
        when(ec2Service.describeSubnets(anyString(), any(), any())).thenReturn(List.of(subnet));
        service.createCacheSubnetGroup("real-group", "d", List.of("subnet-1"), Map.of());

        CacheCluster cluster = service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                "sng-cc", "redis", null, null, 1, null, AuthMode.NO_AUTH, null, null,
                "real-group", null, null, null, null, null, null, null, null,
                "us-east-1", Map.of()));

        assertEquals("real-group", cluster.getCacheSubnetGroupName());
    }

    @Test
    void deleteCacheSubnetGroupInUseByClusterThrows() {
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-1");
        subnet.setVpcId("vpc-1");
        subnet.setAvailabilityZone("us-east-1a");
        when(ec2Service.describeSubnets(anyString(), any(), any())).thenReturn(List.of(subnet));
        service.createCacheSubnetGroup("used-group", "d", List.of("subnet-1"), Map.of());

        service.createCacheCluster(new ElastiCacheService.CreateCacheClusterRequest(
                "sng-cluster", "redis", null, null, 1, null, AuthMode.NO_AUTH, null, null,
                "used-group", null, null, null, null, null, null, null, null,
                "us-east-1", Map.of()));

        AwsException ex = assertThrows(AwsException.class, () -> service.deleteCacheSubnetGroup("used-group"));
        assertEquals("CacheSubnetGroupInUse", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void deleteCacheSubnetGroupInUseByReplicationGroupThrows() {
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-1");
        subnet.setVpcId("vpc-1");
        subnet.setAvailabilityZone("us-east-1a");
        when(ec2Service.describeSubnets(anyString(), any(), any())).thenReturn(List.of(subnet));
        service.createCacheSubnetGroup("rg-used-group", "d", List.of("subnet-1"), Map.of());

        service.createReplicationGroup(new ElastiCacheService.CreateReplicationGroupRequest(
                "rg-cluster", "desc", AuthMode.NO_AUTH, null, "us-east-1", null, null, null,
                null, "rg-used-group", null, null, null, null, null, null, null,
                ReplicationGroupSettings.defaults(), Map.of(), null, null));

        AwsException ex = assertThrows(AwsException.class, () -> service.deleteCacheSubnetGroup("rg-used-group"));
        assertEquals("CacheSubnetGroupInUse", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void deleteCacheSubnetGroupNotInUseSucceeds() {
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-1");
        subnet.setVpcId("vpc-1");
        subnet.setAvailabilityZone("us-east-1a");
        when(ec2Service.describeSubnets(anyString(), any(), any())).thenReturn(List.of(subnet));
        service.createCacheSubnetGroup("free-group", "d", List.of("subnet-1"), Map.of());

        service.deleteCacheSubnetGroup("free-group");

        assertThrows(AwsException.class, () -> service.describeCacheSubnetGroups("free-group"));
    }

    @Test
    void aCacheClusterCreatedWithoutDockerStillReachesAvailable() {
        when(containerManager.tryStart(anyString(), anyString(), any())).thenReturn(null);

        CacheCluster cluster = service.createCacheCluster(cacheClusterRequest("no-docker", "redis", 1));

        assertEquals(CacheClusterStatus.AVAILABLE, cluster.getCacheClusterStatus());
        verify(proxyManager, never()).startProxy(eq("no-docker"), any(), anyInt(), anyString(), anyInt(), any());

        // delete must not reach for a container that was never created
        service.deleteCacheCluster("no-docker");
        verify(containerManager, never()).stop(any());
        verify(containerManager).stopByGroupId("no-docker");
    }

    @Test
    void createIamUserRejectsInvalidUserIdFormat() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.createUser("1-invalid-id", "1-invalid-id", AuthMode.IAM, List.of(), "on ~* +@all", "redis"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createIamUserRejectsMismatchedUserIdAndUserName() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.createUser("iam-user-1", "iam-user-2", AuthMode.IAM, List.of(), "on ~* +@all", "redis"));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("UserId must be equal to UserName when AuthenticationMode Type is IAM."));
    }

    @Test
    void createIamUserRejectsDefaultUserName() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.createUser("default", "default", AuthMode.IAM, List.of(), "on ~* +@all", "redis"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("The default user cannot be configured to use IAM authentication."));
    }

    @Test
    void modifyUserSwitchingToIamRejectsMismatchedUserIdAndUserName() {
        service.createUser("mismatch-id", "mismatch-name", AuthMode.PASSWORD, List.of("pass"), "on ~* +@all", "redis");
        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyUser("mismatch-id", AuthMode.IAM, List.of(), null, null, null));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("UserId must be equal to UserName when AuthenticationMode Type is IAM."));
    }

    @Test
    void modifyUserSwitchingToIamRejectsDefaultUserName() {
        service.createUser("custom-default", "default", AuthMode.PASSWORD, List.of("pass"), "on ~* +@all", "redis");
        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyUser("custom-default", AuthMode.IAM, List.of(), null, null, null));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("The default user cannot be configured to use IAM authentication."));
    }

    @Test
    void modifyUserSwitchingToIamRejectsInvalidUserIdFormat() {
        service.createUser("1-bad-id", "1-bad-id", AuthMode.PASSWORD, List.of("pass"), "on ~* +@all", "redis");
        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyUser("1-bad-id", AuthMode.IAM, List.of(), null, null, null));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void createReplicationGroupWithIamRequiresTransitEncryption() {
        AwsException ex = assertThrows(AwsException.class, () ->
                service.createReplicationGroup("grp-iam-no-tls", "test", AuthMode.IAM, null, "us-east-1"));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("Transit encryption must be enabled to use IAM authentication."));
    }

    @Test
    void createReplicationGroupWithIamRejectsRedisVersionBelow7() {
        ElastiCacheService.CreateReplicationGroupRequest req = new ElastiCacheService.CreateReplicationGroupRequest(
                "grp-redis-62", "test", AuthMode.IAM, null, "us-east-1", "redis", "6.2",
                null, null, null, null, null, null, null, null, null, null,
                ReplicationGroupSettings.defaults(), Map.of(), null, null);
        AwsException ex = assertThrows(AwsException.class, () -> service.createReplicationGroup(req));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("IAM authentication is only supported for Redis version 7.0 and above."));
    }

    @Test
    void createReplicationGroupWithIamRejectsValkeyVersionBelow72() {
        ElastiCacheService.CreateReplicationGroupRequest req = new ElastiCacheService.CreateReplicationGroupRequest(
                "grp-valkey-70", "test", AuthMode.IAM, null, "us-east-1", "valkey", "7.0",
                null, null, null, null, null, null, null, null, null, null,
                ReplicationGroupSettings.defaults(), Map.of(), null, null);
        AwsException ex = assertThrows(AwsException.class, () -> service.createReplicationGroup(req));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("IAM authentication is only supported for Valkey version 7.2 and above."));
    }

    @Test
    void modifyReplicationGroupAssociatingUserGroupWithIamUsersRequiresTransitEncryption() {
        service.createReplicationGroup("grp-no-transit", "test", AuthMode.NO_AUTH, null, "us-east-1");
        service.createUser("iam-member", "iam-member", AuthMode.IAM, List.of(), "on ~* +@all", "redis");
        service.createUserGroup("iam-ug-notls", "redis", List.of("default", "iam-member"), "us-east-1");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyReplicationGroup("grp-no-transit", List.of("iam-ug-notls"), null));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void modifyReplicationGroupAssociatingUserGroupWithIamUsersRejectsRedisVersionBelow7() {
        ElastiCacheService.CreateReplicationGroupRequest req = new ElastiCacheService.CreateReplicationGroupRequest(
                "grp-redis-62-enc", "test", AuthMode.PASSWORD, "some-token", "us-east-1", "redis", "6.2",
                null, null, null, null, null, null, null, null, null, null,
                ReplicationGroupSettings.defaults(), Map.of(), null, null);
        service.createReplicationGroup(req);

        service.createUser("iam-redis-user", "iam-redis-user", AuthMode.IAM, List.of(), "on ~* +@all", "redis");
        service.createUserGroup("iam-redis-ug", "redis", List.of("default", "iam-redis-user"), "us-east-1");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyReplicationGroup("grp-redis-62-enc", List.of("iam-redis-ug"), null));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void modifyReplicationGroupAssociatingUserGroupWithIamUsersRejectsValkeyVersionBelow72() {
        ElastiCacheService.CreateReplicationGroupRequest req = new ElastiCacheService.CreateReplicationGroupRequest(
                "grp-valkey-70-enc", "test", AuthMode.PASSWORD, "some-token", "us-east-1", "valkey", "7.0",
                null, null, null, null, null, null, null, null, null, null,
                ReplicationGroupSettings.defaults(), Map.of(), null, null);
        service.createReplicationGroup(req);

        service.createUser("iam-valkey-user", "iam-valkey-user", AuthMode.IAM, List.of(), "on ~* +@all", "valkey");
        service.createUserGroup("iam-valkey-ug", "valkey", List.of("iam-valkey-user"), "us-east-1");

        AwsException ex = assertThrows(AwsException.class, () ->
                service.modifyReplicationGroup("grp-valkey-70-enc", List.of("iam-valkey-ug"), null));
        assertEquals("InvalidParameterCombination", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    // ── Engine versions ──────────────────────────────────────────────────────

    @Test
    void describeCacheEngineVersions_honoursEachFilter() {
        List<ElastiCacheService.CacheEngineVersion> all = service.describeCacheEngineVersions(null, null, null, false);
        assertTrue(all.stream().map(ElastiCacheService.CacheEngineVersion::engine).toList()
                .containsAll(List.of("redis", "valkey", "memcached")));
        // every family it reports is one a parameter group can be created in
        all.stream().map(ElastiCacheService.CacheEngineVersion::family).distinct().forEach(family ->
                service.createCacheParameterGroup("pg-" + family.replace(".", "-"), family, "d", Map.of()));

        assertTrue(service.describeCacheEngineVersions("valkey", null, null, false).stream()
                .allMatch(v -> v.engine().equals("valkey")));
        assertEquals(List.of(new ElastiCacheService.CacheEngineVersion("redis", "7.1", "redis7")),
                service.describeCacheEngineVersions("Redis", "7.1", null, false));
        assertEquals(List.of("6.0", "6.2"), service.describeCacheEngineVersions(null, null, "redis6.x", false)
                .stream().map(ElastiCacheService.CacheEngineVersion::engineVersion).toList());
        assertTrue(service.describeCacheEngineVersions("redis", "0.1", null, false).isEmpty());
        assertEquals(1, service.describeCacheEngineVersions("memcached", "1.6.17", null, false).size());
        // a named version picks the default of its family: 6.2 for redis6.x, so 6.0 answers nothing
        assertEquals(List.of("6.2"), service.describeCacheEngineVersions("redis", "6.2", null, true)
                .stream().map(ElastiCacheService.CacheEngineVersion::engineVersion).toList());
        assertTrue(service.describeCacheEngineVersions("redis", "6.0", null, true).isEmpty());
        assertEquals(List.of("7.1"), service.describeCacheEngineVersions("redis", "7.1", null, true)
                .stream().map(ElastiCacheService.CacheEngineVersion::engineVersion).toList());
        assertEquals(List.of("1.6.22"), service.describeCacheEngineVersions("memcached", null, null, true)
                .stream().map(ElastiCacheService.CacheEngineVersion::engineVersion).toList());
        // one version per engine, the one creates default to: valkey 8.1, not the newest 9.0
        assertEquals(List.of("1.6.22", "7.1", "8.1"), service.describeCacheEngineVersions(null, null, null, true)
                .stream().map(ElastiCacheService.CacheEngineVersion::engineVersion).toList());
        assertEquals(List.of("6.2"), service.describeCacheEngineVersions("redis", null, "redis6.x", true)
                .stream().map(ElastiCacheService.CacheEngineVersion::engineVersion).toList());
    }

    @Test
    void describeCacheEngineVersions_refusesAnUnknownEngine() {
        AwsException ex = assertThrows(AwsException.class,
                () -> service.describeCacheEngineVersions("not-an-engine", null, null, false));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals("Invalid engine name: not-an-engine", ex.getMessage());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void describeCacheEngineVersions_validatesMaxRecordsAndPagesWithMarker() {
        for (int bad : new int[] {19, 101}) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> service.describeCacheEngineVersions(null, null, null, false, bad, null));
            assertEquals("Invalid value for max records. Must be between 20 and 100", ex.getMessage());
        }
        assertThrows(AwsException.class,
                () -> service.describeCacheEngineVersions(null, null, null, false, null, "bogus"));
        List<ElastiCacheService.CacheEngineVersion> all = service.describeCacheEngineVersions(null, null, null, false);
        assertTrue(all.size() > 20, "catalogue spans more than one page at the minimum size");
        PaginatedResult<ElastiCacheService.CacheEngineVersion> first =
                service.describeCacheEngineVersions(null, null, null, false, 20, null);
        assertEquals(20, first.items().size());
        assertNotNull(first.nextToken());
        PaginatedResult<ElastiCacheService.CacheEngineVersion> second =
                service.describeCacheEngineVersions(null, null, null, false, 20, first.nextToken());
        assertNull(second.nextToken());
        List<ElastiCacheService.CacheEngineVersion> paged = new ArrayList<>(first.items());
        paged.addAll(second.items());
        assertEquals(all, paged, "pages concatenate to the catalogue, in plain string order of engine and version");
    }
}
