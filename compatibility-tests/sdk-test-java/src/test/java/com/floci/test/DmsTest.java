package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.databasemigration.DatabaseMigrationClient;
import software.amazon.awssdk.services.databasemigration.model.Certificate;
import software.amazon.awssdk.services.databasemigration.model.DatabaseMigrationException;
import software.amazon.awssdk.services.databasemigration.model.DescribeReplicationSubnetGroupsResponse;
import software.amazon.awssdk.services.databasemigration.model.DescribeTableStatisticsResponse;
import software.amazon.awssdk.services.databasemigration.model.DmsSslModeValue;
import software.amazon.awssdk.services.databasemigration.model.MigrationTypeValue;
import software.amazon.awssdk.services.databasemigration.model.RedshiftSettings;
import software.amazon.awssdk.services.databasemigration.model.ReloadOptionValue;
import software.amazon.awssdk.services.databasemigration.model.Replication;
import software.amazon.awssdk.services.databasemigration.model.ReplicationEndpointTypeValue;
import software.amazon.awssdk.services.databasemigration.model.ReplicationSubnetGroup;
import software.amazon.awssdk.services.databasemigration.model.ReplicationTask;
import software.amazon.awssdk.services.databasemigration.model.StartReplicationTaskTypeValue;
import software.amazon.awssdk.services.databasemigration.model.Tag;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.sts.StsClient;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DmsTest {

    private static final String GROUP_ID = "sdk-compat-subnet-group";
    private static final String PAGED_GROUP_PREFIX = "sdk-compat-page-";
    private static final String CONTROL_CHAR_GROUP_ID = "sdk-compat-control-char";
    private static final String CERTIFICATE_ID = "sdk-compat-certificate";
    private static final String WALLET_ID = "sdk-compat-wallet";
    private static final String CERTIFICATE_ENDPOINT_ID = "sdk-compat-certificate-target";
    private static final String TASK_SOURCE_ID = "sdk-compat-task-source";
    private static final String TASK_TARGET_ID = "sdk-compat-task-target";
    private static final String TASK_INSTANCE_ID = "sdk-compat-task-instance";
    private static final String TASK_ID = "sdk-compat-task";
    private static final String CONFIG_ID = "sdk-compat-replication-config";
    /** Self-signed RSA 2048 / SHA-256, valid from 2026-12-04T09:52:48Z to 2126-11-10T09:52:48Z. */
    private static final String CERTIFICATE_PEM = String.join("\n",
            "-----BEGIN CERTIFICATE-----",
            "MIIC9DCCAdygAwIBAgIUfzabzD8tJ09yniczWJ44kUZYWkAwDQYJKoZIhvcNAQEL",
            "BQAwGTEXMBUGA1UEAwwOZmxvY2ktZG1zLXRlc3QwIBcNMjYxMjA0MDk1MjQ4WhgP",
            "MjEyNjExMTAwOTUyNDhaMBkxFzAVBgNVBAMMDmZsb2NpLWRtcy10ZXN0MIIBIjAN",
            "BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwEHVZstYNZkxX7NTJlTVtN2nW+zH",
            "JVBBatmvj1zTABrltJze1Ue1qSkWQt1Tr2+YAxM74cGj4x+f8DVjCjv1apWylaZw",
            "rVrTSly7SNC0LUXcj1GBmyblNHlQADrgMN8gG0hvjcr3cTlBgofNVAcMjWozCr0B",
            "DCH5mS0lYK+Ue8F96xgkhuIIMD23G/eK9iFi6Iglq9y7kmLx/51Qq8dX0v7KmSWe",
            "fUjfvZYUfTe+1wheE0w7DqxOx7NxmtwbpdMV8MauHD8mJpOBTIb/Se684POwm2n+",
            "bKUe0fFtolePb84p5E5ygFokpavBJvFYZkNGwST9GQjBmTHuhh1jXG2pUQIDAQAB",
            "ozIwMDAdBgNVHQ4EFgQUxsp1n5i+NT4QZYrTjvM/i97p+qswDwYDVR0TAQH/BAUw",
            "AwEB/zANBgkqhkiG9w0BAQsFAAOCAQEAG9zQOyfzKTQe8JhySyrVleUdtiIcwwfL",
            "92DVu0HPciz5stlULtPuc40Y2kpIwWjCkFA+gP26W/h9tEYL0nMoKEYoD8Rnxuw+",
            "8GXZrMI2cGYTXuberP5vTnRmcUUuyjVx4Ewd0FhZKFl9tlkdDUWAfyG0nN1b8yGC",
            "TDohLdOgEQBkpvwwhi/liTJZgGd2IDums1E2wkgvOnYWxAZwVzECFbLJPrRvhCfu",
            "eJEDR/wl9qt+TI8+F3R+6WOqdlG1gy8gEtxH/q2Gpii/6oM1sig8Q/XUlKIdEQ9T",
            "WjMC6tpZFTPj5/7onCJQx/lu6aM5rGd8w+5yDDXlRJok3kXIHzBLMw==",
            "-----END CERTIFICATE-----") + "\n";

    @Test
    void replicationSubnetGroupLifecycleUsesAwsSdkWireContract() {
        List<Subnet> subnets = twoSubnetsInOneVpcAcrossZones();
        List<String> subnetIds = subnets.stream().map(Subnet::subnetId).toList();

        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            dms.createReplicationSubnetGroup(request -> request
                    .replicationSubnetGroupIdentifier(GROUP_ID)
                    .replicationSubnetGroupDescription("sdk compatibility suite")
                    .subnetIds(subnetIds)
                    .tags(tag -> tag.key("env").value("test")));
            try {
                List<ReplicationSubnetGroup> described = dms.describeReplicationSubnetGroups(request -> request
                                .filters(filter -> filter.name("replication-subnet-group-id").values(GROUP_ID)))
                        .replicationSubnetGroups();

                assertEquals(1, described.size());
                ReplicationSubnetGroup group = described.get(0);
                assertEquals(GROUP_ID, group.replicationSubnetGroupIdentifier());
                assertEquals("Complete", group.subnetGroupStatus());
                assertEquals(subnets.get(0).vpcId(), group.vpcId());
                assertFalse(group.subnets().isEmpty());
                assertTrue(group.subnets().stream()
                        .allMatch(subnet -> "Active".equals(subnet.subnetStatus())));
                String arn = TestFixtures.arn("dms", callerAccountId(), "subgrp:" + GROUP_ID);
                assertEquals(Map.of("env", "test"), tagsOf(dms, arn));

                dms.addTagsToResource(request -> request.resourceArn(arn)
                        .tags(tag -> tag.key("owner").value("data")));
                assertEquals(Map.of("env", "test", "owner", "data"), tagsOf(dms, arn));

                dms.removeTagsFromResource(request -> request.resourceArn(arn).tagKeys("env"));
                assertEquals(Map.of("owner", "data"), tagsOf(dms, arn));
            } finally {
                dms.deleteReplicationSubnetGroup(request -> request.replicationSubnetGroupIdentifier(GROUP_ID));
            }

            DatabaseMigrationException deleted = assertThrows(DatabaseMigrationException.class,
                    () -> dms.describeReplicationSubnetGroups(request -> request
                            .filters(filter -> filter.name("replication-subnet-group-id").values(GROUP_ID))));
            assertEquals("ResourceNotFoundFault", deleted.awsErrorDetails().errorCode());
        }
    }

    /**
     * DMS pages this describe at a minimum MaxRecords of 20, so a second page needs more than 20
     * groups to exist. Walk the pages by Marker and check the walk is a partition of what was
     * created: every identifier once, none missing, non-final pages full, and no Marker handed back
     * on the last page (an SDK paginator treats any Marker as "ask again" and would loop).
     */
    @Test
    void describeReplicationSubnetGroupsPagesByMarker() {
        List<String> subnetIds = twoSubnetsInOneVpcAcrossZones().stream().map(Subnet::subnetId).toList();
        List<String> created = new ArrayList<>();
        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            try {
                for (int i = 0; i < 25; i++) {
                    String identifier = PAGED_GROUP_PREFIX + String.format("%02d", i);
                    dms.createReplicationSubnetGroup(request -> request
                            .replicationSubnetGroupIdentifier(identifier)
                            .replicationSubnetGroupDescription("sdk pagination suite")
                            .subnetIds(subnetIds));
                    created.add(identifier);
                }
                List<String> walked = new ArrayList<>();
                String marker = null;
                int pages = 0;
                do {
                    String resume = marker;
                    DescribeReplicationSubnetGroupsResponse page = dms.describeReplicationSubnetGroups(
                            request -> request.maxRecords(20).marker(resume));
                    pages++;
                    marker = page.marker();
                    if (marker != null) {
                        assertEquals(20, page.replicationSubnetGroups().size(),
                                "a non-final page must be full");
                    }
                    page.replicationSubnetGroups()
                            .forEach(g -> walked.add(g.replicationSubnetGroupIdentifier()));
                } while (marker != null);

                assertTrue(pages > 1, "25 groups at MaxRecords=20 must span more than one page");
                assertEquals(walked.size(), walked.stream().distinct().count(), "a group was returned twice");
                assertEquals(created, walked.stream()
                        .filter(id -> id.startsWith(PAGED_GROUP_PREFIX))
                        .sorted()
                        .toList());
            } finally {
                for (String identifier : created) {
                    dms.deleteReplicationSubnetGroup(request -> request
                            .replicationSubnetGroupIdentifier(identifier));
                }
            }
        }
    }

    @Test
    void describeReplicationSubnetGroupsRejectsMaxRecordsOutsideTheDocumentedRange() {
        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            for (int outOfRange : new int[] {19, 101}) {
                DatabaseMigrationException rejected = assertThrows(DatabaseMigrationException.class,
                        () -> dms.describeReplicationSubnetGroups(request -> request.maxRecords(outOfRange)));
                assertEquals("InvalidParameterValueException", rejected.awsErrorDetails().errorCode());
            }
        }
    }

    /**
     * The DMS request model allows only printable characters in the description, so a control
     * character is rejected rather than persisted.
     */
    @Test
    void createReplicationSubnetGroupRejectsANonPrintableDescription() {
        List<String> subnetIds = twoSubnetsInOneVpcAcrossZones().stream().map(Subnet::subnetId).toList();

        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            DatabaseMigrationException rejected = assertThrows(DatabaseMigrationException.class,
                    () -> dms.createReplicationSubnetGroup(request -> request
                            .replicationSubnetGroupIdentifier(CONTROL_CHAR_GROUP_ID)
                            .replicationSubnetGroupDescription("sdk\u0001suite")
                            .subnetIds(subnetIds)));
            assertEquals("InvalidParameterValueException", rejected.awsErrorDetails().errorCode());

            DatabaseMigrationException absent = assertThrows(DatabaseMigrationException.class,
                    () -> dms.describeReplicationSubnetGroups(request -> request
                            .filters(filter -> filter.name("replication-subnet-group-id")
                                    .values(CONTROL_CHAR_GROUP_ID))));
            assertEquals("ResourceNotFoundFault", absent.awsErrorDetails().errorCode());
        }
    }

    /**
     * The SDK parses every Certificate timestamp strictly, so this also checks the epoch-seconds
     * format of ValidFromDate, ValidToDate and CertificateCreationDate.
     */
    @Test
    void certificateLifecycleUsesAwsSdkWireContract() {
        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            Certificate imported = dms.importCertificate(request -> request
                    .certificateIdentifier(CERTIFICATE_ID)
                    .certificatePem(CERTIFICATE_PEM)
                    .tags(tag -> tag.key("env").value("test"))).certificate();
            String arn = imported.certificateArn();
            String endpointArn = null;
            try {
                assertEquals(CERTIFICATE_ID, imported.certificateIdentifier());
                assertEquals(Instant.parse("2026-12-04T09:52:48Z"), imported.validFromDate());
                assertEquals(Instant.parse("2126-11-10T09:52:48Z"), imported.validToDate());
                assertEquals("SHA256withRSA", imported.signingAlgorithm());
                assertEquals(2048, imported.keyLength());
                assertEquals(callerAccountId(), imported.certificateOwner());
                assertNotNull(imported.certificateCreationDate());

                List<Certificate> described = dms.describeCertificatesPaginator(request -> request
                                .filters(filter -> filter.name("certificate-id").values(CERTIFICATE_ID)))
                        .stream().flatMap(page -> page.certificates().stream()).toList();
                assertEquals(1, described.size());
                assertEquals(arn, described.get(0).certificateArn());
                assertEquals(CERTIFICATE_PEM, described.get(0).certificatePem());
                assertEquals(Map.of("env", "test"), tagsOf(dms, arn));

                endpointArn = dms.createEndpoint(request -> request
                        .endpointIdentifier(CERTIFICATE_ENDPOINT_ID)
                        .endpointType(ReplicationEndpointTypeValue.TARGET)
                        .engineName("docdb")
                        .sslMode(DmsSslModeValue.VERIFY_FULL)
                        .certificateArn(arn)).endpoint().endpointArn();
                DatabaseMigrationException inUse = assertThrows(DatabaseMigrationException.class,
                        () -> dms.deleteCertificate(request -> request.certificateArn(arn)));
                assertEquals("InvalidResourceStateFault", inUse.awsErrorDetails().errorCode());
            } finally {
                if (endpointArn != null) {
                    String endpoint = endpointArn;
                    dms.deleteEndpoint(request -> request.endpointArn(endpoint));
                }
                dms.deleteCertificate(request -> request.certificateArn(arn));
            }

            DatabaseMigrationException deleted = assertThrows(DatabaseMigrationException.class,
                    () -> dms.describeCertificates(request -> request
                            .filters(filter -> filter.name("certificate-id").values(CERTIFICATE_ID))));
            assertEquals("ResourceNotFoundFault", deleted.awsErrorDetails().errorCode());
        }
    }

    @Test
    void replicationConfigRunsAndStopsItsReplicationAndRejectsBothCdcSelectors() {
        String suffix = "-" + System.nanoTime();
        Deque<Runnable> cleanup = new ArrayDeque<>();
        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            try {
                String source = dms.createEndpoint(request -> request.endpointIdentifier(TASK_SOURCE_ID + suffix)
                        .endpointType(ReplicationEndpointTypeValue.SOURCE).engineName("mysql")
                        .serverName("db.example").port(3306).username("admin").password("secret"))
                        .endpoint().endpointArn();
                cleanup.push(() -> dms.deleteEndpoint(request -> request.endpointArn(source)));
                String target = dms.createEndpoint(request -> request.endpointIdentifier(TASK_TARGET_ID + suffix)
                        .endpointType(ReplicationEndpointTypeValue.TARGET).engineName("s3"))
                        .endpoint().endpointArn();
                cleanup.push(() -> dms.deleteEndpoint(request -> request.endpointArn(target)));
                String config = dms.createReplicationConfig(request -> request
                        .replicationConfigIdentifier(CONFIG_ID + suffix)
                        .sourceEndpointArn(source).targetEndpointArn(target)
                        .replicationType(MigrationTypeValue.FULL_LOAD)
                        .tableMappings("{\"rules\":[]}")
                        .computeConfig(compute -> compute.replicationSubnetGroupId("default").maxCapacityUnits(4)))
                        .replicationConfig().replicationConfigArn();
                cleanup.push(() -> dms.deleteReplicationConfig(request -> request.replicationConfigArn(config)));

                assertEquals(4, dms.describeReplicationConfigs(request -> request
                                .filters(filter -> filter.name("replication-config-arn").values(config)))
                        .replicationConfigs().get(0).computeConfig().maxCapacityUnits());

                DatabaseMigrationException both = assertThrows(DatabaseMigrationException.class,
                        () -> dms.startReplication(request -> request.replicationConfigArn(config)
                                .startReplicationType("start-replication")
                                .cdcStartPosition("checkpoint:V1#1").cdcStartTime(Instant.now())));
                assertEquals("InvalidParameterValueException", both.awsErrorDetails().errorCode());

                dms.startReplication(request -> request.replicationConfigArn(config)
                        .startReplicationType("start-replication"));
                cleanup.push(() -> dms.stopReplication(request -> request.replicationConfigArn(config)));
                Replication running = dms.describeReplications(request -> request
                                .filters(filter -> filter.name("replication-config-arn").values(config)))
                        .replications().get(0);
                assertEquals("running", running.status());
            } finally {
                while (!cleanup.isEmpty()) {
                    cleanup.pop().run();
                }
            }
        }
    }

    /**
     * No worker moves data from MySQL to S3, so a started task stays running until stopped, stops with the reason
     * DMS gives a stop it was asked for, and has no table statistics. ReloadTables is accepted only while it runs.
     */
    @Test
    void replicationTaskStopsNormallyAndDescribesItsTableStatistics() {
        String suffix = "-" + System.nanoTime();
        Deque<Runnable> cleanup = new ArrayDeque<>();
        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            try {
                String source = dms.createEndpoint(request -> request.endpointIdentifier(TASK_SOURCE_ID + suffix)
                        .endpointType(ReplicationEndpointTypeValue.SOURCE).engineName("mysql")
                        .serverName("db.example").port(3306).username("admin").password("secret"))
                        .endpoint().endpointArn();
                cleanup.push(() -> dms.deleteEndpoint(request -> request.endpointArn(source)));
                String target = dms.createEndpoint(request -> request.endpointIdentifier(TASK_TARGET_ID + suffix)
                        .endpointType(ReplicationEndpointTypeValue.TARGET).engineName("s3"))
                        .endpoint().endpointArn();
                cleanup.push(() -> dms.deleteEndpoint(request -> request.endpointArn(target)));
                String instance = dms.createReplicationInstance(request -> request
                        .replicationInstanceIdentifier(TASK_INSTANCE_ID + suffix)
                        .replicationInstanceClass("dms.t3.micro"))
                        .replicationInstance().replicationInstanceArn();
                cleanup.push(() -> dms.deleteReplicationInstance(request -> request.replicationInstanceArn(instance)));
                String taskArn = dms.createReplicationTask(request -> request.replicationTaskIdentifier(TASK_ID + suffix)
                        .sourceEndpointArn(source).targetEndpointArn(target).replicationInstanceArn(instance)
                        .migrationType(MigrationTypeValue.FULL_LOAD)
                        .tableMappings("{\"rules\":[{\"rule-type\":\"selection\",\"rule-id\":\"1\","
                                + "\"rule-name\":\"1\",\"object-locator\":{\"schema-name\":\"app\","
                                + "\"table-name\":\"%\"},\"rule-action\":\"include\"}]}"))
                        .replicationTask().replicationTaskArn();
                cleanup.push(() -> dms.deleteReplicationTask(request -> request.replicationTaskArn(taskArn)));

                dms.startReplicationTask(request -> request.replicationTaskArn(taskArn)
                        .startReplicationTaskType(StartReplicationTaskTypeValue.START_REPLICATION));
                ReplicationTask running = dms.describeReplicationTasks(request -> request
                                .filters(filter -> filter.name("replication-task-arn").values(taskArn)))
                        .replicationTasks().get(0);
                assertEquals("running", running.status());
                DescribeTableStatisticsResponse statistics =
                        dms.describeTableStatistics(request -> request.replicationTaskArn(taskArn));
                assertEquals(taskArn, statistics.replicationTaskArn());
                assertTrue(statistics.tableStatistics().isEmpty());
                assertEquals(taskArn, dms.reloadTables(request -> request.replicationTaskArn(taskArn)
                        .reloadOption(ReloadOptionValue.DATA_RELOAD)
                        .tablesToReload(table -> table.schemaName("app").tableName("orders")))
                        .replicationTaskArn());

                ReplicationTask stopped = dms.stopReplicationTask(request -> request.replicationTaskArn(taskArn))
                        .replicationTask();
                assertEquals("stopped", stopped.status());
                assertEquals("Stop Reason NORMAL", stopped.stopReason());
                DatabaseMigrationException notRunning = assertThrows(DatabaseMigrationException.class,
                        () -> dms.reloadTables(request -> request.replicationTaskArn(taskArn)
                                .tablesToReload(table -> table.schemaName("app").tableName("orders"))));
                assertEquals("InvalidResourceStateFault", notRunning.awsErrorDetails().errorCode());

                DatabaseMigrationException tooMany = assertThrows(DatabaseMigrationException.class,
                        () -> dms.describeTableStatistics(request -> request.replicationTaskArn(taskArn)
                                .maxRecords(501)));
                assertEquals("InvalidParameterValueException", tooMany.awsErrorDetails().errorCode());
            } finally {
                while (!cleanup.isEmpty()) {
                    cleanup.pop().run();
                }
            }
        }
    }

    @Test
    void importCertificateRoundTripsAWalletAndRejectsAnInvalidPem() {
        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            SdkBytes wallet = SdkBytes.fromByteArray(new byte[] {1, 2, 3, 4});
            String arn = dms.importCertificate(request -> request
                    .certificateIdentifier(WALLET_ID)
                    .certificateWallet(wallet)).certificate().certificateArn();
            try {
                Certificate described = dms.describeCertificates(request -> request
                                .filters(filter -> filter.name("certificate-arn").values(arn)))
                        .certificates().get(0);
                assertEquals(wallet, described.certificateWallet());
            } finally {
                dms.deleteCertificate(request -> request.certificateArn(arn));
            }

            DatabaseMigrationException invalid = assertThrows(DatabaseMigrationException.class,
                    () -> dms.importCertificate(request -> request
                            .certificateIdentifier(WALLET_ID)
                            .certificatePem("not a certificate")));
            assertEquals("InvalidCertificateFault", invalid.awsErrorDetails().errorCode());
        }
    }

    @Test
    void redshiftEndpointSettingsRoundTripAndPostgresToRedshiftWorkerRuns() {
        String suffix = "-" + System.nanoTime();
        Deque<Runnable> cleanup = new ArrayDeque<>();
        try (DatabaseMigrationClient dms = TestFixtures.databaseMigrationClient()) {
            try {
                String source = dms.createEndpoint(request -> request
                        .endpointIdentifier("sdk-pg-src" + suffix)
                        .endpointType(ReplicationEndpointTypeValue.SOURCE)
                        .engineName("postgres")
                        .serverName("missing-pg.example")
                        .port(5432)
                        .databaseName("appdb")
                        .username("master")
                        .password("secret"))
                        .endpoint().endpointArn();
                cleanup.push(() -> dms.deleteEndpoint(request -> request.endpointArn(source)));

                String roleArn = TestFixtures.arn("iam", callerAccountId(), "role/dms-redshift");
                String target = dms.createEndpoint(request -> request
                        .endpointIdentifier("sdk-rs-tgt" + suffix)
                        .endpointType(ReplicationEndpointTypeValue.TARGET)
                        .engineName("redshift")
                        .serverName("missing-dw.example")
                        .port(5439)
                        .databaseName("dev")
                        .username("admin")
                        .password("secret")
                        .redshiftSettings(settings -> settings
                                .bucketName("dms-stage-bucket")
                                .bucketFolder("compat")
                                .maxFileSize(1024)
                                .emptyAsNull(true)
                                .truncateColumns(true)
                                .trimBlanks(true)
                                .acceptAnyDate(true)
                                .dateFormat("YYYY-MM-DD")
                                .timeFormat("HH:MI:SS")
                                .serviceAccessRoleArn(roleArn)))
                        .endpoint().endpointArn();
                cleanup.push(() -> dms.deleteEndpoint(request -> request.endpointArn(target)));

                RedshiftSettings describedRedshift = dms.describeEndpoints(request -> request
                                .filters(filter -> filter.name("endpoint-arn").values(target)))
                        .endpoints().get(0).redshiftSettings();
                assertEquals("dms-stage-bucket", describedRedshift.bucketName());
                assertEquals("compat", describedRedshift.bucketFolder());
                assertEquals(1024, describedRedshift.maxFileSize());
                assertTrue(describedRedshift.emptyAsNull());
                assertTrue(describedRedshift.truncateColumns());
                assertTrue(describedRedshift.trimBlanks());
                assertTrue(describedRedshift.acceptAnyDate());
                assertEquals("YYYY-MM-DD", describedRedshift.dateFormat());
                assertEquals("HH:MI:SS", describedRedshift.timeFormat());
                assertEquals(roleArn, describedRedshift.serviceAccessRoleArn());

                String instance = dms.createReplicationInstance(request -> request
                        .replicationInstanceIdentifier("sdk-rs-inst" + suffix)
                        .replicationInstanceClass("dms.t3.micro"))
                        .replicationInstance().replicationInstanceArn();
                cleanup.push(() -> dms.deleteReplicationInstance(request -> request.replicationInstanceArn(instance)));

                String taskArn = dms.createReplicationTask(request -> request
                        .replicationTaskIdentifier("sdk-rs-task" + suffix)
                        .sourceEndpointArn(source)
                        .targetEndpointArn(target)
                        .replicationInstanceArn(instance)
                        .migrationType(MigrationTypeValue.FULL_LOAD)
                        .tableMappings("{\"rules\":[{\"rule-type\":\"selection\",\"rule-id\":\"1\","
                                + "\"rule-name\":\"1\",\"object-locator\":{\"schema-name\":\"public\","
                                + "\"table-name\":\"%\"},\"rule-action\":\"include\"}]}"))
                        .replicationTask().replicationTaskArn();
                cleanup.push(() -> dms.deleteReplicationTask(request -> request.replicationTaskArn(taskArn)));

                dms.startReplicationTask(request -> request
                        .replicationTaskArn(taskArn)
                        .startReplicationTaskType(StartReplicationTaskTypeValue.START_REPLICATION));

                long deadline = System.currentTimeMillis() + 15_000L;
                ReplicationTask task = null;
                while (System.currentTimeMillis() < deadline) {
                    task = dms.describeReplicationTasks(request -> request
                                    .filters(filter -> filter.name("replication-task-arn").values(taskArn)))
                            .replicationTasks().get(0);
                    if ("failed".equals(task.status()) || "stopped".equals(task.status())) {
                        break;
                    }
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                assertNotNull(task);
                assertEquals("failed", task.status());
                assertEquals("Stop Reason FATAL_ERROR", task.stopReason());
                assertNotNull(task.lastFailureMessage());
                assertFalse(task.lastFailureMessage().isBlank());
            } finally {
                while (!cleanup.isEmpty()) {
                    cleanup.pop().run();
                }
            }
        }
    }

    /**
     * DMS does not return the subnet group's ARN, so the tagging calls need it built the way the
     * Terraform provider builds it. Read the account from STS rather than hardcoding the default.
     */
    private static String callerAccountId() {
        try (StsClient sts = TestFixtures.stsClient()) {
            return sts.getCallerIdentity().account();
        }
    }

    private static Map<String, String> tagsOf(DatabaseMigrationClient dms, String arn) {
        return dms.listTagsForResource(request -> request.resourceArn(arn)).tagList().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static List<Subnet> twoSubnetsInOneVpcAcrossZones() {
        List<String> subnetIds = TestFixtures.defaultVpcSubnets();
        try (Ec2Client ec2 = TestFixtures.ec2Client()) {
            return ec2.describeSubnets(request -> request.subnetIds(subnetIds)).subnets();
        }
    }
}
