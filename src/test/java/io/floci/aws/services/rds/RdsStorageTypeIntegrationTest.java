package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.restassured.RestAssured.given;
import static io.restassured.http.ContentType.URLENC;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsStorageTypeIntegrationTest {

    private static RequestSpecification query(String action) {
        return query(action, "us-east-1", "000000000000");
    }

    private static RequestSpecification query(String action, String region, String account) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account + "/20261020/"
                + region + "/rds/aws4_request, SignedHeaders=content-type;host, Signature=test")
                .contentType(URLENC).formParam("Action", action).formParam("Version", "2014-10-31");
    }

    private static RequestSpecification create(String id) {
        return create(id, "postgres");
    }

    private static RequestSpecification create(String id, String engine) {
        return create(id, engine, "20");
    }

    private static RequestSpecification create(String id, String engine, String storage) {
        return query("CreateDBInstance").formParam("DBInstanceIdentifier", id)
                .formParam("Engine", engine).formParam("DBInstanceClass", "db.t3.micro")
                .formParam("MasterUsername", "admin").formParam("MasterUserPassword", "password123")
                .formParam("AllocatedStorage", storage);
    }

    private static String type(Response response, String action) {
        return response.xmlPath().getString(action + "Response." + action + "Result.DBInstance.StorageType");
    }

    private static void delete(String id) {
        query("DeleteDBInstance").formParam("DBInstanceIdentifier", id)
                .formParam("SkipFinalSnapshot", "true").post("/");
    }

    @ParameterizedTest
    @ValueSource(strings = {"io1", "io2"})
    void provisionedTypesRoundTripOnCreateAndModifyWithoutIops(String storageType) {
        String createdId = "storage-provisioned-new-" + storageType;
        String changedId = "storage-provisioned-change-" + storageType;
        try {
            create(changedId).formParam("StorageType", "gp2").post("/").then().statusCode(200);
            Response created = create(createdId).formParam("StorageType", storageType).post("/");
            Response changed = query("ModifyDBInstance").formParam("DBInstanceIdentifier", changedId)
                    .formParam("StorageType", storageType).post("/");
            assertAll(() -> assertEquals(200, created.statusCode(), created.asString()),
                    () -> assertEquals(storageType, type(created, "CreateDBInstance")),
                    () -> assertEquals(200, changed.statusCode(), changed.asString()),
                    () -> assertEquals(storageType, type(changed, "ModifyDBInstance")));
            Response omitted = query("ModifyDBInstance").formParam("DBInstanceIdentifier", changedId)
                    .formParam("BackupRetentionPeriod", "3").post("/");
            assertEquals(storageType, type(omitted, "ModifyDBInstance"));
            for (String id : List.of(createdId, changedId)) {
                Response read = query("DescribeDBInstances").formParam("DBInstanceIdentifier", id).post("/");
                String path = "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.";
                assertEquals(200, read.statusCode());
                assertEquals(storageType, read.xmlPath().getString(path + "StorageType"));
                assertTrue(read.xmlPath().getList(path + "Iops").isEmpty());
                assertEquals("0", read.xmlPath().getString(path + "StorageThroughput"));
            }
        } finally {
            delete(createdId);
            delete(changedId);
        }
    }

    @Test
    void createRetainsTheRequestedTypeInItsResponseAndDescribe() {
        String id = "storage-type-create";
        try {
            Response created = create(id).formParam("StorageType", "gp3").post("/");
            Response described = query("DescribeDBInstances").formParam("DBInstanceIdentifier", id).post("/");
            assertAll(() -> assertEquals(200, created.statusCode()),
                    () -> assertEquals("gp3", type(created, "CreateDBInstance")),
                    () -> assertEquals("gp3", described.xmlPath().getString(
                            "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.StorageType")));
        } finally {
            delete(id);
        }
    }

    private static List<String> described(String id, String field) {
        return query("DescribeDBInstances").formParam("DBInstanceIdentifier", id).post("/").xmlPath().getList(
                "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance." + field);
    }

    /**
     * DescribeDBSnapshots' Iops is "the Provisioned IOPS (I/O operations per second) value of the DB instance at the
     * time of the snapshot", which a copy keeps; a snapshot of an instance without them has none. A restore giving no
     * Iops takes the snapshot's ("If this parameter isn't specified, the IOPS value is taken from the backup."), and
     * one giving them has them.
     */
    @Test
    void aSnapshotKeepsTheIopsOfItsInstanceAndARestoreTakesThem() {
        String gp2 = "storage-snap-gp2";
        String io1 = "storage-snap-io1";
        String taken = "storage-snap-taken";
        String given = "storage-snap-given";
        try {
            create(gp2).formParam("StorageType", "gp2").post("/").then().statusCode(200);
            create(io1, "postgres", "100").formParam("StorageType", "io1").formParam("Iops", "2000").post("/")
                    .then().statusCode(200);
            for (String id : List.of(gp2, io1)) {
                query("CreateDBSnapshot").formParam("DBInstanceIdentifier", id)
                        .formParam("DBSnapshotIdentifier", id + "-snap").post("/").then().statusCode(200);
            }
            query("CopyDBSnapshot").formParam("SourceDBSnapshotIdentifier", io1 + "-snap")
                    .formParam("TargetDBSnapshotIdentifier", io1 + "-copy").post("/").then().statusCode(200);
            query("RestoreDBInstanceFromDBSnapshot").formParam("DBSnapshotIdentifier", io1 + "-snap")
                    .formParam("DBInstanceIdentifier", taken).post("/").then().statusCode(200);
            query("RestoreDBInstanceFromDBSnapshot").formParam("DBSnapshotIdentifier", io1 + "-snap")
                    .formParam("DBInstanceIdentifier", given).formParam("Iops", "3000").post("/")
                    .then().statusCode(200);
            assertAll(() -> assertTrue(snapshotIops(gp2 + "-snap").isEmpty()),
                    () -> assertEquals(List.of("2000"), snapshotIops(io1 + "-snap")),
                    () -> assertEquals(List.of("2000"), snapshotIops(io1 + "-copy")),
                    () -> assertEquals(List.of("2000"), described(taken, "Iops")),
                    () -> assertEquals(List.of("3000"), described(given, "Iops")));
        } finally {
            for (String snapshot : List.of(gp2 + "-snap", io1 + "-snap", io1 + "-copy")) {
                query("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshot).post("/");
            }
            for (String instance : List.of(gp2, io1, taken, given)) {
                delete(instance);
            }
        }
    }

    private static List<String> snapshotIops(String id) {
        return query("DescribeDBSnapshots").formParam("DBSnapshotIdentifier", id).post("/").xmlPath()
                .getList("DescribeDBSnapshotsResponse.DescribeDBSnapshotsResult.DBSnapshots.DBSnapshot.Iops");
    }

    @Test
    void iopsAndStorageThroughputAreStoredAndTheGp3BaselineFillsOmissions() {
        String gp2 = "storage-iops-gp2";
        String gp3 = "storage-iops-gp3";
        String io1 = "storage-iops-io1";
        try {
            create(gp2).formParam("StorageType", "gp2").post("/").then().statusCode(200);
            create(gp3).formParam("StorageType", "gp3").post("/").then().statusCode(200);
            create(io1, "postgres", "100").formParam("StorageType", "io1").formParam("Iops", "2000").post("/").then().statusCode(200);
            assertAll(() -> assertTrue(described(gp2, "Iops").isEmpty()),
                    () -> assertEquals(List.of("0"), described(gp2, "StorageThroughput")),
                    () -> assertEquals(List.of("3000"), described(gp3, "Iops")),
                    () -> assertEquals(List.of("125"), described(gp3, "StorageThroughput")),
                    () -> assertEquals(List.of("2000"), described(io1, "Iops")),
                    () -> assertEquals(List.of("0"), described(io1, "StorageThroughput")));

            Response changed = query("ModifyDBInstance").formParam("DBInstanceIdentifier", gp3)
                    .formParam("Iops", "6000").formParam("StorageThroughput", "250").post("/");
            assertEquals(200, changed.statusCode(), changed.asString());
            query("ModifyDBInstance").formParam("DBInstanceIdentifier", gp3)
                    .formParam("BackupRetentionPeriod", "3").post("/").then().statusCode(200);
            assertAll(() -> assertEquals(List.of("6000"), described(gp3, "Iops")),
                    () -> assertEquals(List.of("250"), described(gp3, "StorageThroughput")));
        } finally {
            delete(gp2);
            delete(gp3);
            delete(io1);
        }
    }

    @ParameterizedTest
    @CsvSource({"mysql,500,12000,500", "mysql,20,3000,125", "mysql,399,3000,125", "mysql,400,12000,500", "sqlserver-se,500,3000,125"})
    void gp3BaselineDependsOnEngineAndSize(String engine, String storage, String iops, String throughput) {
        String id = "storage-baseline-" + engine;
        try {
            Response created = query("CreateDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("Engine", engine).formParam("DBInstanceClass", "db.t3.micro")
                    .formParam("MasterUsername", "admin").formParam("MasterUserPassword", "password123")
                    .formParam("AllocatedStorage", storage).formParam("StorageType", "gp3").post("/");
            assertEquals(200, created.statusCode(), created.asString());
            assertAll(() -> assertEquals(List.of(iops), described(id, "Iops")),
                    () -> assertEquals(List.of(throughput), described(id, "StorageThroughput")));
        } finally {
            delete(id);
        }
    }

    @Test
    void iopsAreOmittedOnceTheTypeStopsCarryingThem() {
        String id = "storage-iops-to-gp2";
        try {
            create(id).formParam("StorageType", "gp3").formParam("Iops", "6000")
                    .formParam("StorageThroughput", "250").post("/").then().statusCode(200);
            query("ModifyDBInstance").formParam("DBInstanceIdentifier", id).formParam("StorageType", "gp2")
                    .post("/").then().statusCode(200);
            assertAll(() -> assertTrue(described(id, "Iops").isEmpty()),
                    () -> assertEquals(List.of("0"), described(id, "StorageThroughput")));
            query("ModifyDBInstance").formParam("DBInstanceIdentifier", id).formParam("StorageType", "gp3")
                    .post("/").then().statusCode(200);
            assertAll(() -> assertEquals(List.of("3000"), described(id, "Iops")),
                    () -> assertEquals(List.of("125"), described(id, "StorageThroughput")));
        } finally {
            delete(id);
        }
    }

    @Test
    void anIopsFigureFromIo1DoesNotSurviveASwitchToGp3() {
        String id = "storage-io1-to-gp3";
        try {
            create(id, "postgres", "100").formParam("StorageType", "io1").formParam("Iops", "2000").post("/").then().statusCode(200);
            query("ModifyDBInstance").formParam("DBInstanceIdentifier", id).formParam("StorageType", "gp3")
                    .post("/").then().statusCode(200);
            assertEquals(List.of("3000"), described(id, "Iops"));
        } finally {
            delete(id);
        }
    }

    @Test
    void iopsAndThroughputAreRefusedOnATypeThatDoesNotCarryThem() {
        String id = "storage-refuse-members";
        try {
            create(id, "postgres", "100").formParam("StorageType", "io1").formParam("Iops", "2000").post("/").then().statusCode(200);
            Response throughput = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageThroughput", "250").post("/");
            Response iops = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageType", "gp2").formParam("Iops", "3000").post("/");
            query("ModifyDBInstance").formParam("DBInstanceIdentifier", id).formParam("StorageType", "gp3")
                    .post("/").then().statusCode(200);
            assertAll(() -> assertEquals(400, throughput.statusCode(), throughput.asString()),
                    () -> assertTrue(throughput.asString().contains("InvalidParameterCombination")),
                    () -> assertEquals(400, iops.statusCode(), iops.asString()),
                    () -> assertTrue(iops.asString().contains("InvalidParameterCombination")),
                    () -> assertEquals(List.of("125"), described(id, "StorageThroughput")));
        } finally {
            delete(id);
        }
    }

    @Test
    void iopsZeroMovesAnIo1InstanceToGp2() {
        String id = "storage-io1-iops-zero";
        try {
            create(id, "postgres", "100").formParam("StorageType", "io1").formParam("Iops", "2000")
                    .post("/").then().statusCode(200);
            Response changed = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageType", "gp2").formParam("Iops", "0").post("/");
            assertAll(() -> assertEquals(200, changed.statusCode(), changed.asString()),
                    () -> assertTrue(described(id, "Iops").isEmpty()),
                    () -> assertEquals(List.of("gp2"), described(id, "StorageType")));
        } finally {
            delete(id);
        }
    }

    @Test
    void createWithIopsAndNoTypeDefaultsToIo1() {
        String id = "storage-iops-default-io1";
        try {
            Response created = create(id, "postgres", "100").formParam("Iops", "2000").post("/");
            assertAll(() -> assertEquals(200, created.statusCode(), created.asString()),
                    () -> assertEquals(List.of("io1"), described(id, "StorageType")),
                    () -> assertEquals(List.of("2000"), described(id, "Iops")));
        } finally {
            delete(id);
        }
    }

    @Test
    void modifyChangesTheTypeAndOmissionKeepsIt() {
        String id = "storage-type-modify";
        try {
            create(id).formParam("StorageType", "gp2").post("/").then().statusCode(200);
            Response changed = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageType", "gp3").formParam("BackupRetentionPeriod", "5").post("/");
            Response omitted = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("BackupRetentionPeriod", "6").post("/");
            assertAll(() -> assertEquals(200, changed.statusCode()),
                    () -> assertEquals("gp3", type(changed, "ModifyDBInstance")),
                    () -> assertEquals("gp3", type(omitted, "ModifyDBInstance")));
        } finally {
            delete(id);
        }
    }

    @Test
    void anUnsupportedTypeCannotPublishOrPartiallyModifyAnInstance() {
        String absent = "storage-type-refused";
        String existing = "storage-type-atomic";
        try {
            Response refusedCreate = create(absent).formParam("StorageType", "not-a-storage-type").post("/");
            create(existing).formParam("StorageType", "gp2").formParam("BackupRetentionPeriod", "2")
                    .post("/").then().statusCode(200);
            Response refusedModify = query("ModifyDBInstance").formParam("DBInstanceIdentifier", existing)
                    .formParam("StorageType", "not-a-storage-type").formParam("BackupRetentionPeriod", "7").post("/");
            Response read = query("DescribeDBInstances").formParam("DBInstanceIdentifier", existing).post("/");
            Response absentRead = query("DescribeDBInstances").formParam("DBInstanceIdentifier", absent).post("/");
            assertAll(() -> assertEquals(400, refusedCreate.statusCode()),
                    () -> assertEquals(400, refusedModify.statusCode()),
                    () -> assertEquals(404, absentRead.statusCode()),
                    () -> assertEquals("2", read.xmlPath().getString(
                            "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.BackupRetentionPeriod")));
            create(absent).formParam("StorageType", "gp3").post("/").then().statusCode(200);
            query("ModifyDBInstance").formParam("DBInstanceIdentifier", existing).formParam("StorageType", "gp3")
                    .post("/").then().statusCode(200);
        } finally {
            delete(absent);
            delete(existing);
        }
    }
    @ParameterizedTest
    @ValueSource(strings = {"gp3", "io1", "io2"})
    void snapshotsCopiesAndDerivedInstancesKeepTheirStorageMetadata(String storageType) {
        String source = "storage-type-source";
        String snapshot = "storage-type-snapshot";
        String copied = "storage-type-snapshot-copy";
        String restored = "storage-type-restored";
        String replica = "storage-type-replica";
        String pitr = "storage-type-pitr";
        try {
            create(source).formParam("StorageType", storageType).formParam("BackupRetentionPeriod", "2")
                    .post("/").then().statusCode(200);
            Response taken = query("CreateDBSnapshot").formParam("DBSnapshotIdentifier", snapshot)
                    .formParam("DBInstanceIdentifier", source).post("/");
            assertEquals(storageType, taken.xmlPath().getString(
                    "CreateDBSnapshotResponse.CreateDBSnapshotResult.DBSnapshot.StorageType"));
            Response copy = query("CopyDBSnapshot").formParam("SourceDBSnapshotIdentifier", snapshot)
                    .formParam("TargetDBSnapshotIdentifier", copied).post("/");
            assertEquals(storageType, copy.xmlPath().getString(
                    "CopyDBSnapshotResponse.CopyDBSnapshotResult.DBSnapshot.StorageType"));
            Response restore = query("RestoreDBInstanceFromDBSnapshot").formParam("DBSnapshotIdentifier", copied)
                    .formParam("DBInstanceIdentifier", restored).post("/");
            assertEquals(200, restore.statusCode());
            assertEquals(storageType, type(restore, "RestoreDBInstanceFromDBSnapshot"));
            Response readReplica = query("CreateDBInstanceReadReplica").formParam("SourceDBInstanceIdentifier", source)
                    .formParam("DBInstanceIdentifier", replica).post("/");
            assertEquals(200, readReplica.statusCode());
            assertEquals(storageType, type(readReplica, "CreateDBInstanceReadReplica"));
            Response point = query("RestoreDBInstanceToPointInTime").formParam("SourceDBInstanceIdentifier", source)
                    .formParam("TargetDBInstanceIdentifier", pitr).formParam("UseLatestRestorableTime", "true").post("/");
            assertEquals(200, point.statusCode());
            assertEquals(storageType, type(point, "RestoreDBInstanceToPointInTime"));
            Response options = query("DescribeValidDBInstanceModifications")
                    .formParam("DBInstanceIdentifier", source).post("/");
            assertEquals(List.of("gp2", "gp3", "io1", "io2"), options.xmlPath().getList(
                    "DescribeValidDBInstanceModificationsResponse.DescribeValidDBInstanceModificationsResult."
                    + "ValidDBInstanceModificationsMessage.Storage.ValidStorageOptions.StorageType"));
        } finally {
            delete(pitr);
            delete(replica);
            delete(restored);
            query("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", copied).post("/");
            query("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshot).post("/");
            delete(source);
        }
    }

    @Test
    void omittedCreateUsesTheExistingFallbackAndInvalidTypesLeaveTheLegacyValueAlone() {
        String id = "storage-type-default";
        try {
            Response created = create(id).post("/");
            assertEquals("gp2", type(created, "CreateDBInstance"));
            for (String invalid : List.of("", "GP3", "standard")) {
                Response refused = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                        .formParam("StorageType", invalid).formParam("BackupRetentionPeriod", "9").post("/");
                assertEquals(400, refused.statusCode(), invalid);
                assertEquals("StorageTypeNotSupported", refused.xmlPath().getString("ErrorResponse.Error.Code"));
            }
            Response modified = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageType", "gp3").post("/");
            assertEquals("gp3", type(modified, "ModifyDBInstance"));
        } finally {
            delete(id);
        }
    }

    @Test
    void aStorageRefusalNamesTheStoredTypeAndKeepsTheEntireRequestUnapplied() {
        String id = "storage-type-shrink";
        try {
            create(id).formParam("StorageType", "gp3").formParam("BackupRetentionPeriod", "2")
                    .post("/").then().statusCode(200);
            Response rejected = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("AllocatedStorage", "19").formParam("StorageType", "gp2")
                    .formParam("BackupRetentionPeriod", "9").post("/");
            Response described = query("DescribeDBInstances").formParam("DBInstanceIdentifier", id).post("/");
            String path = "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.";
            assertAll(() -> assertEquals(400, rejected.statusCode()),
                    () -> assertEquals("Invalid storage size for engine name postgres and storage type gp3: 19",
                            rejected.xmlPath().getString("ErrorResponse.Error.Message")),
                    () -> assertEquals("gp3", described.xmlPath().getString(path + "StorageType")),
                    () -> assertEquals("20", described.xmlPath().getString(path + "AllocatedStorage")),
                    () -> assertEquals("2", described.xmlPath().getString(path + "BackupRetentionPeriod")));
        } finally {
            delete(id);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"gp2", "io1", "io2"})
    void explicitTypesOverrideDerivedInstanceDefaults(String storageType) {
        String source = "storage-override-source";
        String snapshot = "storage-override-snapshot";
        String restore = "storage-override-restored";
        String replica = "storage-override-replica";
        String pitr = "storage-override-pitr";
        try {
            create(source).formParam("StorageType", "gp3").formParam("BackupRetentionPeriod", "2")
                    .post("/").then().statusCode(200);
            query("CreateDBSnapshot").formParam("DBSnapshotIdentifier", snapshot)
                    .formParam("DBInstanceIdentifier", source).post("/").then().statusCode(200);
            Response restored = query("RestoreDBInstanceFromDBSnapshot").formParam("DBSnapshotIdentifier", snapshot)
                    .formParam("DBInstanceIdentifier", restore).formParam("StorageType", storageType).post("/");
            Response replicated = query("CreateDBInstanceReadReplica").formParam("SourceDBInstanceIdentifier", source)
                    .formParam("DBInstanceIdentifier", replica).formParam("StorageType", storageType).post("/");
            Response point = query("RestoreDBInstanceToPointInTime").formParam("SourceDBInstanceIdentifier", source)
                    .formParam("TargetDBInstanceIdentifier", pitr).formParam("UseLatestRestorableTime", "true")
                    .formParam("StorageType", storageType).post("/");
            assertAll(() -> assertEquals(200, restored.statusCode()),
                    () -> assertEquals(storageType, type(restored, "RestoreDBInstanceFromDBSnapshot")),
                    () -> assertEquals(200, replicated.statusCode()),
                    () -> assertEquals(storageType, type(replicated, "CreateDBInstanceReadReplica")),
                    () -> assertEquals(200, point.statusCode()),
                    () -> assertEquals(storageType, type(point, "RestoreDBInstanceToPointInTime")));
        } finally {
            delete(pitr);
            delete(replica);
            delete(restore);
            query("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshot).post("/");
            delete(source);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb", "sqlserver-se"})
    void theOtherSupportedEnginesRetainGeneralPurposeTypes(String engine) {
        String id = "storage-engine-" + engine;
        try {
            Response created = create(id, engine).formParam("StorageType", "gp3").post("/");
            assertEquals(200, created.statusCode());
            assertEquals("gp3", type(created, "CreateDBInstance"));
            assertEquals(engine, created.xmlPath().getString("CreateDBInstanceResponse.CreateDBInstanceResult.DBInstance.Engine"));
            Response modified = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageType", "gp2").post("/");
            assertEquals(200, modified.statusCode());
            assertEquals("gp2", type(modified, "ModifyDBInstance"));
        } finally {
            delete(id);
        }
    }

    @Test
    void theSameIdentifierKeepsIndependentOwnerAndRegionSettings() {
        String id = "storage-scoped";
        List<String[]> scopes = List.of(new String[]{"us-east-1", "111111111111", "gp3"},
                new String[]{"us-east-1", "222222222222", "gp2"},
                new String[]{"eu-west-1", "111111111111", "gp2"});
        try {
            for (String[] scope : scopes) {
                query("CreateDBInstance", scope[0], scope[1]).formParam("DBInstanceIdentifier", id)
                        .formParam("Engine", "postgres").formParam("DBInstanceClass", "db.t3.micro")
                        .formParam("MasterUsername", "admin").formParam("MasterUserPassword", "password123")
                        .formParam("AllocatedStorage", "20").formParam("StorageType", scope[2])
                        .post("/").then().statusCode(200);
            }
            query("ModifyDBInstance", "us-east-1", "222222222222").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageType", "gp3").post("/").then().statusCode(200);
            query("ModifyDBInstance", "us-east-1", "111111111111").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageType", "gp2").post("/").then().statusCode(200);
            List<String> expected = List.of("gp2", "gp3", "gp2");
            for (int index = 0; index < scopes.size(); index++) {
                String[] scope = scopes.get(index);
                Response described = query("DescribeDBInstances", scope[0], scope[1])
                        .formParam("DBInstanceIdentifier", id).post("/");
                assertEquals(expected.get(index), described.xmlPath().getString(
                        "DescribeDBInstancesResponse.DescribeDBInstancesResult.DBInstances.DBInstance.StorageType"));
            }
        } finally {
            for (String[] scope : scopes) {
                query("DeleteDBInstance", scope[0], scope[1]).formParam("DBInstanceIdentifier", id)
                        .formParam("SkipFinalSnapshot", "true").post("/");
            }
        }
    }

    @Test
    void unsupportedDerivedOverridesCannotPublishATarget() {
        String source = "storage-invalid-source";
        String snapshot = "storage-invalid-snapshot";
        List<String> targets = List.of("storage-invalid-restore", "storage-invalid-pitr", "storage-invalid-replica");
        try {
            create(source).formParam("StorageType", "gp3").formParam("BackupRetentionPeriod", "2")
                    .post("/").then().statusCode(200);
            query("CreateDBSnapshot").formParam("DBSnapshotIdentifier", snapshot)
                    .formParam("DBInstanceIdentifier", source).post("/").then().statusCode(200);
            Response restore = query("RestoreDBInstanceFromDBSnapshot").formParam("DBSnapshotIdentifier", snapshot)
                    .formParam("DBInstanceIdentifier", targets.get(0)).formParam("StorageType", "unsupported").post("/");
            Response pitr = query("RestoreDBInstanceToPointInTime").formParam("SourceDBInstanceIdentifier", source)
                    .formParam("TargetDBInstanceIdentifier", targets.get(1)).formParam("UseLatestRestorableTime", "true")
                    .formParam("StorageType", "unsupported").post("/");
            Response replica = query("CreateDBInstanceReadReplica").formParam("SourceDBInstanceIdentifier", source)
                    .formParam("DBInstanceIdentifier", targets.get(2)).formParam("StorageType", "unsupported").post("/");
            for (Response response : List.of(restore, pitr, replica)) {
                assertEquals(400, response.statusCode());
                assertEquals("StorageTypeNotSupported", response.xmlPath().getString("ErrorResponse.Error.Code"));
            }
            for (String target : targets) {
                query("DescribeDBInstances").formParam("DBInstanceIdentifier", target).post("/").then().statusCode(404);
            }
        } finally {
            for (String target : targets) {
                delete(target);
            }
            query("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshot).post("/");
            delete(source);
        }
    }

    @Test
    void clusterOwnedStorageDoesNotAcquireAnInstanceTypeOverride() {
        String cluster = "storage-cluster-owned";
        String member = "storage-cluster-member";
        try {
            query("CreateDBCluster").formParam("DBClusterIdentifier", cluster)
                    .formParam("Engine", "aurora-postgresql").formParam("MasterUsername", "admin")
                    .formParam("MasterUserPassword", "password123").post("/").then().statusCode(200);
            Response created = query("CreateDBInstance").formParam("DBInstanceIdentifier", member)
                    .formParam("Engine", "aurora-postgresql").formParam("DBInstanceClass", "db.t3.micro")
                    .formParam("DBClusterIdentifier", cluster).formParam("StorageType", "unsupported")
                    .post("/");
            assertEquals(200, created.statusCode());
            assertEquals("gp2", type(created, "CreateDBInstance"));
            Response changed = query("ModifyDBInstance").formParam("DBInstanceIdentifier", member)
                    .formParam("StorageType", "unsupported").post("/");
            assertEquals(200, changed.statusCode());
            assertEquals("gp2", type(changed, "ModifyDBInstance"));
            Response options = query("DescribeValidDBInstanceModifications")
                    .formParam("DBInstanceIdentifier", member).post("/");
            assertEquals(0, options.xmlPath().getList("DescribeValidDBInstanceModificationsResponse."
                    + "DescribeValidDBInstanceModificationsResult.ValidDBInstanceModificationsMessage."
                    + "Storage.ValidStorageOptions").size());
        } finally {
            delete(member);
            query("DeleteDBCluster").formParam("DBClusterIdentifier", cluster)
                    .formParam("SkipFinalSnapshot", "true").post("/");
        }
    }

    @Test
    void standaloneAuroraDoesNotAdvertiseInstanceStorageChanges() {
        String id = "storage-standalone-aurora";
        try {
            Response created = create(id, "aurora-postgresql").post("/");
            assertEquals(200, created.statusCode(), created.asString());
            Response changed = query("ModifyDBInstance").formParam("DBInstanceIdentifier", id)
                    .formParam("StorageType", "gp3").post("/");
            assertEquals(200, changed.statusCode(), changed.asString());
            assertEquals("gp2", type(changed, "ModifyDBInstance"));
            Response options = query("DescribeValidDBInstanceModifications")
                    .formParam("DBInstanceIdentifier", id).post("/");
            assertEquals(200, options.statusCode(), options.asString());
            assertEquals(0, options.xmlPath().getList("DescribeValidDBInstanceModificationsResponse."
                    + "DescribeValidDBInstanceModificationsResult.ValidDBInstanceModificationsMessage."
                    + "Storage.ValidStorageOptions").size());
        } finally {
            delete(id);
        }
    }

}
