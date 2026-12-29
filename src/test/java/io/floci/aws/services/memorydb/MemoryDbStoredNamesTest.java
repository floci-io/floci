package io.floci.aws.services.memorydb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import io.floci.aws.services.memorydb.container.MemoryDbContainerManager;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.AuthMode;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.ClusterStatus;
import io.floci.aws.services.memorydb.model.User;
import io.floci.aws.services.memorydb.proxy.MemoryDbProxyManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Clusters, users and ACLs under the keys an older Floci gave them, their names alone, and under today's. */
class MemoryDbStoredNamesTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final String NAME = "orders";

    private final InMemoryStorage<String, Cluster> clusters = new InMemoryStorage<>();
    private final InMemoryStorage<String, User> users = new InMemoryStorage<>();
    private final InMemoryStorage<String, Acl> acls = new InMemoryStorage<>();
    private MemoryDbService service;

    enum Kind {
        CLUSTER("cluster", "Cluster", " is not present"),
        USER("user", "User", " is either not present or not available"),
        ACL("acl", "ACL", " is either not present or not available.");

        private final String type;
        private final String word;
        private final String noTags;

        Kind(String type, String word, String noTags) {
            this.type = type;
            this.word = word;
            this.noTags = noTags;
        }

        private String arn(String region, String account, String name) {
            return "arn:aws:memorydb:" + region + ":" + account + ":" + type + "/" + name;
        }
    }

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.MemoryDbServiceConfig memoryDb = mock(EmulatorConfig.MemoryDbServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.memorydb()).thenReturn(memoryDb);
        when(memoryDb.mock()).thenReturn(true);
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        StorageFactory storage = new InMemoryStorageFactory(ACCOUNT)
                .withStore("memorydb-clusters.json", new AccountAwareStorageBackend<>(clusters, null, ACCOUNT))
                .withStore("memorydb-users.json", new AccountAwareStorageBackend<>(users, null, ACCOUNT))
                .withStore("memorydb-acls.json", new AccountAwareStorageBackend<>(acls, null, ACCOUNT));
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        service = new MemoryDbService(mock(MemoryDbContainerManager.class), mock(MemoryDbProxyManager.class),
                mock(SigV4Validator.class), storage, config, regions,
                new MemoryDbGroupService(storage, regions, mock(Ec2Service.class)));
    }

    @ParameterizedTest
    @EnumSource
    void aResourceIsFoundOnlyUnderTheNameRegionAndAccountItWasStoredFor(Kind kind) {
        String elsewhere = ACCOUNT + "/" + OTHER_REGION + ":" + NAME;
        String theirs = OTHER_ACCOUNT + "/" + OTHER_REGION + ":" + NAME;
        String theirOld = OTHER_ACCOUNT + "/" + NAME;
        store(kind, elsewhere, NAME, ACCOUNT, OTHER_REGION, kind.arn(OTHER_REGION, ACCOUNT, NAME));
        store(kind, theirs, NAME, OTHER_ACCOUNT, OTHER_REGION, kind.arn(OTHER_REGION, OTHER_ACCOUNT, NAME));
        store(kind, theirOld, NAME, null, null, kind.arn(REGION, OTHER_ACCOUNT, NAME));

        for (String name : List.of(NAME, OTHER_REGION + ":" + NAME, elsewhere, theirs, theirOld)) {
            assertNotFound(kind, () -> describe(kind, name, REGION));
            assertNotFound(kind, () -> delete(kind, name));
            String arn = kind.arn(REGION, ACCOUNT, name);
            for (Executable call : List.<Executable>of(() -> service.tagResource(arn, Map.of("team", "red")),
                    () -> service.listTags(arn))) {
                if (name.contains("/")) {
                    assertRefused("InvalidARNFault", "Input ARN string does not have 7 components.", call);
                } else {
                    assertRefused(kind.word + "NotFoundFault", name + kind.noTags, call);
                }
            }
            assertEquals(Map.of(), service.storedTags(arn));
        }
        assertEquals(List.of(), listed(kind, REGION));

        assertEquals(Set.of(elsewhere, theirs, theirOld), keys(kind));
        assertEquals("before", detail(kind, elsewhere));
        assertEquals("before", detail(kind, theirs));
        assertEquals("before", detail(kind, theirOld));
    }

    @Test
    void aClusterOrAnAclUsesOnlyWhatItsOwnRegionHas() {
        String name = OTHER_REGION + ":" + NAME;
        for (Kind kind : List.of(Kind.USER, Kind.ACL)) {
            store(kind, ACCOUNT + "/" + name, NAME, ACCOUNT, OTHER_REGION, kind.arn(OTHER_REGION, ACCOUNT, NAME));
        }
        Cluster cluster = new Cluster();
        cluster.setName("new");
        cluster.setAclName(name);
        Acl acl = new Acl();
        acl.setName("new");
        acl.setUserNames(List.of("default", name));

        assertRefused("ACLNotFoundFault", "ACL " + name + " not found.", () -> service.createCluster(cluster, REGION));
        assertRefused("UserNotFoundFault", "User " + name + " not found.", () -> service.createAcl(acl, REGION));

        assertEquals(Set.of(ACCOUNT + "/" + name), acls.keys());
        assertEquals(Set.of(ACCOUNT + "/" + name), users.keys());
        assertEquals(Set.of(), clusters.keys());
    }

    @ParameterizedTest
    @EnumSource
    void anOldEntryIsReadTaggedAndDeletedUnderItsName(Kind kind) {
        for (String arn : new String[] {null, kind.arn(REGION, ACCOUNT, NAME)}) {
            for (String key : List.of(NAME, ACCOUNT + "/" + NAME)) {
                for (Executable call : List.<Executable>of(
                        () -> assertEquals(List.of(NAME), listed(kind, REGION)),
                        () -> assertEquals("before", describe(kind, NAME, REGION)),
                        () -> service.tagResource(kind.arn(REGION, ACCOUNT, NAME), Map.of("team", "blue")))) {
                    store(kind, key, NAME, null, null, arn);

                    assertTaken(kind, () -> create(kind, NAME));
                    assertEquals(Set.of(key), keys(kind));
                    assertDoesNotThrow(call);

                    assertEquals(Set.of(ACCOUNT + "/" + REGION + ":" + NAME), keys(kind));
                    delete(kind, NAME);
                    assertEquals(Set.of(), keys(kind));
                }
            }
        }
    }

    @Test
    void anOldClusterIsUpdatedUnderItsNameOnly() {
        String elsewhere = OTHER_REGION + ":" + NAME;
        store(Kind.CLUSTER, ACCOUNT + "/" + elsewhere, NAME, ACCOUNT, OTHER_REGION,
                Kind.CLUSTER.arn(OTHER_REGION, ACCOUNT, NAME));
        store(Kind.CLUSTER, NAME, NAME, null, null, null);

        assertNotFound(Kind.CLUSTER, () -> service.updateCluster(elsewhere, "after", null, REGION));
        service.updateCluster(NAME, "after", null, REGION);

        assertEquals("before", detail(Kind.CLUSTER, ACCOUNT + "/" + elsewhere));
        assertEquals("after", detail(Kind.CLUSTER, ACCOUNT + "/" + REGION + ":" + NAME));
    }

    @ParameterizedTest
    @EnumSource
    void anOldEntryOfAnotherRegionIsFoundThere(Kind kind) {
        store(kind, ACCOUNT + "/" + NAME, NAME, null, null, kind.arn(OTHER_REGION, ACCOUNT, NAME));

        assertEquals(List.of(), listed(kind, REGION));
        assertNotFound(kind, () -> describe(kind, NAME, REGION));
        assertNotFound(kind, () -> delete(kind, NAME));
        assertEquals(Set.of(ACCOUNT + "/" + NAME), keys(kind));

        assertEquals("before", describe(kind, NAME, OTHER_REGION));
        assertEquals(List.of(NAME), listed(kind, OTHER_REGION));
        assertEquals(Set.of(ACCOUNT + "/" + OTHER_REGION + ":" + NAME), keys(kind));
    }

    @ParameterizedTest
    @EnumSource
    void aNewResourceDoesNotReplaceAnOldOneStoredUnderItsKey(Kind kind) {
        String old = REGION + ":" + NAME;
        store(kind, ACCOUNT + "/" + old, old, null, null, kind.arn(REGION, ACCOUNT, old));

        assertTaken(kind, () -> create(kind, NAME));
        assertNotFound(kind, () -> describe(kind, NAME, REGION));
        assertNotFound(kind, () -> delete(kind, NAME));

        assertEquals("before", describe(kind, old, REGION));
        assertEquals(Set.of(ACCOUNT + "/" + REGION + ":" + old), keys(kind));
    }

    private void store(Kind kind, String key, String name, String account, String region, String arn) {
        switch (kind) {
            case CLUSTER -> {
                Cluster cluster = new Cluster();
                cluster.setName(name);
                cluster.setAccountId(account);
                cluster.setRegion(region);
                cluster.setArn(arn);
                cluster.setStatus(ClusterStatus.AVAILABLE);
                cluster.setAclName("open-access");
                cluster.setEngine("valkey");
                cluster.setEngineVersion("7.3");
                cluster.setDescription("before");
                clusters.put(key, cluster);
            }
            case USER -> {
                User user = new User();
                user.setName(name);
                user.setAccountId(account);
                user.setRegion(region);
                user.setArn(arn);
                user.setAuthMode(AuthMode.IAM);
                user.setAccessString("before");
                users.put(key, user);
            }
            case ACL -> {
                Acl acl = new Acl();
                acl.setName(name);
                acl.setAccountId(account);
                acl.setRegion(region);
                acl.setArn(arn);
                acl.setUserNames(new ArrayList<>(List.of("before")));
                acls.put(key, acl);
            }
        }
    }

    private void create(Kind kind, String name) {
        switch (kind) {
            case CLUSTER -> {
                Cluster cluster = new Cluster();
                cluster.setName(name);
                cluster.setAclName("open-access");
                service.createCluster(cluster, REGION);
            }
            case USER -> {
                User user = new User();
                user.setName(name);
                user.setAuthMode(AuthMode.IAM);
                user.setAccessString("on ~* +@all");
                service.createUser(user, REGION);
            }
            case ACL -> {
                Acl acl = new Acl();
                acl.setName(name);
                acl.setUserNames(List.of());
                service.createAcl(acl, REGION);
            }
        }
    }

    /** What {@link #store} gave the resource to tell it by. */
    private String describe(Kind kind, String name, String region) {
        return switch (kind) {
            case CLUSTER -> service.describeClusters(name, region).iterator().next().getDescription();
            case USER -> service.describeUsers(name, region).iterator().next().getAccessString();
            case ACL -> service.describeAcls(name, region).iterator().next().getUserNames().getFirst();
        };
    }

    private String detail(Kind kind, String key) {
        return switch (kind) {
            case CLUSTER -> clusters.get(key).orElseThrow().getDescription();
            case USER -> users.get(key).orElseThrow().getAccessString();
            case ACL -> acls.get(key).orElseThrow().getUserNames().getFirst();
        };
    }

    /** The names listed in the Region, without the built-in ones. */
    private List<String> listed(Kind kind, String region) {
        return switch (kind) {
            case CLUSTER -> service.describeClusters(null, region).stream().map(Cluster::getName).toList();
            case USER -> service.describeUsers(null, region).stream().map(User::getName)
                    .filter(name -> !"default".equals(name)).toList();
            case ACL -> service.describeAcls(null, region).stream().map(Acl::getName)
                    .filter(name -> !"open-access".equals(name)).toList();
        };
    }

    private void delete(Kind kind, String name) {
        switch (kind) {
            case CLUSTER -> service.deleteCluster(name, REGION);
            case USER -> service.deleteUser(name, REGION);
            case ACL -> service.deleteAcl(name, REGION);
        }
    }

    private Set<String> keys(Kind kind) {
        return switch (kind) {
            case CLUSTER -> clusters.keys();
            case USER -> users.keys();
            case ACL -> acls.keys();
        };
    }

    private static void assertNotFound(Kind kind, Executable call) {
        assertRefused(kind.word + "NotFoundFault", kind.word + " not found.", call);
    }

    private static void assertTaken(Kind kind, Executable call) {
        assertRefused(kind.word + "AlreadyExistsFault", kind.word + " with specified name already exists.", call);
    }
}
