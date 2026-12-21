package io.floci.aws.services.docdb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.docdb.container.DocDbContainerHandle;
import io.floci.aws.services.docdb.container.DocDbContainerManager;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbClusterSettings;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.docdb.model.DocDbInstanceSettings;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.testing.Ec2ServiceFixtures.securityGroup;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocDbServiceTest {

    private DocDbService docDbService;
    private DocDbContainerManager containerManager;
    private RdsService rdsService;
    private Ec2Service ec2Service;
    private KmsService kmsService;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));

        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.DocDbServiceConfig docdbConfig = Mockito.mock(EmulatorConfig.DocDbServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.docdb()).thenReturn(docdbConfig);
        when(docdbConfig.mock()).thenReturn(true);

        containerManager = Mockito.mock(DocDbContainerManager.class);
        RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
        rdsService = Mockito.mock(RdsService.class);
        ec2Service = Mockito.mock(Ec2Service.class);
        when(ec2Service.resolveDefaultSecurityGroupId(anyString())).thenAnswer(inv -> Ec2Service.defaultSecurityGroupId(inv.getArgument(0), "000000000000"));
        kmsService = Mockito.mock(KmsService.class);
        when(kmsService.describeKey(any(), any())).thenThrow(new AwsException("NotFoundException", "Key not found", 404));
        when(rdsService.isManagedClusterParameterGroup(any())).thenAnswer(inv ->
                List.of("default.docdb3.6", "default.docdb4.0", "default.docdb5.0", "default.docdb8.0").contains(inv.<String>getArgument(0)));
        docDbService = new DocDbService(config, regionResolver, containerManager, storageFactory,
                rdsService, ec2Service, kmsService);
    }

    @Test
    void storedTagsReadLegacyKeysWithoutScanningOrMigrating() {
        String account = "000000000000";
        String arn = "arn:aws:rds:us-east-1:" + account + ":cluster:legacy";
        DocDbCluster cluster = new DocDbCluster();
        cluster.setDbClusterIdentifier("legacy");
        cluster.setDbClusterArn(arn);
        cluster.setTags(Map.of("Owner", "team-a"));
        InMemoryStorage<String, DocDbCluster> raw = new InMemoryStorage<>();
        raw.put("legacy", cluster);
        AccountAwareStorageBackend<DocDbCluster> scoped = Mockito.spy(new AccountAwareStorageBackend<>(raw, null, account));
        StorageFactory factory = Mockito.mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                "docdb-clusters.json".equals(inv.getArgument(1)) ? scoped : AccountAwareStorageBackend.inMemory(account));
        DocDbService service = new DocDbService(Mockito.mock(EmulatorConfig.class), new RegionResolver("us-east-1", account),
                containerManager, factory, rdsService, ec2Service, kmsService);
        assertEquals(Optional.of(Map.of("Owner", "team-a")), service.storedResourceTags(arn));
        assertEquals(Optional.empty(), service.storedResourceTags(arn.replace(":legacy", ":missing")));
        assertEquals(Optional.empty(), service.storedResourceTags(arn.replace(account, "111111111111")));
        assertEquals(Optional.empty(), service.storedResourceTags(arn.replace("us-east-1", "us-west-2")));
        assertEquals(Set.of("legacy"), raw.keys());
        verify(scoped, never()).scanAllAccountEntries(any());
        verify(scoped, never()).scanForAccount(anyString(), any());
    }

    @Test
    void createClusterInMockModeSkipsContainer() {
        DocDbCluster cluster = docDbService.createDbCluster(
                "mock-cluster", null, "admin", "secret", false);

        assertNotNull(cluster);
        assertEquals("mock-cluster", cluster.getDbClusterIdentifier());
        assertEquals("available", cluster.getStatus());
        assertEquals("localhost", cluster.getEndpoint());
        assertEquals(27017, cluster.getPort());
        assertTrue(cluster.getDbClusterArn().contains("mock-cluster"));

        verify(containerManager, never()).start(anyString(), anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void describeClusterInMockMode() {
        docDbService.createDbCluster("mock-cluster", null, "admin", "secret", false);

        DocDbCluster described = docDbService.getDbCluster("mock-cluster");
        assertEquals("mock-cluster", described.getDbClusterIdentifier());
        assertEquals("available", described.getStatus());
    }

    @Test
    void createInstanceInMockMode() {
        docDbService.createDbCluster("mock-cluster", null, "admin", "secret", false);

        DocDbInstance instance = docDbService.createDbInstance(
                "mock-instance", "mock-cluster", "db.r5.large", null, false);

        assertNotNull(instance);
        assertEquals("mock-instance", instance.getDbInstanceIdentifier());
        assertEquals("mock-cluster", instance.getDbClusterIdentifier());
        assertEquals("available", instance.getStatus());
        assertEquals("localhost", instance.getEndpoint());
        assertEquals(27017, instance.getPort());
    }

    @Test
    void listDbClustersMatchesByArnButNotForeignArn() {
        DocDbCluster cluster = docDbService.createDbCluster(
                "mock-cluster", null, "admin", "secret", false);

        String arn = cluster.getDbClusterArn();
        assertEquals(1, docDbService.listDbClusters(arn).size());
        assertTrue(docDbService.listDbClusters(arn.replace("000000000000", "999999999999")).isEmpty(),
                "cross-account ARN must not match");
        assertTrue(docDbService.listDbClusters(arn.replace("us-east-1", "eu-west-1")).isEmpty(),
                "cross-region ARN must not match");
    }

    @Test
    void listDbInstancesMatchesByArnButNotForeignArn() {
        docDbService.createDbCluster("mock-cluster", null, "admin", "secret", false);
        DocDbInstance instance = docDbService.createDbInstance(
                "mock-instance", "mock-cluster", "db.r5.large", null, false);

        String arn = instance.getDbInstanceArn();
        assertEquals(1, docDbService.listDbInstances(arn).size());
        assertTrue(docDbService.listDbInstances(arn.replace("000000000000", "999999999999")).isEmpty(),
                "cross-account ARN must not match");
        assertTrue(docDbService.listDbInstances(arn.replace("us-east-1", "eu-west-1")).isEmpty(),
                "cross-region ARN must not match");
    }

    @Test
    void deleteClusterInMockModeSkipsContainerStop() {
        docDbService.createDbCluster("mock-cluster", null, "admin", "secret", false);

        docDbService.deleteDbCluster("mock-cluster");

        assertTrue(docDbService.listDbClusters(null).isEmpty());
        verify(containerManager, never()).stop(any());
    }

    @Test
    void createWithoutDockerDaemonStillReachesAvailable() {
        // tryStart() returns null when no Docker daemon is reachable. The cluster record is
        // metadata, so the create still succeeds and the cluster reaches 'available' on the
        // first describe (what SDK/Terraform waiters poll).
        DocDbContainerManager noDaemonContainerManager = Mockito.mock(DocDbContainerManager.class);
        when(noDaemonContainerManager.tryStart(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(null);
        DocDbService noDaemonService = containerBackedService("memory", noDaemonContainerManager);

        DocDbCluster created = noDaemonService.createDbCluster(
                "no-docker-cluster", null, "admin", "secret", false);

        assertEquals("available", created.getStatus());
        assertEquals("localhost", created.getEndpoint());
        assertEquals(27017, created.getPort());

        assertEquals("no-docker-cluster",
                noDaemonService.getDbCluster("no-docker-cluster").getDbClusterIdentifier());

        // Delete must not reach for a container that was never created.
        noDaemonService.deleteDbCluster("no-docker-cluster");
        verify(noDaemonContainerManager, never()).stop(any());
    }

    @Test
    void aClusterKeepsItsDataInAVolumeOfItsOwnWhenStorageIsPersistent() {
        DocDbContainerManager manager = Mockito.mock(DocDbContainerManager.class);
        when(manager.tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> new DocDbContainerHandle("container-" + inv.getArgument(0),
                        inv.getArgument(0), "localhost", 27017));
        DocDbService service = containerBackedService("persistent", manager);

        String first = service.createDbCluster("first", null, "admin", "secret", false).getVolumeId();
        String second = service.createDbCluster("second", null, "admin", "secret", false).getVolumeId();

        assertNotNull(first);
        assertNotEquals(first, second);
        assertEquals(first, service.getDbCluster("first").getVolumeId());
        verify(manager).tryStart(eq("first"), anyString(), eq("admin"), eq("secret"), eq("us-east-1"), eq(first));

        service.deleteDbCluster("first");
        verify(manager).removeStorage(first);
        verify(manager, never()).discardStorage(any());
        String recreated = service.createDbCluster("first", null, "admin", "secret", false).getVolumeId();
        assertNotNull(recreated);
        assertNotEquals(first, recreated);
    }

    @Test
    void aFailedCreateDiscardsTheVolumeMadeForIt() {
        DocDbContainerManager manager = Mockito.mock(DocDbContainerManager.class);
        when(manager.tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new IllegalStateException("no such image: mongo:7.0"));
        DocDbService service = containerBackedService("persistent", manager);

        assertThrows(IllegalStateException.class,
                () -> service.createDbCluster("c", null, "admin", "secret", false));

        ArgumentCaptor<String> volume = ArgumentCaptor.forClass(String.class);
        verify(manager).tryStart(eq("c"), anyString(), anyString(), anyString(), anyString(), volume.capture());
        assertNotNull(volume.getValue());
        verify(manager).discardStorage(volume.getValue());
        assertThrows(AwsException.class, () -> service.getDbCluster("c"));
    }

    @Test
    void aClusterHasNoDataVolumeInMemoryMode() {
        DocDbContainerManager manager = Mockito.mock(DocDbContainerManager.class);
        when(manager.tryStart(anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> new DocDbContainerHandle("container-" + inv.getArgument(0),
                        inv.getArgument(0), "localhost", 27017));
        DocDbService service = containerBackedService("memory", manager);

        assertNull(service.createDbCluster("c", null, "admin", "secret", false).getVolumeId());
        verify(manager).tryStart(eq("c"), anyString(), eq("admin"), eq("secret"), eq("us-east-1"), isNull());
    }

    private DocDbService containerBackedService(String storageMode, DocDbContainerManager manager) {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.DocDbServiceConfig docdbConfig = Mockito.mock(EmulatorConfig.DocDbServiceConfig.class);
        EmulatorConfig.StorageConfig storageConfig = Mockito.mock(EmulatorConfig.StorageConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.docdb()).thenReturn(docdbConfig);
        when(docdbConfig.mock()).thenReturn(false);
        when(docdbConfig.defaultImage()).thenReturn("mongo:7.0");
        when(config.hostname()).thenReturn(Optional.of("localhost"));
        when(config.storage()).thenReturn(storageConfig);
        when(storageConfig.mode()).thenReturn(storageMode);
        return new DocDbService(config, new RegionResolver("us-east-1", "000000000000"), manager, storageFactory,
                rdsService, ec2Service, kmsService);
    }

    @Test
    void tagsAreAnsweredOnlyForAnArnInThisRegionAndAccount() {
        // The router reaches this service only for an ARN it already matched, so these checks
        // guard the service's own contract: storage is keyed by identifier alone, and answering
        // by name would hand this caller's cluster to an ARN naming somewhere else. The message
        // is the one a live account gives, which is the same for both cases.
        docDbService.createDbCluster("scoped-cluster", null, "admin", "secret", false);
        String arn = docDbService.getDbCluster("scoped-cluster").getDbClusterArn();
        docDbService.addTagsToResource(arn, Map.of("env", "test"));
        assertEquals(Map.of("env", "test"), docDbService.listTagsForResource(arn));

        for (String foreign : new String[]{
                "arn:aws:rds:eu-west-1:000000000000:cluster:scoped-cluster",
                "arn:aws:rds:us-east-1:111122223333:cluster:scoped-cluster"}) {
            AwsException rejected = assertThrows(AwsException.class,
                    () -> docDbService.listTagsForResource(foreign));
            assertEquals("InvalidParameterValue", rejected.getErrorCode());
            assertTrue(rejected.getMessage().contains("does not match an RDS resource in this region"));
        }

        AwsException notAnArn = assertThrows(AwsException.class,
                () -> docDbService.listTagsForResource("scoped-cluster"));
        assertTrue(notAnArn.getMessage().contains("Invalid resource name"));
    }

    @Test
    void aRecordStoredUnderABareIdentifierIsFoundAndMovedUnderItsRegionalKey() {
        // The upgrade path: records written before regions were part of the key sit under the
        // bare identifier. They belong to the default region — that is the region they were
        // created under — and are moved there on the first read, so the bare key is consulted
        // once rather than for ever.
        StorageBackend<String, DocDbCluster> clusterStore =
                AccountAwareStorageBackend.inMemory("000000000000");
        StorageBackend<String, DocDbInstance> instanceStore =
                AccountAwareStorageBackend.inMemory("000000000000");
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                "docdb-clusters.json".equals(inv.getArgument(1)) ? clusterStore : instanceStore);

        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.DocDbServiceConfig docdbConfig = Mockito.mock(EmulatorConfig.DocDbServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.docdb()).thenReturn(docdbConfig);
        when(docdbConfig.mock()).thenReturn(true);
        DocDbService service = new DocDbService(config,
                new RegionResolver("us-east-1", "000000000000"),
                Mockito.mock(DocDbContainerManager.class), storageFactory,
                Mockito.mock(RdsService.class), Mockito.mock(Ec2Service.class), Mockito.mock(KmsService.class));

        DocDbCluster legacy = new DocDbCluster();
        legacy.setDbClusterIdentifier("bare-key-cluster");
        legacy.setStatus("available");
        clusterStore.put("bare-key-cluster", legacy);

        assertEquals("available", service.getDbCluster("bare-key-cluster").getStatus());
        assertTrue(clusterStore.get("us-east-1::bare-key-cluster").isPresent(),
                "the record should have been moved under its regional key");
        assertTrue(clusterStore.get("bare-key-cluster").isEmpty(),
                "the bare key should not be left behind");

        // It is the default region's, and only that region's.
        assertTrue(service.hasCluster("bare-key-cluster", "us-east-1"));
        assertFalse(service.hasCluster("bare-key-cluster", "eu-west-1"));

        // And it lists there, once rather than twice.
        assertEquals(1, service.listDbClusters(null).size());
    }

    private static final String KEY_ARN = "arn:aws:kms:us-east-1:000000000000:key/k1";

    private void knownReferences() {
        // RDS stores the name in lower case, so a mixed-case request comes back as the lower-case group.
        DbSubnetGroup sng = new DbSubnetGroup();
        sng.setDbSubnetGroupName("sng");
        when(rdsService.getDbSubnetGroup(eq("SNG"), any())).thenReturn(sng);
        when(rdsService.getDbSubnetGroup(eq("nope"), any())).thenThrow(new AwsException("DBSubnetGroupNotFoundFault", "x", 404));
        when(rdsService.getDbSubnetGroup(eq("NOPE"), any())).thenThrow(new AwsException("DBSubnetGroupNotFoundFault", "x", 404));
        when(rdsService.getDbClusterParameterGroup(eq("pg"), any())).thenReturn(new DbClusterParameterGroup("pg", "docdb5.0", "d"));
        when(rdsService.getDbClusterParameterGroup(eq("nope"), any())).thenThrow(new AwsException("DBClusterParameterGroupNotFound", "x", 404));
        when(ec2Service.describeSecurityGroups(any(), eq(List.of("sg-1")), any(), any()))
                .thenReturn(List.of(securityGroup("sg-1", "app", "vpc-1")));
        when(ec2Service.describeSecurityGroups(any(), eq(List.of("sg-nope")), any(), any())).thenReturn(List.of());
        KmsKey key = new KmsKey();
        key.setKeyId("k1");
        key.setArn(KEY_ARN);
        key.setEnabled(true);
        key.setKeyState("Enabled");
        Mockito.doReturn(key).when(kmsService).describeKey("alias/docs", "us-east-1");
        Mockito.doReturn(key).when(kmsService).describeKey(KEY_ARN, "us-east-1");
    }

    @Test
    void createDbClusterStoresPlacementEncryptionBackupSettingsAndTags() {
        knownReferences();
        DocDbCluster created = docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                new DocDbClusterSettings("SNG", "pg", List.of("sg-1"), true, "alias/docs", 5,
                        "23:30-00:00", "Sun:03:00-Sun:04:00", true, null),
                Map.of("Name", "c1"));

        DocDbCluster stored = docDbService.getDbCluster("c1");
        assertEquals("sng", stored.getDbSubnetGroupName());
        assertEquals("pg", stored.getDbClusterParameterGroupName());
        assertEquals(List.of("sg-1"), stored.getVpcSecurityGroupIds());
        assertTrue(stored.isStorageEncrypted());
        assertEquals(KEY_ARN, stored.getKmsKeyId());
        assertEquals(5, stored.getBackupRetentionPeriod());
        assertEquals("23:30-00:00", stored.getPreferredBackupWindow());
        assertEquals("sun:03:00-sun:04:00", stored.getPreferredMaintenanceWindow());
        assertTrue(stored.isDeletionProtection());
        assertEquals(Map.of("Name", "c1"), stored.getTags());
        assertEquals(created.getDbClusterArn(), stored.getDbClusterArn());
    }

    @Test
    void createDbClusterWithoutSettingsTakesAwsDefaults() {
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false);
        DocDbCluster stored = docDbService.getDbCluster("c1");
        assertEquals("default", stored.getDbSubnetGroupName());
        assertEquals("default.docdb5.0", stored.getDbClusterParameterGroupName());
        assertEquals(List.of(Ec2Service.defaultSecurityGroupId("us-east-1", "000000000000")), stored.getVpcSecurityGroupIds());
        assertFalse(stored.isStorageEncrypted());
        assertNull(stored.getKmsKeyId());
        assertEquals(1, stored.getBackupRetentionPeriod());
        assertEquals("04:00-06:00", stored.getPreferredBackupWindow());
        assertEquals("mon:00:00-mon:03:00", stored.getPreferredMaintenanceWindow());
        assertFalse(stored.isDeletionProtection());
    }

    @Test
    void recordsPersistedBeforeSettingsWereStoredReadBackWithTheAwsDefaults() {
        StorageBackend<String, DocDbCluster> clusterStore = AccountAwareStorageBackend.inMemory("000000000000");
        StorageBackend<String, DocDbInstance> instanceStore = AccountAwareStorageBackend.inMemory("000000000000");
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(inv ->
                "docdb-clusters.json".equals(inv.getArgument(1)) ? clusterStore : instanceStore);
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.DocDbServiceConfig docdbConfig = Mockito.mock(EmulatorConfig.DocDbServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.docdb()).thenReturn(docdbConfig);
        when(docdbConfig.mock()).thenReturn(true);
        DocDbService service = new DocDbService(config, new RegionResolver("us-east-1", "000000000000"),
                containerManager, storageFactory, rdsService, ec2Service, kmsService);

        DocDbCluster legacy = new DocDbCluster();
        legacy.setDbClusterIdentifier("old");
        legacy.setEngineVersion("4.0.0");
        legacy.setDbClusterArn("arn:aws:rds:us-east-1:000000000000:cluster:old");
        clusterStore.put("us-east-1::old", legacy);
        DocDbInstance legacyInstance = new DocDbInstance();
        legacyInstance.setDbInstanceIdentifier("old-1");
        legacyInstance.setDbClusterIdentifier("old");
        legacyInstance.setDbInstanceArn("arn:aws:rds:us-east-1:000000000000:db:old-1");
        instanceStore.put("us-east-1::old-1", legacyInstance);

        for (DocDbCluster read : List.of(service.getDbCluster("old"),
                service.listDbClusters(null).iterator().next(),
                service.listDbClusters("arn:aws:rds:us-east-1:000000000000:cluster:old").iterator().next())) {
            assertEquals("default", read.getDbSubnetGroupName());
            assertEquals("default.docdb4.0", read.getDbClusterParameterGroupName());
            assertEquals(List.of(Ec2Service.defaultSecurityGroupId("us-east-1", "000000000000")), read.getVpcSecurityGroupIds());
            assertEquals(1, read.getBackupRetentionPeriod());
            assertEquals("04:00-06:00", read.getPreferredBackupWindow());
            assertEquals("mon:00:00-mon:03:00", read.getPreferredMaintenanceWindow());
            assertFalse(read.isStorageEncrypted());
            assertFalse(read.isDeletionProtection());
            assertEquals(List.of("us-east-1a", "us-east-1b", "us-east-1c"), read.getAvailabilityZones());
        }
        assertEquals("default", clusterStore.get("us-east-1::old").orElseThrow().getDbSubnetGroupName());

        DocDbInstance readInstance = service.getDbInstance("old-1");
        assertEquals("mon:00:00-mon:03:00", readInstance.getPreferredMaintenanceWindow());
        assertEquals("us-east-1a", readInstance.getAvailabilityZone());
        assertTrue(readInstance.isAutoMinorVersionUpgrade());
        assertEquals(1, readInstance.getPromotionTier());
        assertEquals("mon:00:00-mon:03:00",
                instanceStore.get("us-east-1::old-1").orElseThrow().getPreferredMaintenanceWindow());
    }

    @Test
    void deleteDbClusterRefusesAProtectedClusterUntilProtectionIsTurnedOff() {
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                new DocDbClusterSettings(null, null, null, null, null, null, null, null, true, null), Map.of());
        AwsException e = assertThrows(AwsException.class, () -> docDbService.deleteDbCluster("c1"));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
        assertEquals("Cannot delete protected Cluster, please disable deletion protection and try again.", e.getMessage());
        assertEquals("available", docDbService.getDbCluster("c1").getStatus());

        docDbService.modifyDbCluster("c1", null, null,
                new DocDbClusterSettings(null, null, null, null, null, null, null, null, false, null));
        docDbService.deleteDbCluster("c1");
        assertThrows(AwsException.class, () -> docDbService.getDbCluster("c1"));
    }

    @Test
    void parameterGroupMustBelongToTheEngineVersionTheClusterWillRun() {
        knownReferences();
        when(rdsService.getDbClusterParameterGroup(eq("pg4"), any()))
                .thenReturn(new DbClusterParameterGroup("pg4", "docdb4.0", "d"));
        String expected = "The Parameter Group pg4 with DBParameterGroupFamily docdb4.0 cannot be used for this "
                + "instance. Please use a Parameter Group with DBParameterGroupFamily docdb5.0";

        AwsException e = refused(new DocDbClusterSettings(null, "pg4", null, null, null, null, null, null, null, null));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
        assertEquals(expected, e.getMessage());

        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false);
        e = assertThrows(AwsException.class, () -> docDbService.modifyDbCluster("c1", null, null,
                new DocDbClusterSettings(null, "pg4", null, null, null, null, null, null, null, null)));
        assertEquals(expected, e.getMessage());
        assertEquals("default.docdb5.0", docDbService.getDbCluster("c1").getDbClusterParameterGroupName());

        // judged against the version the cluster will have, not the one it has
        e = assertThrows(AwsException.class, () -> docDbService.modifyDbCluster("c1", "4.0.0", null,
                new DocDbClusterSettings(null, "pg", null, null, null, null, null, null, null, null)));
        assertEquals("The Parameter Group pg with DBParameterGroupFamily docdb5.0 cannot be used for this "
                + "instance. Please use a Parameter Group with DBParameterGroupFamily docdb4.0", e.getMessage());
        assertEquals("5.0.0", docDbService.getDbCluster("c1").getEngineVersion());

        docDbService.modifyDbCluster("c1", "4.0.0", null, new DocDbClusterSettings(null, "pg4", null, null, null, null, null, null, null, null));
        assertEquals("pg4", docDbService.getDbCluster("c1").getDbClusterParameterGroupName());

        // a custom group of the old family is not carried across an engine version change
        e = assertThrows(AwsException.class, () -> docDbService.modifyDbCluster("c1", "5.0.0", null));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
        assertEquals("The current DB cluster parameter group pg4 is custom. You must explicitly specify a new "
                + "DB cluster parameter group, either default or custom, for the engine version upgrade.", e.getMessage());
        assertEquals("4.0.0", docDbService.getDbCluster("c1").getEngineVersion());
        docDbService.modifyDbCluster("c1", "5.0.0", null, new DocDbClusterSettings(null, "pg", null, null, null, null, null, null, null, null));
        assertEquals("pg", docDbService.getDbCluster("c1").getDbClusterParameterGroupName());
        assertEquals("5.0.0", docDbService.getDbCluster("c1").getEngineVersion());

        // the group's stored family decides, whatever its name says
        when(rdsService.getDbClusterParameterGroup(eq("mine-docdb5.0"), any()))
                .thenReturn(new DbClusterParameterGroup("mine-docdb5.0", "docdb4.0", "d"));
        docDbService.createDbCluster("c3", "4.0.0", "u", "pw", false,
                new DocDbClusterSettings(null, "mine-docdb5.0", null, null, null, null, null, null, null, null), Map.of());
        e = assertThrows(AwsException.class, () -> docDbService.modifyDbCluster("c3", "5.0.0", null));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
        assertEquals("4.0.0", docDbService.getDbCluster("c3").getEngineVersion());

        // a custom group is not a default one because of its name
        when(rdsService.getDbClusterParameterGroup(eq("default.mine"), any()))
                .thenReturn(new DbClusterParameterGroup("default.mine", "docdb4.0", "d"));
        docDbService.createDbCluster("c4", "4.0.0", "u", "pw", false,
                new DocDbClusterSettings(null, "default.mine", null, null, null, null, null, null, null, null), Map.of());
        e = assertThrows(AwsException.class, () -> docDbService.modifyDbCluster("c4", "5.0.0", null));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
        assertEquals("default.mine", docDbService.getDbCluster("c4").getDbClusterParameterGroupName());

        // a cluster on a default group follows the engine version to the new family's default
        docDbService.createDbCluster("c2", "4.0.0", "u", "pw", false);
        docDbService.modifyDbCluster("c2", "5.0.0", null);
        assertEquals("default.docdb5.0", docDbService.getDbCluster("c2").getDbClusterParameterGroupName());
    }

    @Test
    void aWindowThatLeavesNoRoomForTheDerivedOneIsRefused() {
        AwsException e = refused(new DocDbClusterSettings(null, null, null, null, null, null, "00:00-23:45", null, null, null));
        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals("The specified backup window overlaps all available default maintenance windows. "
                + "Shrink the backup window or specify a non-overlapping maintenance window.", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, null, null, null, null, "23:00-22:59", null, null, null));
        assertEquals("The specified backup window overlaps all available default maintenance windows. "
                + "Shrink the backup window or specify a non-overlapping maintenance window.", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, null, null, null, null, null, "mon:00:00-mon:23:45", null, null));
        assertEquals("The specified maintenance window overlaps all available default backup windows. "
                + "Shrink the maintenance window or specify a non-overlapping backup window.", e.getMessage());

        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                new DocDbClusterSettings(null, null, null, null, null, null, "22:00-23:50", null, null, null), Map.of());
        DocDbCluster stored = docDbService.getDbCluster("c1");
        assertEquals("22:00-23:50", stored.getPreferredBackupWindow());
        assertFalse(BackupWindows.overlap(stored.getPreferredBackupWindow(), stored.getPreferredMaintenanceWindow()));
    }

    @Test
    void engineVersionsOutsideTheCatalogueAreRefusedBeforeAnythingChanges() {
        for (String version : List.of("9.9.9", "5", "abc", "5.0.2")) {
            AwsException e = assertThrows(AwsException.class, () -> docDbService.createDbCluster(
                    "c1", version, "u", "pw", false, DocDbClusterSettings.unchanged(), Map.of()));
            assertEquals("InvalidParameterCombination", e.getErrorCode());
            assertEquals("Cannot find version " + version + " for docdb", e.getMessage());
            assertThrows(AwsException.class, () -> docDbService.getDbCluster("c1"));
        }

        docDbService.createDbCluster("c1", "8.0.1", "u", "pw", false);
        assertEquals("default.docdb8.0", docDbService.getDbCluster("c1").getDbClusterParameterGroupName());
        docDbService.createDbCluster("c2", "5.0", "u", "pw", false);
        assertEquals("5.0", docDbService.getDbCluster("c2").getEngineVersion());
        assertEquals("default.docdb5.0", docDbService.getDbCluster("c2").getDbClusterParameterGroupName());
        docDbService.createDbCluster("c3", null, "u", "pw", false);
        assertEquals("5.0.0", docDbService.getDbCluster("c3").getEngineVersion());

        AwsException e = assertThrows(AwsException.class, () -> docDbService.modifyDbCluster("c1", "9.9.9", null));
        assertEquals("Cannot find version 9.9.9 for docdb", e.getMessage());
        assertEquals("8.0.1", docDbService.getDbCluster("c1").getEngineVersion());
        assertEquals("default.docdb8.0", docDbService.getDbCluster("c1").getDbClusterParameterGroupName());
    }

    private static DocDbClusterSettings zones(String subnetGroup, List<String> availabilityZones) {
        return new DocDbClusterSettings(subnetGroup, null, null, null, null, null, null, null, null,
                availabilityZones);
    }

    private static final List<String> REGION_ZONES = List.of("us-east-1a", "us-east-1b", "us-east-1c");

    private void subnetGroup(String name, List<String> subnetIds, Map<String, String> subnetZones) {
        when(rdsService.getDbSubnetGroup(eq(name), any()))
                .thenReturn(new DbSubnetGroup(name, "d", "vpc-1", subnetIds, subnetZones));
    }

    @Test
    void aClusterReportsTheRegionsZonesWhenItNamesNone() {
        DocDbCluster created = docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                DocDbClusterSettings.defaults(), Map.of());

        assertEquals(REGION_ZONES, created.getAvailabilityZones());
        assertEquals(REGION_ZONES, docDbService.getDbCluster("c1").getAvailabilityZones());
    }

    @Test
    void aClusterReportsTheRegionsZonesWhateverItNames() {
        DocDbCluster ordered = docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                zones(null, List.of("us-east-1c", "us-east-1a")), Map.of());
        DocDbCluster single = docDbService.createDbCluster("c2", "5.0.0", "u", "pw", false,
                zones(null, List.of("us-east-1b")), Map.of());
        DocDbCluster repeated = docDbService.createDbCluster("c3", "5.0.0", "u", "pw", false,
                zones(null, List.of("us-east-1a", "us-east-1a")), Map.of());

        assertEquals(REGION_ZONES, ordered.getAvailabilityZones());
        assertEquals(REGION_ZONES, single.getAvailabilityZones());
        assertEquals(REGION_ZONES, repeated.getAvailabilityZones());
    }

    @Test
    void aClusterInASubnetGroupOfFewerZonesStillReportsTheRegions() {
        subnetGroup("sng", List.of("subnet-2", "subnet-1"),
                Map.of("subnet-1", "us-east-1a", "subnet-2", "us-east-1b"));

        DocDbCluster unnamed = docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                zones("sng", null), Map.of());
        DocDbCluster named = docDbService.createDbCluster("c2", "5.0.0", "u", "pw", false,
                zones("sng", List.of("us-east-1b")), Map.of());

        assertEquals(REGION_ZONES, unnamed.getAvailabilityZones());
        assertEquals(REGION_ZONES, named.getAvailabilityZones());
    }

    @Test
    void aZoneOutsideTheRegionIsRefusedNamingOnlyTheUnavailableZones() {
        AwsException e = refused(zones(null, List.of("us-east-1a", "us-east-1z", "us-east-1z")));

        assertEquals("InvalidVPCNetworkStateFault", e.getErrorCode());
        assertEquals("Availability zone '[us-east-1z]' is unavailable in this region, please choose another "
                + "zone set.", e.getMessage());
        assertEquals(400, e.getHttpStatus());
        assertThrows(AwsException.class, () -> docDbService.getDbCluster("c1"));
    }

    @Test
    void severalUnavailableZonesAreListedInTheOrderALiveAccountListsThem() {
        for (List<String> requested : List.of(List.of("eu-west-1y", "eu-west-1z"),
                List.of("eu-west-1z", "eu-west-1y"))) {
            AwsException e = refused(zones(null, requested));

            assertEquals("Availability zones '[eu-west-1z, eu-west-1y]' are unavailable in this region, please "
                    + "choose another zone set.", e.getMessage(), requested.toString());
        }
    }

    @Test
    void aZoneOutsideTheSubnetGroupIsRefused() {
        subnetGroup("sng", List.of("subnet-2", "subnet-1"),
                Map.of("subnet-1", "us-east-1a", "subnet-2", "us-east-1b"));

        AwsException e = refused(zones("sng", List.of("us-east-1a", "us-east-1c")));

        assertEquals("InvalidVPCNetworkStateFault", e.getErrorCode());
        assertEquals("Availability zone '[us-east-1c]' is unavailable in this region, please choose another "
                + "zone set.", e.getMessage());
        assertThrows(AwsException.class, () -> docDbService.getDbCluster("c1"));
    }

    @Test
    void modifyLeavesTheZonesAsCreated() {
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                zones(null, List.of("us-east-1b", "us-east-1c")), Map.of());

        docDbService.modifyDbCluster("c1", null, null, zones(null, List.of("us-east-1a")));

        assertEquals(REGION_ZONES, docDbService.getDbCluster("c1").getAvailabilityZones());
    }

    @Test
    void anInstanceIsInTheZoneItNamesOrElseTheFirstOfItsSubnetGroup() {
        subnetGroup("sng", List.of("subnet-2", "subnet-1"),
                Map.of("subnet-1", "us-east-1a", "subnet-2", "us-east-1b"));
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false, zones("sng", null), Map.of());
        docDbService.createDbCluster("c2", "5.0.0", "u", "pw", false, DocDbClusterSettings.defaults(), Map.of());

        DocDbInstance named = docDbService.createDbInstance("c1-1", "c1", null, null, false, "us-east-1a",
                DocDbInstanceSettings.defaults(), Map.of());
        DocDbInstance unnamed = docDbService.createDbInstance("c1-2", "c1", null, null, false, null,
                DocDbInstanceSettings.defaults(), Map.of());
        DocDbInstance defaultGroup = docDbService.createDbInstance("c2-1", "c2", null, null, false, null,
                DocDbInstanceSettings.defaults(), Map.of());

        assertEquals("us-east-1a", named.getAvailabilityZone());
        assertEquals("us-east-1b", unnamed.getAvailabilityZone());
        assertEquals("us-east-1a", defaultGroup.getAvailabilityZone());
        assertEquals("us-east-1a", docDbService.getDbInstance("c1-1").getAvailabilityZone());
    }

    @Test
    void theDefaultSubnetGroupIsReadFromTheDefaultVpcsSubnets() {
        subnetGroup("default", List.of("subnet-c", "subnet-b"),
                Map.of("subnet-b", "us-east-1b", "subnet-c", "us-east-1c"));
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false, DocDbClusterSettings.defaults(), Map.of());

        DocDbInstance unnamed = docDbService.createDbInstance("c1-1", "c1", null, null, false, null,
                DocDbInstanceSettings.defaults(), Map.of());
        AwsException instance = assertThrows(AwsException.class, () -> docDbService.createDbInstance(
                "c1-2", "c1", null, null, false, "us-east-1a", DocDbInstanceSettings.defaults(), Map.of()));
        AwsException cluster = assertThrows(AwsException.class, () -> docDbService.createDbCluster(
                "c2", "5.0.0", "u", "pw", false, zones(null, List.of("us-east-1a")), Map.of()));

        assertEquals("us-east-1c", unnamed.getAvailabilityZone());
        assertEquals(REGION_ZONES, docDbService.getDbCluster("c1").getAvailabilityZones());
        assertEquals("InvalidVPCNetworkStateFault", instance.getErrorCode());
        assertEquals("InvalidVPCNetworkStateFault", cluster.getErrorCode());
        assertEquals("Availability zone '[us-east-1a]' is unavailable in this region, please choose another "
                + "zone set.", cluster.getMessage());
    }

    @Test
    void anInstanceZoneTheClusterDoesNotHaveIsRefusedListingTheClustersZones() {
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false, DocDbClusterSettings.defaults(), Map.of());

        for (String zone : List.of("eu-west-1a", "us-east-1z")) {
            AwsException e = assertThrows(AwsException.class, () -> docDbService.createDbInstance(
                    "c1-1", "c1", null, null, false, zone, DocDbInstanceSettings.defaults(), Map.of()));
            assertEquals("InvalidParameterCombination", e.getErrorCode());
            assertEquals("The availability zone requested is not supported by the DB Cluster.  Available options: "
                    + "[us-east-1a, us-east-1b, us-east-1c]", e.getMessage());
        }
        assertFalse(docDbService.hasInstance("c1-1"));
    }

    @Test
    void anInstanceZoneOutsideTheSubnetGroupIsRefusedListingTheGroupsZones() {
        subnetGroup("sng", List.of("subnet-2", "subnet-1"),
                Map.of("subnet-1", "us-east-1a", "subnet-2", "us-east-1b"));
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false, zones("sng", null), Map.of());

        AwsException e = assertThrows(AwsException.class, () -> docDbService.createDbInstance(
                "c1-1", "c1", "db.t3.medium", null, false, "us-east-1c", DocDbInstanceSettings.defaults(), Map.of()));

        assertEquals("InvalidVPCNetworkStateFault", e.getErrorCode());
        assertEquals("You can't create a db.t3.medium database instance because there are no subnets with available "
                + "IP addresses in the specified Availability Zone us-east-1c. Create a new subnet in us-east-1c and "
                + "target that Availability Zone again, or retry the launch with no availability zone, or choose "
                + "from these Availability Zones: us-east-1b, us-east-1a.", e.getMessage());
        assertFalse(docDbService.hasInstance("c1-1"));
    }

    private AwsException refused(DocDbClusterSettings settings) {
        return assertThrows(AwsException.class, () -> docDbService.createDbCluster(
                "c1", "5.0.0", "u", "pw", false, settings, Map.of()));
    }

    @Test
    void createDbClusterRefusesWhatALiveAccountRefusesBeforeStartingAContainer() {
        knownReferences();
        AwsException e;
        e = refused(new DocDbClusterSettings(null, null, null, false, KEY_ARN, null, null, null, null, null));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
        assertEquals("You cannot specify KMS key for unencrypted clusters.", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, null, null, KEY_ARN, null, null, null, null, null));
        assertEquals("InvalidParameterCombination", e.getErrorCode());
        e = refused(new DocDbClusterSettings(null, null, null, true, "alias/nope", null, null, null, null, null));
        assertEquals("KMSKeyNotAccessibleFault", e.getErrorCode());
        assertEquals("The specified KMS key [alias/nope] does not exist, is not enabled or you do not have permissions to access it.", e.getMessage());
        e = refused(new DocDbClusterSettings("nope", null, null, null, null, null, null, null, null, null));
        assertEquals("DBSubnetGroupNotFoundFault", e.getErrorCode());
        assertEquals("DB subnet group 'nope' does not exist.", e.getMessage());
        e = refused(new DocDbClusterSettings("NOPE", null, null, null, null, null, null, null, null, null));
        assertEquals("DB subnet group 'nope' does not exist.", e.getMessage());
        e = refused(new DocDbClusterSettings(null, "nope", null, null, null, null, null, null, null, null));
        assertEquals("DBClusterParameterGroupNotFound", e.getErrorCode());
        assertEquals("DBClusterParameterGroup not found: nope", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, List.of("sg-nope"), null, null, null, null, null, null, null));
        assertEquals("InvalidParameterValue", e.getErrorCode());
        assertEquals("Invalid security group , groupId= sg-nope, groupName=.", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, null, null, null, 0, null, null, null, null));
        assertEquals("Invalid backup retention period: 0. Retention period must be between 1 and 354.", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, null, null, null, null, "25:00-26:00", null, null, null));
        assertEquals("Invalid backup window time '25:00' specified. Should be specified as a time hh24:mi (24H Clock UTC). Example: 03:15", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, null, null, null, null, "02:00-02:10", null, null, null));
        assertEquals("Backup window must be at least 30 minutes.", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, null, null, null, null, null, "xxx:00:00-xxx:01:00", null, null));
        assertEquals("Invalid maintenance window time 'xxx:00:00' specified. Should be specified as a time ddd:hh24:mi (24H Clock UTC). Example: Mon:00:15", e.getMessage());
        e = refused(new DocDbClusterSettings(null, null, null, null, null, null, "02:00-02:30", "tue:02:15-tue:02:45", null, null));
        assertEquals("The backup window and maintenance window must not overlap.", e.getMessage());
        assertThrows(AwsException.class, () -> docDbService.getDbCluster("c1"));
        verify(containerManager, never()).tryStart(any(), any(), any(), any(), any(), any());

        // a window given alone is paired with a default clear of it
        docDbService.createDbCluster("alone", "5.0.0", "u", "pw", false,
                new DocDbClusterSettings(null, null, null, null, null, null, "00:30-01:00", null, null, null), Map.of());
        assertEquals("mon:01:00-mon:01:30", docDbService.getDbCluster("alone").getPreferredMaintenanceWindow());
    }

    @Test
    void modifyDbClusterAppliesGivenSettingsChecksTheStoredWindowAndChangesNothingWhenRefused() {
        knownReferences();
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                new DocDbClusterSettings(null, null, null, true, KEY_ARN, 5, "01:00-01:30", "thu:10:00-thu:10:30", null, null),
                Map.of());

        docDbService.modifyDbCluster("c1", null, null,
                new DocDbClusterSettings(null, "pg", List.of("sg-1"), null, null, 7, "02:00-02:30", "wed:05:00-wed:06:00", true, null));
        DocDbCluster stored = docDbService.getDbCluster("c1");
        assertEquals(7, stored.getBackupRetentionPeriod());
        assertEquals("02:00-02:30", stored.getPreferredBackupWindow());
        assertEquals("wed:05:00-wed:06:00", stored.getPreferredMaintenanceWindow());
        assertEquals("pg", stored.getDbClusterParameterGroupName());
        assertEquals(List.of("sg-1"), stored.getVpcSecurityGroupIds());
        assertTrue(stored.isDeletionProtection());
        assertTrue(stored.isStorageEncrypted());
        assertEquals(KEY_ARN, stored.getKmsKeyId());

        AwsException overlap = assertThrows(AwsException.class, () -> docDbService.modifyDbCluster("c1", null, null,
                new DocDbClusterSettings(null, null, null, null, null, null, null, "mon:02:15-mon:02:45", null, null)));
        assertEquals("The backup window and maintenance window must not overlap.", overlap.getMessage());
        AwsException badPg = assertThrows(AwsException.class, () -> docDbService.modifyDbCluster("c1", null, null,
                new DocDbClusterSettings(null, "nope", null, null, null, 9, null, null, null, null)));
        assertEquals("DBClusterParameterGroupNotFound", badPg.getErrorCode());
        assertEquals(7, docDbService.getDbCluster("c1").getBackupRetentionPeriod());
        assertEquals("wed:05:00-wed:06:00", docDbService.getDbCluster("c1").getPreferredMaintenanceWindow());
    }

    @Test
    void createDbInstanceStoresSettingsAndTagsAndTakesTheClustersMaintenanceWindow() {
        knownReferences();
        docDbService.createDbCluster("c1", "5.0.0", "u", "pw", false,
                new DocDbClusterSettings(null, null, null, null, null, null, null, "thu:10:00-thu:10:30", null, null), Map.of());
        docDbService.createDbInstance("i1", "c1", "db.t3.medium", null, false,
                new DocDbInstanceSettings(false, "mon:05:00-mon:06:00", true, 2), Map.of("Name", "i1"));
        docDbService.createDbInstance("i2", "c1", "db.t3.medium", null, false);

        DocDbInstance i1 = docDbService.getDbInstance("i1");
        assertFalse(i1.isAutoMinorVersionUpgrade());
        assertEquals("mon:05:00-mon:06:00", i1.getPreferredMaintenanceWindow());
        assertTrue(i1.isCopyTagsToSnapshot());
        assertEquals(2, i1.getPromotionTier());
        assertEquals(Map.of("Name", "i1"), i1.getTags());
        DocDbInstance i2 = docDbService.getDbInstance("i2");
        assertTrue(i2.isAutoMinorVersionUpgrade());
        assertEquals("thu:10:00-thu:10:30", i2.getPreferredMaintenanceWindow());
        assertFalse(i2.isCopyTagsToSnapshot());
        assertEquals(1, i2.getPromotionTier());

        docDbService.modifyDbInstance("i2", null, null, new DocDbInstanceSettings(false, null, true, null));
        assertFalse(docDbService.getDbInstance("i2").isAutoMinorVersionUpgrade());
        assertTrue(docDbService.getDbInstance("i2").isCopyTagsToSnapshot());
        assertEquals("thu:10:00-thu:10:30", docDbService.getDbInstance("i2").getPreferredMaintenanceWindow());
    }
}
