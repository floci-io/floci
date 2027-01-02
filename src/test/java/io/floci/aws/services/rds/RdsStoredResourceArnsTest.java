package io.floci.aws.services.rds;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.docdb.DocDbQueryHandler;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbClusterSnapshot;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.neptune.NeptuneQueryHandler;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.rds.model.BlueGreenDeployment;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceAutomatedBackup;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.services.rds.model.ExportTask;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The records RDS and DocumentDB hold are read as their Describe operations report them, by the layout the
 * request-resources table gives each client's response, and with what AWS's emulator of RDS stores of one beyond that.
 */
class RdsStoredResourceArnsTest {

    private RdsService rds;
    private DocDbService docdb;
    private RdsExportTaskService exports;
    private RdsStoredResourceArns lookup;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        rds = mock(RdsService.class);
        docdb = mock(DocDbService.class);
        exports = mock(RdsExportTaskService.class);
        when(rds.effectivePerformanceInsights(any())).thenAnswer(
                invocation -> RdsService.PerformanceInsightsSettings.forInstance(invocation.getArgument(0)));
        when(rds.instanceCertificate(any())).thenReturn(
                new RdsService.InstanceCertificate("rds-ca-rsa2048-g1", Instant.parse("2061-05-25T23:34:57Z")));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.rds()).thenReturn(mock(EmulatorConfig.RdsServiceConfig.class));
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAvailabilityZone()).thenReturn("us-east-1a");
        DocDbQueryHandler documents = new DocDbQueryHandler(docdb, config);
        RdsQueryHandler relational = new RdsQueryHandler(rds, exports, mock(RdsIntegrationService.class), config,
                new RegionResolver("us-east-1", "000000000000"), documents, mock(NeptuneQueryHandler.class));
        Instance<RdsQueryHandler> handler = mock(Instance.class);
        when(handler.get()).thenReturn(relational);
        Instance<DocDbQueryHandler> documentHandler = mock(Instance.class);
        when(documentHandler.get()).thenReturn(documents);
        lookup = new RdsStoredResourceArns(rds, docdb, handler, documentHandler);
    }

    @Test
    void anUntaggedOwnerDoesNotBorrowTagsFromALegacyArnCollision() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:shared";
        when(rds.storedTags(arn)).thenReturn(Map.of("Owner", "rds"));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.of(Map.of()));
        assertEquals(Map.of(), lookup.storedTags(arn));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of("Owner", "rds"), lookup.storedTags(arn));
    }

    /**
     * A DocumentDB instance, of the same ARN namespace, is recorded as DocumentDB's DescribeDBInstances reports it,
     * read as DocumentDB's botocore DBInstance, which holds no Multi-AZ setting and no Provisioned IOPS.
     */
    @Test
    void aDocumentDbInstanceIsRecordedAsDocumentDbDescribesIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:shared";
        DocDbInstance instance = new DocDbInstance();
        instance.setDbInstanceArn(arn);
        instance.setDbInstanceClass("db.r5.large");
        instance.setDbClusterIdentifier("documents");
        DocDbCluster cluster = new DocDbCluster();
        cluster.setStorageEncrypted(true);
        when(docdb.getDbCluster("documents")).thenReturn(cluster);
        when(docdb.storedInstance(arn)).thenReturn(Optional.of(instance));
        List<String> members = List.of("DBInstanceClass", "Engine", "MultiAZ", "StorageEncrypted", "Iops");
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("docdb"),
                "StorageEncrypted", List.of("true")), lookup.recordedValues(arn, members));
        when(docdb.storedInstance(arn)).thenReturn(Optional.empty());
        when(rds.storedInstance(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
        assertFalse(lookup.held(arn));
    }

    /**
     * A DocumentDB cluster or cluster snapshot is held as DocumentDB describes it: its engine and its encryption, and
     * no storage size, Provisioned IOPS or class, which DocumentDB's DBCluster and DBClusterSnapshot do not have.
     */
    @Test
    void aDocumentDbClusterOrClusterSnapshotIsHeldWithNoStorageOfItsOwn() {
        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:documents";
        String snapshot = "arn:aws:rds:us-east-1:000000000000:cluster-snapshot:documents-nightly";
        DocDbCluster held = new DocDbCluster();
        held.setDbClusterArn(cluster);
        held.setStorageEncrypted(true);
        when(docdb.storedCluster(cluster)).thenReturn(Optional.of(held));
        when(docdb.storedClusterSnapshot(snapshot)).thenReturn(Optional.of(new DocDbClusterSnapshot()));
        List<String> members = List.of("DBClusterInstanceClass", "AllocatedStorage", "Iops", "Engine",
                "StorageEncrypted");
        assertEquals(Map.of("Engine", List.of("docdb"), "StorageEncrypted", List.of("true")),
                lookup.recordedValues(cluster, members));
        assertEquals(Map.of("Engine", List.of("docdb"), "StorageEncrypted", List.of("false")),
                lookup.recordedValues(snapshot, members));
        assertEquals(Map.of(), lookup.recordedValues(cluster, List.of("DBClusterInstanceClass", "AllocatedStorage")));
        assertTrue(lookup.held(cluster));
        assertTrue(lookup.held(snapshot));
        when(docdb.storedCluster(cluster)).thenReturn(Optional.empty());
        when(rds.storedCluster(cluster)).thenReturn(Optional.empty());
        assertFalse(lookup.held(cluster));
    }

    /** One ARN held by both DocumentDB and RDS is no record of either: a create naming the other's is refused. */
    @Test
    void anArnBothServicesHoldIsRefused() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:shared";
        when(docdb.storedCluster(arn)).thenReturn(Optional.of(new DocDbCluster()));
        when(rds.storedCluster(arn)).thenReturn(Optional.of(new DbCluster()));
        assertThrows(IllegalStateException.class, () -> lookup.heldRecord(arn));
    }

    /**
     * A DB snapshot is recorded as DescribeDBSnapshots reports it, its engine, storage and Provisioned IOPS, and with
     * the class and the database name of the instance it was taken from, which DescribeDBSnapshots does not report and
     * AWS's emulator's snapshot record holds ("`DBInstanceClass` of the instance the snapshot was taken from").
     */
    @Test
    void aSnapshotIsRecordedAsDescribeDbSnapshotsReportsItAndWithWhatItHoldsOfItsInstance() {
        String arn = "arn:aws:rds:us-east-1:000000000000:snapshot:nightly";
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotArn(arn);
        snapshot.setDbInstanceClass("db.t3.micro");
        snapshot.setEngine(DatabaseEngine.POSTGRES);
        snapshot.setDbName("orders");
        snapshot.setAllocatedStorage(20);
        when(rds.storedSnapshot(arn)).thenReturn(Optional.of(snapshot));
        List<String> members = List.of("DBInstanceClass", "Engine", "Iops", "DBName", "AllocatedStorage");
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.micro"), "Engine", List.of("postgres"),
                "DBName", List.of("orders"), "AllocatedStorage", List.of("20")), lookup.recordedValues(arn, members));
        snapshot.setStorageType("io1");
        snapshot.setIops(2000);
        assertEquals(List.of("2000"), lookup.recordedValues(arn, members).get("Iops"));
        when(rds.storedSnapshot(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A Multi-AZ DB cluster snapshot is recorded as DescribeDBClusterSnapshots reports it, its engine and storage, and
     * with the class of the cluster's instances, which AWS's emulator's record holds as the cluster's
     * DBClusterInstanceClass and a DB instance restored from it takes as its DBInstanceClass.
     */
    @Test
    void aMultiAzClusterSnapshotIsRecordedWithTheClassOfTheClustersInstances() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster-snapshot:multi-snap";
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterSnapshotArn(arn);
        snapshot.setDbClusterInstanceClass("db.m6gd.large");
        snapshot.setEngineIdentifier("postgres");
        snapshot.setAllocatedStorage(100);
        when(rds.storedClusterSnapshot(arn)).thenReturn(Optional.of(snapshot));
        when(docdb.storedClusterSnapshot(arn)).thenReturn(Optional.empty());
        List<String> members = List.of("DBInstanceClass", "DBClusterInstanceClass", "Engine", "AllocatedStorage");
        assertEquals(Map.of("DBInstanceClass", List.of("db.m6gd.large"), "DBClusterInstanceClass",
                List.of("db.m6gd.large"), "Engine", List.of("postgres"), "AllocatedStorage", List.of("100")),
                lookup.recordedValues(arn, members));
    }

    /**
     * A DB instance the table finds is the one RDS holds of the resource ID the request names, the one member the
     * table finds a DB instance by; another type is found by its names as before.
     */
    @Test
    void aDbInstanceTheTableFindsIsTheOneOfTheResourceIdTheRequestNames() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:source";
        when(rds.storedInstanceArnByResourceId("db-SOURCE", "us-east-1")).thenReturn(Optional.of(arn));
        List<String> member = List.of("SourceDbiResourceId");
        assertEquals(Optional.of(arn), lookup.findByMembers("db", member, List.of("db-SOURCE"), "us-east-1"));
        assertEquals(Optional.empty(), lookup.findByMembers("db", member, List.of("db-GONE"), "us-east-1"));
        assertEquals(Optional.empty(), lookup.findByMembers("db", member, List.of(), "us-east-1"));
        String proxy = "arn:aws:rds:us-east-1:000000000000:db-proxy:prx-1";
        when(rds.findStoredArn("proxy", List.of("shop"), "us-east-1")).thenReturn(Optional.of(proxy));
        assertEquals(Optional.of(proxy), lookup.findByMembers("proxy", List.of("DBProxyName"), List.of("shop"),
                "us-east-1"));
    }

    /**
     * A DB instance found by its resource ID records what RDS holds of that ID: the automated backup retained after its
     * deletion, as DescribeDBInstanceAutomatedBackups reports it and with the class of the instance it keeps, though a
     * live instance of its name holds the ARN the find answered with, and the live instance as DescribeDBInstances
     * reports it where it is live.
     */
    @Test
    void aDbInstanceFoundByItsResourceIdRecordsWhatTheOneHoldingThatIdHolds() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:source";
        String backupArn = "arn:aws:rds:us-east-1:000000000000:auto-backup:ab-retained";
        DbInstance retained = instance(arn, "db.t3.large", DatabaseEngine.POSTGRES);
        DbInstanceAutomatedBackup backup = new DbInstanceAutomatedBackup();
        backup.setDbInstanceAutomatedBackupsArn(backupArn);
        backup.setStatus("retained");
        backup.setInstance(retained);
        backup.setEarliestTime(Instant.parse("2026-12-01T00:00:00Z"));
        backup.setLatestTime(Instant.parse("2026-12-02T00:00:00Z"));
        DbInstance live = instance(arn, "db.t3.micro", DatabaseEngine.MYSQL);
        when(rds.storedRecordArnByResourceId("db-RETAINED", "us-east-1")).thenReturn(Optional.of(backupArn));
        when(rds.storedInstanceAutomatedBackup(backupArn)).thenReturn(Optional.of(backup));
        when(rds.storedBackupInstance(backupArn)).thenReturn(Optional.of(retained));
        when(rds.storedRecordArnByResourceId("db-LIVE", "us-east-1")).thenReturn(Optional.of(arn));
        when(rds.storedInstance(arn)).thenReturn(Optional.of(live));
        when(docdb.storedInstance(arn)).thenReturn(Optional.empty());
        List<String> member = List.of("SourceDbiResourceId");
        List<String> recorded = List.of("DBInstanceClass", "Engine");
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.large"), "Engine", List.of("postgres")),
                lookup.foundRecordedValues(arn, "db", member, List.of("db-RETAINED"), "us-east-1", recorded));
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.micro"), "Engine", List.of("mysql")),
                lookup.foundRecordedValues(arn, "db", member, List.of("db-LIVE"), "us-east-1", recorded));
        assertEquals(Map.of(), lookup.foundRecordedValues(arn, "db", member, List.of("db-GONE"), "us-east-1",
                recorded));
    }

    /**
     * A DB cluster is recorded as DescribeDBClusters reports it: the class of its instances, its storage, its
     * Provisioned IOPS, its engine, encryption and Multi-AZ setting, and the DB instances it holds, each member's
     * identifier; no instance class or database name, which botocore's DBCluster does not hold.
     */
    @Test
    void aClusterIsRecordedAsDescribeDbClustersReportsIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:multi";
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterArn(arn);
        cluster.setDbClusterIdentifier("multi");
        cluster.setDbClusterInstanceClass("db.m6gd.large");
        cluster.setAllocatedStorage(200);
        cluster.setIops(3000);
        cluster.setEngineIdentifier("aurora-postgresql");
        cluster.setStorageEncrypted(true);
        cluster.setDatabaseName("orders");
        cluster.setDbClusterMembers(List.of("writer", "reader"));
        when(rds.storedCluster(arn)).thenReturn(Optional.of(cluster));
        when(docdb.storedCluster(arn)).thenReturn(Optional.empty());
        Map<String, List<String>> recorded = lookup.recordedValues(arn, List.of("DBClusterInstanceClass",
                "AllocatedStorage", "Iops", "Engine", "StorageEncrypted", "DBInstanceClass", "DBName",
                "DBClusterMembers.DBInstanceIdentifier"));
        assertEquals(List.of("db.m6gd.large"), recorded.get("DBClusterInstanceClass"));
        assertEquals(List.of("200"), recorded.get("AllocatedStorage"));
        assertEquals(List.of("3000"), recorded.get("Iops"));
        assertEquals(List.of("aurora-postgresql"), recorded.get("Engine"));
        assertEquals(List.of("true"), recorded.get("StorageEncrypted"));
        assertEquals(List.of("writer", "reader"), recorded.get("DBClusterMembers.DBInstanceIdentifier"));
        assertFalse(recorded.containsKey("DBInstanceClass"));
        assertFalse(recorded.containsKey("DBName"));
    }

    /**
     * A blue/green deployment is recorded as the Source DescribeBlueGreenDeployments reports, the database a switchover
     * or a deletion of it acts on beside the deployment.
     */
    @Test
    void aBlueGreenDeploymentIsRecordedAsTheDatabaseItWasMadeFrom() {
        String arn = "arn:aws:rds:us-east-1:000000000000:deployment:bgd-1";
        BlueGreenDeployment deployment = new BlueGreenDeployment();
        deployment.setBlueGreenDeploymentArn(arn);
        deployment.setSource("arn:aws:rds:us-east-1:000000000000:db:blue");
        when(rds.storedBlueGreenDeployment(arn)).thenReturn(Optional.of(deployment));
        assertEquals(Map.of("Source", List.of("arn:aws:rds:us-east-1:000000000000:db:blue")),
                lookup.recordedValues(arn, List.of("Source")));
        when(rds.storedBlueGreenDeployment(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, List.of("Source")));
    }

    /**
     * An automated backup is recorded as DescribeDBInstanceAutomatedBackups reports it: the engine, storage and
     * Provisioned IOPS of the instance it was kept of; and with the class and the database name of that instance, as a
     * point-in-time restore from it reads the instance: the RDS user guide says a retained backup includes "your DB
     * instance properties like allocated storage and DB instance class", and the API reference's restore naming no
     * DBName answers with the one the backup holds. Neither where RDS holds no instance of it.
     */
    @Test
    void anAutomatedBackupIsRecordedAsDescribeDbInstanceAutomatedBackupsReportsIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:auto-backup:ab-source";
        DbInstance instance = instance("arn:aws:rds:us-east-1:000000000000:db:source", "db.r5.large",
                DatabaseEngine.MYSQL);
        instance.setStorageType("io1");
        instance.setIops(4000);
        instance.setDbName("ledger");
        DbInstanceAutomatedBackup backup = new DbInstanceAutomatedBackup();
        backup.setDbInstanceAutomatedBackupsArn(arn);
        backup.setStatus("retained");
        backup.setInstance(instance);
        backup.setEarliestTime(Instant.parse("2026-12-01T00:00:00Z"));
        backup.setLatestTime(Instant.parse("2026-12-02T00:00:00Z"));
        when(rds.storedInstanceAutomatedBackup(arn)).thenReturn(Optional.of(backup));
        List<String> members = List.of("DBInstanceClass", "Engine", "Iops", "DBName");
        assertEquals(Map.of("Engine", List.of("mysql"), "Iops", List.of("4000")), lookup.recordedValues(arn, members));
        when(rds.storedBackupInstance(arn)).thenReturn(Optional.of(instance));
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("mysql"), "Iops",
                List.of("4000"), "DBName", List.of("ledger")), lookup.recordedValues(arn, members));
        when(rds.storedInstanceAutomatedBackup(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * An export task's identifier names the snapshot or cluster the task exports, as DescribeExportTasks reports it in
     * the task's SourceArn; none for an identifier naming no task, which the handler refuses, or a member the table
     * resolves nothing through.
     */
    @Test
    void anExportTaskIdentifierNamesTheSourceItsTaskExports() {
        String source = "arn:aws:rds:us-east-1:000000000000:snapshot:nightly";
        ExportTask task = new ExportTask();
        task.setExportTaskIdentifier("nightly-export");
        task.setSourceArn(source);
        task.setSourceType("SNAPSHOT");
        when(exports.describeExportTasks(eq("nightly-export"), isNull(), isNull(), anyMap(), eq("us-east-1")))
                .thenReturn(List.of(task));
        when(exports.describeExportTasks(eq("missing"), isNull(), isNull(), anyMap(), eq("us-east-1")))
                .thenThrow(new AwsException("ExportTaskNotFound", "missing", 404));
        assertEquals(List.of(source), lookup.through("ExportTaskIdentifier", "nightly-export", "us-east-1"));
        assertEquals(List.of(), lookup.through("ExportTaskIdentifier", "missing", "us-east-1"));
        assertEquals(List.of(), lookup.through("DBSnapshotIdentifier", "nightly", "us-east-1"));
    }

    private static DbInstance instance(String arn, String instanceClass, DatabaseEngine engine) {
        DbInstance instance = new DbInstance();
        instance.setDbInstanceArn(arn);
        instance.setDbInstanceIdentifier(arn.substring(arn.lastIndexOf(':') + 1));
        instance.setDbInstanceClass(instanceClass);
        instance.setEngine(engine);
        instance.setAllocatedStorage(20);
        return instance;
    }
}
