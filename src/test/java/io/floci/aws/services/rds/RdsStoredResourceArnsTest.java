package io.floci.aws.services.rds;

import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbCluster;
import io.floci.aws.services.docdb.model.DocDbClusterSnapshot;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.model.BlueGreenDeployment;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RdsStoredResourceArnsTest {
    @Test
    void anUntaggedOwnerDoesNotBorrowTagsFromALegacyArnCollision() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:shared";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, mock(RdsExportTaskService.class));
        when(rds.storedTags(arn)).thenReturn(Map.of("Owner", "rds"));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.of(Map.of()));
        assertEquals(Map.of(), lookup.storedTags(arn));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of("Owner", "rds"), lookup.storedTags(arn));
    }

    @Test
    void aDocumentDbInstanceIsRecordedAsTheServiceThatOwnsItDescribesIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:shared";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, mock(RdsExportTaskService.class));
        DocDbInstance instance = new DocDbInstance();
        instance.setDbInstanceClass("db.r5.large");
        when(docdb.storedInstance(arn)).thenReturn(Optional.of(instance));
        when(docdb.storageEncrypted(instance)).thenReturn(true);
        List<String> members = List.of("DBInstanceClass", "Engine", "MultiAZ", "StorageEncrypted", "Iops");
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("docdb"),
                "MultiAZ", List.of("false"), "StorageEncrypted", List.of("true")), lookup.recordedValues(arn, members));
        when(docdb.storedInstance(arn)).thenReturn(Optional.empty());
        when(rds.storedInstance(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
        assertFalse(lookup.held(arn));
    }

    /**
     * A DocumentDB cluster or cluster snapshot, of the same ARN namespace, is held as DocumentDB describes it: its
     * engine and its encryption, and no storage size, Provisioned IOPS or class, which DocumentDB's DBCluster and
     * DBClusterSnapshot do not have, so a restore of it takes a key's unset value.
     */
    @Test
    void aDocumentDbClusterOrClusterSnapshotIsHeldWithNoStorageOfItsOwn() {
        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:documents";
        String snapshot = "arn:aws:rds:us-east-1:000000000000:cluster-snapshot:documents-nightly";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, mock(RdsExportTaskService.class));
        DocDbCluster held = new DocDbCluster();
        held.setStorageEncrypted(true);
        when(docdb.storedCluster(cluster)).thenReturn(Optional.of(held));
        when(docdb.storedClusterSnapshot(snapshot)).thenReturn(Optional.of(new DocDbClusterSnapshot()));
        List<String> members = List.of("DBClusterInstanceClass", "AllocatedStorage", "Iops", "Engine",
                "StorageEncrypted");
        assertEquals(Map.of("Engine", List.of("docdb"), "StorageEncrypted", List.of("true")),
                lookup.recordedValues(cluster, members));
        assertEquals(Map.of("Engine", List.of("docdb"), "StorageEncrypted", List.of("false")),
                lookup.recordedValues(snapshot, members));
        List<String> storage = List.of("DBClusterInstanceClass", "AllocatedStorage", "Iops");
        assertEquals(Map.of(), lookup.recordedValues(cluster, storage));
        assertTrue(lookup.held(cluster));
        assertTrue(lookup.held(snapshot));
        when(docdb.storedCluster(cluster)).thenReturn(Optional.empty());
        assertFalse(lookup.held(cluster));
    }

    /**
     * A DB snapshot is recorded as what it holds of the instance it was taken from, under the instance's members: its
     * class, engine, Provisioned IOPS and database name, what a restore leaving them out takes ("Default: The same
     * DBInstanceClass as the original DB instance.", "Default: The same as source"). One holding no IOPS records no
     * Iops.
     */
    @Test
    void aSnapshotIsRecordedAsWhatItHoldsOfTheInstanceItWasTakenFrom() {
        String arn = "arn:aws:rds:us-east-1:000000000000:snapshot:nightly";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(RdsExportTaskService.class));
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbInstanceClass("db.t3.micro");
        snapshot.setEngine(DatabaseEngine.POSTGRES);
        snapshot.setDbName("orders");
        when(rds.storedSnapshot(arn)).thenReturn(Optional.of(snapshot));
        List<String> members = List.of("DBInstanceClass", "Engine", "Iops", "DBName");
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.micro"), "Engine", List.of("postgres"),
                "DBName", List.of("orders")), lookup.recordedValues(arn, members));
        snapshot.setStorageType("io1");
        snapshot.setIops(2000);
        assertEquals(List.of("2000"), lookup.recordedValues(arn, members).get("Iops"));
        snapshot.setIops(null);
        assertFalse(lookup.recordedValues(arn, members).containsKey("Iops"));
        when(rds.storedSnapshot(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A Multi-AZ DB cluster snapshot records what an instance or a cluster restored from it takes: the class of the
     * cluster's instances, as the instance's and the cluster's member, its engine and storage. It keeps no Provisioned
     * IOPS, so Iops is not recorded, on any storage type.
     */
    @Test
    void aMultiAzClusterSnapshotIsRecordedAsWhatARestoredInstanceTakesOfIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster-snapshot:multi-snap";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(RdsExportTaskService.class));
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterInstanceClass("db.m6gd.large");
        snapshot.setEngineIdentifier("postgres");
        snapshot.setAllocatedStorage(100);
        snapshot.setStorageType("gp2");
        when(rds.storedClusterSnapshot(arn)).thenReturn(Optional.of(snapshot));
        List<String> members = List.of("DBInstanceClass", "DBClusterInstanceClass", "Engine", "Iops",
                "AllocatedStorage");
        assertEquals(Map.of("DBInstanceClass", List.of("db.m6gd.large"), "DBClusterInstanceClass",
                List.of("db.m6gd.large"), "Engine", List.of("postgres"), "AllocatedStorage", List.of("100")),
                lookup.recordedValues(arn, members));
        snapshot.setStorageType("io1");
        assertFalse(lookup.recordedValues(arn, members).containsKey("Iops"));
        when(rds.storedClusterSnapshot(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A DB instance the table finds is the one RDS holds of the resource ID the request names, the one member the
     * table finds a DB instance by; another type is found by its names as before.
     */
    @Test
    void aDbInstanceTheTableFindsIsTheOneOfTheResourceIdTheRequestNames() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:source";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(RdsExportTaskService.class));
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
     * A DB instance found by its resource ID records what RDS holds of that ID: what the automated backup retained
     * after its deletion holds of it, though a live instance of its name holds the ARN the find answered with, and the
     * live instance's description where it is live. Another type records what its ARN does.
     */
    @Test
    void aDbInstanceFoundByItsResourceIdRecordsWhatTheOneHoldingThatIdHolds() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:source";
        String backup = "arn:aws:rds:us-east-1:000000000000:auto-backup:ab-retained";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(RdsExportTaskService.class));
        DbInstance retained = new DbInstance();
        retained.setDbInstanceClass("db.t3.large");
        retained.setEngine(DatabaseEngine.POSTGRES);
        DbInstance live = new DbInstance();
        live.setDbInstanceClass("db.t3.micro");
        live.setEngine(DatabaseEngine.MYSQL);
        when(rds.storedRecordArnByResourceId("db-RETAINED", "us-east-1")).thenReturn(Optional.of(backup));
        when(rds.storedBackupInstance(backup)).thenReturn(Optional.of(retained));
        when(rds.storedRecordArnByResourceId("db-LIVE", "us-east-1")).thenReturn(Optional.of(arn));
        when(rds.storedInstance(arn)).thenReturn(Optional.of(live));
        List<String> member = List.of("SourceDbiResourceId");
        List<String> recorded = List.of("DBInstanceClass", "Engine");
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.large"), "Engine", List.of("postgres")),
                lookup.foundRecordedValues(arn, "db", member, List.of("db-RETAINED"), "us-east-1", recorded));
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.micro"), "Engine", List.of("mysql")),
                lookup.foundRecordedValues(arn, "db", member, List.of("db-LIVE"), "us-east-1", recorded));
        assertEquals(Map.of(), lookup.foundRecordedValues(arn, "db", member, List.of("db-GONE"), "us-east-1",
                recorded));
        assertEquals(Map.of(), lookup.foundRecordedValues(arn, "db", member, List.of(), "us-east-1", recorded));
        String snapshot = "arn:aws:rds:us-east-1:000000000000:snapshot:nightly";
        DbSnapshot nightly = new DbSnapshot();
        nightly.setDbInstanceClass("db.t3.small");
        nightly.setEngine(DatabaseEngine.MYSQL);
        when(rds.storedSnapshot(snapshot)).thenReturn(Optional.of(nightly));
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.small"), "Engine", List.of("mysql")),
                lookup.foundRecordedValues(snapshot, "snapshot", List.of("DBSnapshotIdentifier"),
                        List.of("nightly"), "us-east-1", recorded));
    }

    /**
     * A DB cluster is recorded as DescribeDBClusters reports what a point-in-time restore or a read replica of it
     * takes: the class of its instances, its storage and its Provisioned IOPS, none of them for an Aurora cluster
     * holding none; and what a blue/green deployment's copy of it keeps of a DB instance's members, its engine and its
     * encryption, and no instance class, database name or Multi-AZ setting, which AWS's emulator's DB cluster has no
     * field of.
     */
    @Test
    void aClusterIsRecordedAsWhatARestoreOrAReplicaOfItTakes() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:multi";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(RdsExportTaskService.class));
        DbCluster cluster = new DbCluster();
        cluster.setDbClusterInstanceClass("db.m6gd.large");
        cluster.setAllocatedStorage(200);
        cluster.setIops(3000);
        when(rds.storedCluster(arn)).thenReturn(Optional.of(cluster));
        List<String> members = List.of("DBClusterInstanceClass", "AllocatedStorage", "Iops");
        assertEquals(Map.of("DBClusterInstanceClass", List.of("db.m6gd.large"), "AllocatedStorage", List.of("200"),
                "Iops", List.of("3000")), lookup.recordedValues(arn, members));
        cluster.setEngineIdentifier("aurora-postgresql");
        cluster.setStorageEncrypted(true);
        cluster.setDatabaseName("orders");
        cluster.setMultiAz(true);
        List<String> copied = List.of("DBInstanceClass", "Engine", "DBName", "MultiAZ", "StorageEncrypted");
        assertEquals(Map.of("Engine", List.of("aurora-postgresql"), "StorageEncrypted", List.of("true")),
                lookup.recordedValues(arn, copied));
        when(rds.storedCluster(arn)).thenReturn(Optional.of(new DbCluster()));
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
        when(rds.storedCluster(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A blue/green deployment is recorded as the Source DescribeBlueGreenDeployments reports, the database a switchover
     * or a deletion of it acts on beside the deployment.
     */
    @Test
    void aBlueGreenDeploymentIsRecordedAsTheDatabaseItWasMadeFrom() {
        String arn = "arn:aws:rds:us-east-1:000000000000:deployment:bgd-1";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(RdsExportTaskService.class));
        BlueGreenDeployment deployment = new BlueGreenDeployment();
        deployment.setSource("arn:aws:rds:us-east-1:000000000000:db:blue");
        when(rds.storedBlueGreenDeployment(arn)).thenReturn(Optional.of(deployment));
        assertEquals(Map.of("Source", List.of("arn:aws:rds:us-east-1:000000000000:db:blue")),
                lookup.recordedValues(arn, List.of("Source")));
        when(rds.storedBlueGreenDeployment(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, List.of("Source")));
    }

    /**
     * An automated backup is recorded as what it holds of the instance it was kept of: its class, which a retained
     * one includes "like allocated storage and DB instance class", its engine, its Provisioned IOPS and the name of
     * the database its data holds.
     */
    @Test
    void anAutomatedBackupIsRecordedAsWhatItHoldsOfTheInstanceItWasKeptOf() {
        String arn = "arn:aws:rds:us-east-1:000000000000:auto-backup:ab-source";
        RdsService rds = mock(RdsService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, mock(DocDbService.class),
                mock(RdsExportTaskService.class));
        DbInstance instance = new DbInstance();
        instance.setDbInstanceClass("db.r5.large");
        instance.setEngine(DatabaseEngine.MYSQL);
        instance.setStorageType("io1");
        instance.setIops(4000);
        instance.setDbName("ledger");
        when(rds.storedBackupInstance(arn)).thenReturn(Optional.of(instance));
        List<String> members = List.of("DBInstanceClass", "Engine", "Iops", "DBName");
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("mysql"),
                "Iops", List.of("4000"), "DBName", List.of("ledger")), lookup.recordedValues(arn, members));
        when(rds.storedBackupInstance(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }
}
