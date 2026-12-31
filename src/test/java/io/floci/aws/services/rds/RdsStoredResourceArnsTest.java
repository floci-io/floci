package io.floci.aws.services.rds;

import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    }

    /**
     * A DB snapshot is recorded as what it holds of the instance it was taken from, under the instance's members: its
     * class, engine and Provisioned IOPS, what a restore leaving them out takes ("Default: The same DBInstanceClass as
     * the original DB instance.", "Default: The same as source"). One kept before Floci kept a snapshot's IOPS, on a
     * storage type carrying them, records Iops with no value, what it held not being known.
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
        when(rds.storedSnapshot(arn)).thenReturn(Optional.of(snapshot));
        List<String> members = List.of("DBInstanceClass", "Engine", "Iops");
        assertEquals(Map.of("DBInstanceClass", List.of("db.t3.micro"), "Engine", List.of("postgres")),
                lookup.recordedValues(arn, members));
        snapshot.setStorageType("io1");
        snapshot.setIops(2000);
        assertEquals(List.of("2000"), lookup.recordedValues(arn, members).get("Iops"));
        snapshot.setIops(null);
        assertEquals(List.of(), lookup.recordedValues(arn, members).get("Iops"));
        when(rds.storedSnapshot(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }

    /**
     * A Multi-AZ DB cluster snapshot records what an instance restored from it takes: the class of the cluster's
     * instances, its engine and storage. The restore takes no Provisioned IOPS from it, so on a storage type carrying
     * them Iops is recorded with no value, and on another it is not recorded.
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
        List<String> members = List.of("DBInstanceClass", "Engine", "Iops", "AllocatedStorage");
        assertEquals(Map.of("DBInstanceClass", List.of("db.m6gd.large"), "Engine", List.of("postgres"),
                "AllocatedStorage", List.of("100")), lookup.recordedValues(arn, members));
        snapshot.setStorageType("io1");
        assertEquals(List.of(), lookup.recordedValues(arn, members).get("Iops"));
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
     * An automated backup is recorded as what it holds of the instance it was kept of: its class, which a retained
     * one includes "like allocated storage and DB instance class", and its engine.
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
        when(rds.storedBackupInstance(arn)).thenReturn(Optional.of(instance));
        List<String> members = List.of("DBInstanceClass", "Engine");
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("mysql")),
                lookup.recordedValues(arn, members));
        when(rds.storedBackupInstance(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }
}
