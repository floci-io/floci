package io.floci.aws.services.rds;

import com.github.dockerjava.api.exception.DockerException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerRejectedException;
import io.floci.aws.services.docdb.DocDbQueryHandler;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.neptune.NeptuneQueryHandler;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceScalingChanges;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbInstanceStatus;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import io.floci.aws.services.rds.model.DbProxyTarget;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import io.floci.aws.services.rds.model.DbSnapshot;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.aws.services.rds.model.EventSubscription;
import io.floci.aws.services.rds.model.ExportTask;
import io.floci.aws.services.rds.model.OptionGroup;
import io.floci.aws.services.rds.model.OptionGroupOption;
import io.floci.aws.services.rds.model.PointInTimeRestoreRequest;
import io.floci.aws.services.rds.model.RdsEvent;
import io.floci.aws.services.rds.model.ReadReplicaRequest;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies the XML format and Filters parsing in RdsQueryHandler.
 */
class RdsQueryHandlerTest {

    private RdsService service;
    private RdsExportTaskService exportTaskService;
    private RdsIntegrationService integrationService;
    private DocDbQueryHandler docDbHandler;
    private NeptuneQueryHandler neptuneHandler;
    private RdsQueryHandler handler;
    private final RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");

    @BeforeEach
    void setUp() {
        service = mock(RdsService.class);
        when(service.effectivePerformanceInsights(any())).thenAnswer(
                invocation -> RdsService.PerformanceInsightsSettings.forInstance(invocation.getArgument(0)));
        when(service.getDbCluster(any(), any())).thenAnswer(inv -> makeCluster(inv.getArgument(0)));
        when(service.setDbClusterRequestSettings(any(), any(), any(), any(), any()))
                .thenAnswer(inv -> makeCluster(inv.getArgument(0)));
        when(service.instanceCertificate(any())).thenReturn(
                new RdsService.InstanceCertificate("rds-ca-rsa2048-g1", Instant.parse("2061-05-25T23:34:57Z")));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig servicesConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.RdsServiceConfig rdsConfig = mock(EmulatorConfig.RdsServiceConfig.class);
        when(config.services()).thenReturn(servicesConfig);
        when(servicesConfig.rds()).thenReturn(rdsConfig);
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAvailabilityZone()).thenReturn("us-east-1c");
        docDbHandler = mock(DocDbQueryHandler.class);
        neptuneHandler = mock(NeptuneQueryHandler.class);
        exportTaskService = mock(RdsExportTaskService.class);
        integrationService = mock(RdsIntegrationService.class);
        handler = new RdsQueryHandler(service, exportTaskService, integrationService, config,
                regionResolver, docDbHandler, neptuneHandler);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeEvents", "DescribeDBClusterParameterGroups", "DescribeExportTasks"})
    void recordListingsValidatePageSizeBeforeReadingRecords(String action) {
        for (String invalid : List.of("19", "101", "not-a-number")) {
            MultivaluedMap<String, String> p = params();
            p.putSingle("MaxRecords", invalid);
            p.putSingle("Marker", "invalid-marker");
            Response response = handler.handle(action, p, "us-east-1");
            assertEquals(400, response.getStatus());
            String body = (String) response.getEntity();
            assertTrue(body.contains("<Code>InvalidParameterValue</Code>"), body);
            assertFalse(body.contains("Marker"), body);
            verifyNoInteractions(service, exportTaskService);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeEvents", "DescribeDBClusterParameterGroups", "DescribeExportTasks"})
    void recordListingsPageAndOmitTheTerminalMarker(String action) {
        List<RdsEvent> events = new ArrayList<>();
        List<DbClusterParameterGroup> groups = new ArrayList<>();
        List<ExportTask> exports = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            String name = "record-" + i;
            events.add(new RdsEvent(name, name, "db-cluster", "created", List.of("creation"),
                    Instant.parse("2026-11-01T00:00:00Z"), "arn:aws:rds:us-east-1:000000000000:cluster:" + name));
            DbClusterParameterGroup group = new DbClusterParameterGroup();
            group.setDbClusterParameterGroupName(name);
            groups.add(group);
            exports.add(exportTask(name, ExportTask.STATUS_COMPLETE));
        }
        when(service.describeEvents("us-east-1", null, "db-cluster", null, null, null)).thenReturn(events);
        when(service.listDbClusterParameterGroups(null, "us-east-1")).thenReturn(groups);
        when(exportTaskService.describeExportTasks(eq(null), eq(null), eq(null), any(), eq("us-east-1")))
                .thenReturn(exports);
        String itemTag = switch (action) {
            case "DescribeEvents" -> "Event";
            case "DescribeDBClusterParameterGroups" -> "DBClusterParameterGroup";
            default -> "ExportTask";
        };
        MultivaluedMap<String, String> p = params();
        p.putSingle("MaxRecords", "20");
        if ("DescribeEvents".equals(action)) {
            p.putSingle("SourceType", "db-cluster");
        }
        Response first = handler.handle(action, p, "us-east-1");
        assertEquals(200, first.getStatus());
        String firstBody = (String) first.getEntity();
        assertEquals(20, firstBody.split("<" + itemTag + ">", -1).length - 1, firstBody);
        assertTrue(firstBody.contains("<Marker>20</Marker>"), firstBody);
        p.putSingle("Marker", "20");
        Response last = handler.handle(action, p, "us-east-1");
        assertEquals(200, last.getStatus());
        String lastBody = (String) last.getEntity();
        assertEquals(5, lastBody.split("<" + itemTag + ">", -1).length - 1, lastBody);
        assertFalse(lastBody.contains("<Marker>"), lastBody);
        p.putSingle("Marker", "999");
        String emptyBody = (String) handler.handle(action, p, "us-east-1").getEntity();
        assertEquals(0, emptyBody.split("<" + itemTag + ">", -1).length - 1, emptyBody);
        assertFalse(emptyBody.contains("<Marker>"), emptyBody);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateEventSubscription", "ModifyEventSubscription"})
    void eventSubscriptionEnabledRejectsMalformedValuesBeforeServiceCalls(String action) {
        for (String invalid : List.of("yes", "", " true ")) {
            MultivaluedMap<String, String> p = params();
            p.putSingle("SubscriptionName", "events");
            p.putSingle("SnsTopicArn", "arn:aws:sns:us-east-1:000000000000:events");
            p.putSingle("Enabled", invalid);
            Response response = handler.handle(action, p, "us-east-1");
            assertEquals(400, response.getStatus());
            String body = (String) response.getEntity();
            assertTrue(body.contains("<Code>InvalidParameterValue</Code>"));
            assertTrue(body.contains("Enabled must be true or false."));
            verifyNoInteractions(service);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void createEventSubscriptionEnabledPreservesValuesAndOmission(String value) {
        Boolean expected = value == null ? null : Boolean.valueOf(value);
        when(service.createEventSubscription(eq("us-east-1"), eq("events"), isNull(), isNull(),
                anyList(), anyList(), eq(expected), anyMap())).thenReturn(new EventSubscription());
        MultivaluedMap<String, String> p = params();
        p.putSingle("SubscriptionName", "events");
        if (value != null) {
            p.putSingle("Enabled", value);
        }
        assertEquals(200, handler.handle("CreateEventSubscription", p, "us-east-1").getStatus());
        verify(service).createEventSubscription(eq("us-east-1"), eq("events"), isNull(), isNull(),
                anyList(), anyList(), eq(expected), anyMap());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void modifyEventSubscriptionEnabledPreservesValuesAndOmission(String value) {
        Boolean expected = value == null ? null : Boolean.valueOf(value);
        when(service.modifyEventSubscription(eq("us-east-1"), eq("events"), isNull(), isNull(),
                anyList(), eq(expected))).thenReturn(new EventSubscription());
        MultivaluedMap<String, String> p = params();
        p.putSingle("SubscriptionName", "events");
        if (value != null) {
            p.putSingle("Enabled", value);
        }
        assertEquals(200, handler.handle("ModifyEventSubscription", p, "us-east-1").getStatus());
        verify(service).modifyEventSubscription(eq("us-east-1"), eq("events"), isNull(), isNull(),
                anyList(), eq(expected));
    }

    @ParameterizedTest
    @CsvSource({
            "ResetDBParameterGroup, DBParameterGroupName",
            "ResetDBClusterParameterGroup, DBClusterParameterGroupName"
    })
    void parameterResetRejectsMalformedBooleanBeforeServiceCalls(String action, String nameParameter) {
        DbParameterGroup instanceGroup = new DbParameterGroup();
        instanceGroup.setDbParameterGroupName("custom-group");
        DbClusterParameterGroup clusterGroup = new DbClusterParameterGroup();
        clusterGroup.setDbClusterParameterGroupName("custom-group");
        when(service.resetDbParameterGroup(any(), anyBoolean(), anyList(), any())).thenReturn(instanceGroup);
        when(service.resetDbClusterParameterGroup(any(), anyBoolean(), anyList(), any())).thenReturn(clusterGroup);
        for (String invalid : List.of("yes", "", "1", "0", " true", "false ", "not-a-boolean")) {
            MultivaluedMap<String, String> p = params();
            p.putSingle(nameParameter, "custom-group");
            p.putSingle("ResetAllParameters", invalid);
            p.putSingle("Parameters.Parameter.1.ParameterName", "max_connections");

            Response response = handler.handle(action, p, "us-west-2");

            assertEquals(400, response.getStatus(), action + ": " + invalid);
            String body = (String) response.getEntity();
            assertTrue(body.contains("<Code>InvalidParameterValue</Code>"));
            assertTrue(body.contains("ResetAllParameters must be true or false."));
            verifyNoInteractions(service);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void parameterResetPreservesBooleanValuesAndOmission(String value) {
        boolean resetAll = Boolean.parseBoolean(value);
        DbParameterGroup instanceGroup = new DbParameterGroup();
        instanceGroup.setDbParameterGroupName("custom-group");
        DbClusterParameterGroup clusterGroup = new DbClusterParameterGroup();
        clusterGroup.setDbClusterParameterGroupName("custom-group");
        List<String> names = resetAll ? List.of() : List.of("max_connections");
        when(service.resetDbParameterGroup("custom-group", resetAll, names, "us-west-2"))
                .thenReturn(instanceGroup);
        when(service.resetDbClusterParameterGroup("custom-group", resetAll, names, "us-west-2"))
                .thenReturn(clusterGroup);
        for (String nameParameter : List.of("DBParameterGroupName", "DBClusterParameterGroupName")) {
            String action = nameParameter.equals("DBParameterGroupName")
                    ? "ResetDBParameterGroup" : "ResetDBClusterParameterGroup";
            MultivaluedMap<String, String> p = params();
            p.putSingle(nameParameter, "custom-group");
            if (value != null) {
                p.putSingle("ResetAllParameters", value);
            }
            if (!resetAll) {
                p.putSingle("Parameters.Parameter.1.ParameterName", "max_connections");
            }

            Response response = handler.handle(action, p, "us-west-2");

            assertEquals(200, response.getStatus());
            assertTrue(((String) response.getEntity()).contains("<" + nameParameter
                    + ">custom-group</" + nameParameter + ">"));
        }
        verify(service).resetDbParameterGroup("custom-group", resetAll, names, "us-west-2");
        verify(service).resetDbClusterParameterGroup("custom-group", resetAll, names, "us-west-2");
    }

    @ParameterizedTest
    @CsvSource({
            "CreateDBInstance, MultiAZ",
            "CreateDBInstance, EnableIAMDatabaseAuthentication",
            "CreateDBInstance, ManageMasterUserPassword",
            "CreateDBInstance, StorageEncrypted",
            "CreateDBInstance, CopyTagsToSnapshot",
            "CreateDBInstance, EnablePerformanceInsights",
            "ModifyDBInstance, MultiAZ",
            "ModifyDBInstance, ManageMasterUserPassword",
            "ModifyDBInstance, EnableIAMDatabaseAuthentication",
            "ModifyDBInstance, CopyTagsToSnapshot",
            "ModifyDBInstance, EnablePerformanceInsights"
    })
    void instanceBooleanFlagsRejectMalformedValuesBeforeServiceCalls(String action, String parameter) {
        for (String invalid : List.of("yes", "", "not-a-boolean")) {
            MultivaluedMap<String, String> p = params();
            p.putSingle("DBInstanceIdentifier", "mydb");
            p.putSingle("Engine", "postgres");
            p.putSingle(parameter, invalid);

            Response response = handler.handle(action, p);

            assertEquals(400, response.getStatus());
            String body = (String) response.getEntity();
            assertTrue(body.contains("<Code>InvalidParameterValue</Code>"));
            assertTrue(body.contains(parameter + " must be true or false."));
            verifyNoInteractions(service);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void createInstanceBooleanFlagsPreserveValuesAndDefaults(String value) {
        boolean enabled = Boolean.parseBoolean(value);
        Boolean setting = value == null ? null : enabled;
        ArgumentCaptor<DbInstanceSettings> settings = ArgumentCaptor.forClass(DbInstanceSettings.class);
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                isNull(), isNull(), isNull(), eq("db.t3.micro"), eq(20), eq(enabled),
                isNull(), isNull(), isNull(), isNull(), eq(enabled), eq(enabled), isNull(),
                eq(Map.of()), eq(List.of()), isNull(), isNull(), eq(true), settings.capture(),
                isNull(), isNull(), isNull())).thenReturn(makeInstance("mydb"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("Engine", "postgres");
        if (value != null) {
            for (String name : List.of("MultiAZ", "EnableIAMDatabaseAuthentication", "ManageMasterUserPassword",
                    "StorageEncrypted", "CopyTagsToSnapshot", "EnablePerformanceInsights")) {
                p.putSingle(name, value);
            }
        }

        assertEquals(200, handler.handle("CreateDBInstance", p).getStatus());
        assertEquals(setting, settings.getValue().storageEncrypted());
        assertEquals(setting, settings.getValue().copyTagsToSnapshot());
        assertEquals(setting, settings.getValue().performanceInsightsEnabled());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void modifyInstanceBooleanFlagsPreserveValuesAndOmission(String value) {
        Boolean enabled = value == null ? null : Boolean.parseBoolean(value);
        ArgumentCaptor<DbInstanceSettings> settings = ArgumentCaptor.forClass(DbInstanceSettings.class);
        when(service.modifyDbInstance(eq("mydb"), isNull(), eq(enabled), isNull(), any(), isNull(), any(),
                isNull(), settings.capture(), isNull(), any(DbInstanceScalingChanges.class), isNull(), isNull()))
                .thenReturn(makeInstance("mydb"));
        when(service.getDbInstance(eq("mydb"), any())).thenReturn(makeInstance("mydb"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        // Encryption is not a ModifyDBInstance request member and remains ignored.
        p.putSingle("StorageEncrypted", "yes");
        if (value != null) {
            for (String name : List.of("MultiAZ", "ManageMasterUserPassword", "EnableIAMDatabaseAuthentication",
                    "CopyTagsToSnapshot", "EnablePerformanceInsights")) {
                p.putSingle(name, value);
            }
        }

        assertEquals(200, handler.handle("ModifyDBInstance", p).getStatus());
        assertNull(settings.getValue().storageEncrypted());
        assertEquals(enabled, settings.getValue().copyTagsToSnapshot());
        assertEquals(enabled, settings.getValue().performanceInsightsEnabled());
    }

    /** Each action that takes CACertificateIdentifier hands it to the service as sent. */
    @Test
    void caCertificateIdentifierReachesTheServiceFromEveryActionThatTakesIt() {
        ArgumentCaptor<DbInstanceSettings> created = ArgumentCaptor.forClass(DbInstanceSettings.class);
        when(service.beginCreateDbInstance(eq("mydb"), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean(),
                any(), any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), any(), any(), any(),
                anyBoolean(), created.capture(), any(), any(), any())).thenReturn(makeInstance("mydb"));
        ArgumentCaptor<DbInstanceSettings> modified = ArgumentCaptor.forClass(DbInstanceSettings.class);
        when(service.modifyDbInstance(eq("mydb"), any(), any(), any(), any(), any(), any(), any(),
                modified.capture(), any(), any(DbInstanceScalingChanges.class), any(), any()))
                .thenReturn(makeInstance("mydb"));
        when(service.restoreDbInstanceFromDbSnapshot(any(), any(), any(), any(), anyBoolean(), any(), any(), any(),
                any(), any(), any(), any(), eq("rds-ca-ecc384-g1"), any(), any())).thenReturn(makeInstance("restored"));
        ArgumentCaptor<ReadReplicaRequest> replica = ArgumentCaptor.forClass(ReadReplicaRequest.class);
        when(service.createDbInstanceReadReplica(replica.capture(), any())).thenReturn(makeInstance("replica"));
        ArgumentCaptor<PointInTimeRestoreRequest> pitr = ArgumentCaptor.forClass(PointInTimeRestoreRequest.class);
        when(service.restoreDbInstanceToPointInTime(pitr.capture(), any())).thenReturn(makeInstance("pitr"));

        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("Engine", "postgres");
        p.putSingle("CACertificateIdentifier", "rds-ca-rsa4096-g1");
        assertEquals(200, handler.handle("CreateDBInstance", p).getStatus());
        assertEquals("rds-ca-rsa4096-g1", created.getValue().caCertificateIdentifier());
        p.putSingle("CACertificateIdentifier", "rds-ca-rsa2048-g1");
        assertEquals(200, handler.handle("ModifyDBInstance", p).getStatus());
        assertEquals("rds-ca-rsa2048-g1", modified.getValue().caCertificateIdentifier());

        p.putSingle("DBSnapshotIdentifier", "snap");
        p.putSingle("CACertificateIdentifier", "rds-ca-ecc384-g1");
        assertEquals(200, handler.handle("RestoreDBInstanceFromDBSnapshot", p).getStatus());
        p.putSingle("SourceDBInstanceIdentifier", "source");
        assertEquals(200, handler.handle("CreateDBInstanceReadReplica", p).getStatus());
        assertEquals("rds-ca-ecc384-g1", replica.getValue().caCertificateIdentifier());
        p.putSingle("TargetDBInstanceIdentifier", "pitr");
        p.putSingle("UseLatestRestorableTime", "true");
        assertEquals(200, handler.handle("RestoreDBInstanceToPointInTime", p).getStatus());
        assertEquals("rds-ca-ecc384-g1", pitr.getValue().caCertificateIdentifier());
    }

    @Test
    void invalidAutoMinorVersionUpgradeIsRejectedBeforeCreateOrModify() {
        for (String action : List.of("CreateDBInstance", "ModifyDBInstance")) {
            MultivaluedMap<String, String> p = params();
            p.putSingle("DBInstanceIdentifier", "invalid-boolean");
            p.putSingle("Engine", "postgres");
            p.putSingle("MasterUsername", "admin");
            p.putSingle("MasterUserPassword", "password");
            p.putSingle("AutoMinorVersionUpgrade", "invalid");

            Response response = handler.handle(action, p);

            assertEquals(400, response.getStatus());
            assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
            assertTrue(((String) response.getEntity()).contains("AutoMinorVersionUpgrade must be true or false."));
            verifyNoInteractions(service);
        }
    }

    @Test
    void describeEvents_reconcilesOnlyTheRequestedDbInstance() {
        DbInstance requested = makeInstance("requested");
        when(service.listDbInstances("requested", null)).thenReturn(List.of(requested));
        when(service.describeEvents(null, "requested", "db-instance", null, null, null))
                .thenReturn(List.of());
        MultivaluedMap<String, String> p = params();
        p.add("SourceIdentifier", "requested");
        p.add("SourceType", "db-instance");

        Response response = handler.handle("DescribeEvents", p);

        assertEquals(200, response.getStatus());
        verify(service).listDbInstances("requested", null);
        verify(service).refreshDbInstanceRuntimeHealth(requested);
        verify(service, never()).listDbInstances(null, null);
    }

    @Test
    void describeEvents_doesNotReconcileInstancesForAnotherSourceType() {
        when(service.describeEvents(null, "cluster", "db-cluster", null, null, null))
                .thenReturn(List.of());
        MultivaluedMap<String, String> p = params();
        p.add("SourceIdentifier", "cluster");
        p.add("SourceType", "db-cluster");

        Response response = handler.handle("DescribeEvents", p);

        assertEquals(200, response.getStatus());
        verify(service, never()).listDbInstances(any(), any());
        verify(service, never()).refreshDbInstanceRuntimeHealth(any());
    }

    // ──────────────────────────── DBInstances XML tag ────────────────────────────

    @Test
    void describeDbInstances_usesDBInstanceTag() {
        DbInstance instance = makeInstance("mydb");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBInstance>"), "Expected <DBInstance> element in response");
        assertFalse(body.contains("<member><DBInstanceIdentifier>"), "Did not expect <member> wrapping DBInstance");
    }

    @Test
    void describeDbInstances_anInstanceWithNoZoneReportsTheDefaultZoneOfItsRegion() {
        DbInstance elsewhere = makeInstance("elsewhere");
        elsewhere.setDbInstanceArn("arn:aws:rds:eu-west-1:000000000000:db:elsewhere");
        DbInstance china = makeInstance("china");
        china.setDbInstanceArn("arn:aws-cn:rds:cn-north-1:000000000000:db:china");
        DbInstance home = makeInstance("home");
        home.setDbInstanceArn("arn:aws:rds:us-east-1:000000000000:db:home");
        DbInstance stored = makeInstance("stored-without-arn");

        assertEquals("eu-west-1a", describedZone(elsewhere));
        assertEquals("cn-north-1a", describedZone(china));
        // The configured zone describes the configured default Region, and a record with no ARN is in it.
        assertEquals("us-east-1c", describedZone(home));
        assertEquals("us-east-1c", describedZone(stored));
    }

    private String describedZone(DbInstance instance) {
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));
        String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();
        String open = "<AvailabilityZone>";
        int start = body.indexOf(open) + open.length();
        assertEquals("<Name>" + body.substring(start, body.indexOf("</AvailabilityZone>")) + "</Name>",
                body.substring(body.indexOf("<Name>"), body.indexOf("</Name>") + "</Name>".length()), body);
        return body.substring(start, body.indexOf("</AvailabilityZone>"));
    }

    @Test
    void describeDbInstances_standardStorageReportsZeroThroughput() {
        // The API refuses StorageType=standard, so only a stored record can carry it.
        DbInstance instance = makeInstance("std");
        instance.setStorageType("standard");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();

        assertTrue(body.contains("<StorageThroughput>0</StorageThroughput>"), body);
    }

    @Test
    void describeDbInstances_oracleGp3BaselineStepsUpAt200GiB() {
        // Floci cannot create an Oracle instance, so the Oracle threshold is reachable only from here.
        // An upper-case identifier on a stored record must still read as SQL Server (always the lower tier).
        for (int[] row : new int[][] {{200, 12000, 500}, {199, 3000, 125}, {500, 3000, 125}}) {
            DbInstance instance = makeInstance("ora");
            instance.setEngineIdentifier(row[0] == 500 ? "SQLSERVER-SE" : "oracle-ee");
            instance.setStorageType("gp3");
            instance.setAllocatedStorage(row[0]);
            when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

            String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();

            assertTrue(body.contains("<Iops>" + row[1] + "</Iops>"), body);
            assertTrue(body.contains("<StorageThroughput>" + row[2] + "</StorageThroughput>"), body);
        }
    }

    @Test
    void describeDbInstances_reportsTheStandbyZoneOfAMultiAzInstance() {
        // No request field sets the standby zone: RDS picks a second zone from the DB subnet group,
        // and Terraform's aws_db_instance reads the answer back as drift when it is absent.
        DbInstance instance = makeInstance("multiaz");
        instance.setMultiAz(true);
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));
        when(service.standbyAvailabilityZone(instance)).thenReturn("us-east-1b");

        String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();

        assertTrue(body.contains("<SecondaryAvailabilityZone>us-east-1b</SecondaryAvailabilityZone>"), body);
    }

    @Test
    void describeDbInstances_reportsNoStandbyZoneForAClusterMember() {
        // A cluster member reports MultiAZ for the cluster, but the cluster owns the zone pairing.
        DbInstance instance = makeInstance("clustermember");
        instance.setAvailabilityZone("us-east-1a");
        instance.setMultiAz(true);
        instance.setDbClusterIdentifier("cluster-multiaz");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());
        String body = (String) response.getEntity();

        assertEquals(200, response.getStatus(), body);
        assertTrue(body.contains("<DBInstanceIdentifier>clustermember</DBInstanceIdentifier>"), body);

        assertFalse(body.contains("SecondaryAvailabilityZone"), body);
    }

    @Test
    void describeDbInstances_reportsNoStandbyZoneWithoutMultiAz() {
        DbInstance instance = makeInstance("singleaz");
        instance.setAvailabilityZone("us-east-1a");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());
        String body = (String) response.getEntity();

        assertEquals(200, response.getStatus(), body);
        assertTrue(body.contains("<DBInstanceIdentifier>singleaz</DBInstanceIdentifier>"), body);

        assertFalse(body.contains("SecondaryAvailabilityZone"), body);
    }

    @Test
    void describeDbInstances_echoesPubliclyAccessible() {
        // AWS returns the requested value; a hard-coded false read back as drift for any client
        // that persists it (Terraform's aws_db_instance re-issued ModifyDBInstance every apply).
        DbInstance instance = makeInstance("mydb");
        instance.setPubliclyAccessible(true);
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();

        assertTrue(body.contains("<PubliclyAccessible>true</PubliclyAccessible>"), body);
    }

    @Test
    void describeDbInstances_showsAnInstanceThatKeepsNoGroupsOnItsVpcsDefaultGroup() {
        DbInstance own = makeInstance("own");
        own.setVpcSecurityGroupIds(List.of("sg-own"));
        DbInstance member = makeInstance("member");
        DbInstance vpcGone = makeInstance("vpc-gone");
        when(service.listDbInstances(null, null)).thenReturn(List.of(own, member, vpcGone));
        when(service.defaultVpcSecurityGroupIds(member)).thenReturn(List.of("sg-vpc-default"));

        String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();

        assertTrue(body.contains("<VpcSecurityGroupId>sg-own</VpcSecurityGroupId>"), body);
        assertTrue(body.contains("<VpcSecurityGroupId>sg-vpc-default</VpcSecurityGroupId>"), body);
        assertTrue(body.contains("<VpcSecurityGroupId>sg-00000000</VpcSecurityGroupId>"), body);
        verify(service, never()).defaultVpcSecurityGroupIds(own);
    }

    @Test
    void describeDbInstances_reportsIncompatibleParametersWhenTheDatabaseRefusedItsGroup() {
        DbInstance refused = makeInstance("refused");
        DbInstance rebooting = makeInstance("rebooting");
        rebooting.setStatus(DbInstanceStatus.REBOOTING);
        when(service.listDbInstances(null, null)).thenReturn(List.of(refused, rebooting));
        when(service.databaseRefusedParameterGroup(any())).thenReturn(true);

        String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();

        assertTrue(body.contains("<DBInstanceStatus>incompatible-parameters</DBInstanceStatus>"), body);
        assertTrue(body.contains("<DBInstanceStatus>rebooting</DBInstanceStatus>"), body);
    }

    @Test
    void describeDbClusters_namesOnlyADefaultClusterParameterGroupThatCanBeDescribed() {
        DbCluster postgres = makeCluster("postgres-cluster");
        postgres.setEngineIdentifier("postgres");
        DbCluster mariadb = makeCluster("mariadb-cluster");
        mariadb.setEngineIdentifier("mariadb");
        mariadb.setEngine(DatabaseEngine.MARIADB);
        mariadb.setEngineVersion("10.11");
        DbCluster named = makeCluster("named-cluster");
        named.setParameterGroupName("app-cluster-params");
        when(service.listDbClusters(null, null)).thenReturn(List.of(postgres, mariadb, named));
        when(service.expectedClusterParameterGroupFamily("postgres", "15")).thenReturn("postgres15");
        when(service.expectedClusterParameterGroupFamily("mariadb", "10.11")).thenReturn("mariadb10.11");
        when(service.isManagedClusterParameterGroup("default.postgres15")).thenReturn(true);

        String body = (String) handler.handle("DescribeDBClusters", params()).getEntity();

        assertTrue(body.contains("<DBClusterParameterGroup>default.postgres15</DBClusterParameterGroup>"), body);
        assertTrue(body.contains("<DBClusterParameterGroup>app-cluster-params</DBClusterParameterGroup>"), body);
        assertFalse(body.contains("default.mariadb10.11"), body);
    }

    @Test
    void modifyDbInstance_forwardsPubliclyAccessible() {
        when(service.modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), any(), isNull(), any(),
                isNull(), any(DbInstanceSettings.class), eq(true), any(DbInstanceScalingChanges.class), isNull(), isNull()))
                .thenReturn(makeInstance("mydb"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("PubliclyAccessible", "true");

        handler.handle("ModifyDBInstance", p);

        verify(service).modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), any(), isNull(), any(),
                isNull(), any(DbInstanceSettings.class), eq(true), any(DbInstanceScalingChanges.class), isNull(), isNull());
    }

    @Test
    void modifyDbInstance_rejectsMalformedPubliclyAccessible() {
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("PubliclyAccessible", "maybe");

        Response response = handler.handle("ModifyDBInstance", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
        verify(service, never()).modifyDbInstance(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void createDbInstance_rejectsMalformedPubliclyAccessible() {
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("Engine", "postgres");
        p.putSingle("PubliclyAccessible", "yes");

        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
    }

    @Test
    void modifyDbInstance_forwardsDeletionProtection() {
        when(service.modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), any(), isNull(), any(),
                isNull(), any(DbInstanceSettings.class), isNull(), any(DbInstanceScalingChanges.class), eq(true), isNull()))
                .thenReturn(makeInstance("mydb"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("DeletionProtection", "true");

        handler.handle("ModifyDBInstance", p);

        verify(service).modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), any(), isNull(), any(),
                isNull(), any(DbInstanceSettings.class), isNull(), any(DbInstanceScalingChanges.class), eq(true), isNull());
    }

    @Test
    void modifyDbInstance_forwardsDbParameterGroupName() {
        when(service.modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), any(), isNull(), any(),
                isNull(), any(DbInstanceSettings.class), isNull(), any(DbInstanceScalingChanges.class), isNull(),
                eq("app-params")))
                .thenReturn(makeInstance("mydb"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("DBParameterGroupName", "app-params");

        assertEquals(200, handler.handle("ModifyDBInstance", p).getStatus());

        verify(service).modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), any(), isNull(), any(),
                isNull(), any(DbInstanceSettings.class), isNull(), any(DbInstanceScalingChanges.class), isNull(),
                eq("app-params"));
    }

    @Test
    void modifyDbCluster_forwardsDbClusterParameterGroupName() {
        when(service.modifyDbCluster(eq("mycluster"), isNull(), isNull(),
                isNull(), isNull(), isNull(), isNull(), isNull(), eq("app-cluster-params"), eq(false), eq(false), any()))
                .thenReturn(makeCluster("mycluster"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBClusterIdentifier", "mycluster");
        p.putSingle("DBClusterParameterGroupName", "app-cluster-params");

        assertEquals(200, handler.handle("ModifyDBCluster", p).getStatus());

        verify(service).modifyDbCluster(eq("mycluster"), isNull(), isNull(),
                isNull(), isNull(), isNull(), isNull(), isNull(), eq("app-cluster-params"), eq(false), eq(false), any());
    }

    @Test
    void modifyDbInstance_rejectsMalformedDeletionProtection() {
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("DeletionProtection", "maybe");

        Response response = handler.handle("ModifyDBInstance", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
        verify(service, never()).modifyDbInstance(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void createDbInstance_forwardsDeletionProtection() {
        DbInstance instance = makeInstance("mydb");
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq(null), eq(null), eq(null), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq(null), eq(null), eq(null), eq(false), eq(false), eq(null),
                any(), any(), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), eq(true)))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("Engine", "postgres");
        p.putSingle("DeletionProtection", "true");

        handler.handle("CreateDBInstance", p);

        verify(service).beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq(null), eq(null), eq(null), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq(null), eq(null), eq(null), eq(false), eq(false), eq(null),
                any(), any(), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), eq(true));
    }

    @Test
    void createDbInstance_rejectsMalformedDeletionProtection() {
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "mydb");
        p.putSingle("Engine", "postgres");
        p.putSingle("DeletionProtection", "yes");

        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
    }

    @Test
    void deleteDbInstance_refusesProtectedInstance() {
        when(service.getDbInstance("mydb", null)).thenReturn(makeInstance("mydb"));
        doThrow(new AwsException("InvalidParameterCombination",
                "Cannot delete protected DB Instance, please disable deletion protection and try again.", 400))
                .when(service).deleteDbInstance("mydb", null, true);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        Response response = handler.handle("DeleteDBInstance", p);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>InvalidParameterCombination</Code>"), body);
        assertTrue(body.contains("Cannot delete protected DB Instance, please disable deletion protection and try again."), body);
    }

    @Test
    void describeDbInstances_includesDbParameterGroupAttachment() {
        DbInstance instance = makeInstance("mydb");
        instance.setParameterGroupName("postgres18");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBParameterGroups>"));
        assertTrue(body.contains("<DBParameterGroupName>postgres18</DBParameterGroupName>"));
        assertTrue(body.contains("<ParameterApplyStatus>in-sync</ParameterApplyStatus>"));
    }

    @Test
    void describeDbInstances_reportsDefaultDbParameterGroupWhenUnattached() {
        DbInstance instance = makeInstance("mydb");
        instance.setEngineVersion("16.3");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBParameterGroups>"));
        assertTrue(body.contains("<DBParameterGroupName>default.postgres16</DBParameterGroupName>"));
        assertTrue(body.contains("<ParameterApplyStatus>in-sync</ParameterApplyStatus>"));
    }

    @Test
    void describeDbInstances_defaultParameterGroupOfABareMysqlMajorIsOneThatResolves() {
        DbInstance instance = makeInstance("mydb");
        instance.setEngine(DatabaseEngine.MYSQL);
        instance.setEngineIdentifier("mysql");
        instance.setEngineVersion("8");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBParameterGroupName>default.mysql8.0</DBParameterGroupName>"), body);
    }

    @Test
    void describeDbInstances_defaultParameterGroupOfABareMariadbMajorIsOneThatResolves() {
        DbInstance instance = makeInstance("mydb");
        instance.setEngine(DatabaseEngine.MARIADB);
        instance.setEngineIdentifier("mariadb");
        instance.setEngineVersion("11");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        assertTrue(((String) response.getEntity()).contains("<DBParameterGroupName>default.mariadb11.2</DBParameterGroupName>"));
    }

    @Test
    void describeDbInstances_defaultParameterGroupNameUsesHyphenAndMajorOnlyForAuroraPostgresql() {
        DbInstance instance = makeInstance("aurora-pg");
        instance.setEngine(DatabaseEngine.POSTGRES);
        instance.setEngineIdentifier("aurora-postgresql");
        instance.setEngineVersion("16.3");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBParameterGroupName>default.aurora-postgresql16</DBParameterGroupName>"),
                "Expected hyphenated aurora-postgresql with major-only version, got: " + body);
        assertFalse(body.contains("aurora_postgresql"), "Parameter group name must not contain underscores");
    }

    @Test
    void describeDbInstances_defaultParameterGroupNameUsesMajorMinorForAuroraMysql() {
        DbInstance instance = makeInstance("aurora-my");
        instance.setEngine(DatabaseEngine.MYSQL);
        instance.setEngineIdentifier("aurora-mysql");
        instance.setEngineVersion("8.0.36");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBParameterGroupName>default.aurora-mysql8.0</DBParameterGroupName>"),
                "AWS uses major.minor for the MySQL family, got: " + body);
    }

    @Test
    void describeDbInstances_defaultParameterGroupNameUsesTheAwsFamilyForHyphenatedEngines() {
        String[][] cases = {
                {"oracle-ee", "19.0.0.0.ru-2024-07.rur-2024-07.r1", "default.oracle-ee-19"},
                {"custom-oracle-ee", "19.0.0.0.ru-2024-07.rur-2024-07.r1", "default.custom-oracle-ee-19"},
                {"sqlserver-se", "15.00.4073.23.v1", "default.sqlserver-se-15.0"},
                {"sqlserver-ee", "16.00.4120.1.v1", "default.sqlserver-ee-16.0"},
                {"custom-sqlserver-se", "15.00.4073.23.v1", "default.custom-sqlserver-se-15.0"},
                {"custom-sqlserver-ee", "16.00.4120.1.v1", "default.custom-sqlserver-ee-16.0"},
                {"db2-ae", "11.5.9.0.sb00000000.r1", "default.db2-ae-11.5"}};
        for (String[] c : cases) {
            DbInstance instance = makeInstance("hyphenated");
            instance.setEngineIdentifier(c[0]);
            instance.setEngineVersion(c[1]);
            when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

            String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();

            assertTrue(body.contains("<DBParameterGroupName>" + c[2] + "</DBParameterGroupName>"),
                    c[0] + " expected " + c[2] + ", got: " + body);
        }
    }

    @Test
    void describeDbInstances_filterByDirectIdentifier() {
        DbInstance instance = makeInstance("mydb");
        when(service.listDbInstances("mydb", null)).thenReturn(List.of(instance));

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        handler.handle("DescribeDBInstances", p);

        verify(service).listDbInstances("mydb", null);
    }

    @Test
    void describeDbInstances_filterByFiltersParam() {
        DbInstance instance = makeInstance("mydb");
        when(service.listDbInstances("mydb", null)).thenReturn(List.of(instance));

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "db-instance-id");
        p.add("Filters.Filter.1.Values.Value.1", "mydb");
        handler.handle("DescribeDBInstances", p);

        verify(service).listDbInstances("mydb", null);
    }

    @Test
    void describeDbInstances_filterByDbiResourceId() {
        DbInstance instance = makeInstance("mydb");
        instance.setDbiResourceId("db-RESOURCE123");
        when(service.listDbInstancesByDbiResourceIds(
                List.of("db-RESOURCE123", "db-RESOURCE456"), null))
                .thenReturn(List.of(instance));

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "dbi-resource-id");
        p.add("Filters.Filter.1.Values.Value.1", "db-RESOURCE123");
        p.add("Filters.Filter.1.Values.Value.2", "db-RESOURCE456");
        Response response = handler.handle("DescribeDBInstances", p);

        verify(service).listDbInstancesByDbiResourceIds(
                List.of("db-RESOURCE123", "db-RESOURCE456"), null);
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBInstanceIdentifier>mydb</DBInstanceIdentifier>"));
    }

    @Test
    void describeDbInstances_filterByDbClusterId_keepsOnlyThatClustersInstances() {
        DbInstance writer = makeInstance("c1-writer");
        writer.setDbClusterIdentifier("c1");
        DbInstance other = makeInstance("c2-writer");
        other.setDbClusterIdentifier("c2");
        DbInstance standalone = makeInstance("standalone");
        when(service.listDbInstances(null, null)).thenReturn(List.of(writer, other, standalone));

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "db-cluster-id");
        p.add("Filters.Filter.1.Values.Value.1", "c1");
        String body = (String) handler.handle("DescribeDBInstances", p).getEntity();

        assertTrue(body.contains("<DBInstanceIdentifier>c1-writer</DBInstanceIdentifier>"));
        assertFalse(body.contains("c2-writer"), "an instance of another cluster must not be listed");
        assertFalse(body.contains("standalone"), "an instance outside any cluster must not be listed");
    }

    @Test
    void describeDbInstances_filterByDbClusterId_acceptsAClusterArnAndSeveralValues() {
        DbInstance first = makeInstance("c1-writer");
        first.setDbClusterIdentifier("c1");
        DbInstance second = makeInstance("c2-writer");
        second.setDbClusterIdentifier("C2");
        DbInstance third = makeInstance("c3-writer");
        third.setDbClusterIdentifier("c3");
        when(service.listDbInstances(null, null)).thenReturn(List.of(first, second, third));

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "db-cluster-id");
        p.add("Filters.Filter.1.Values.Value.1", "arn:aws:rds:us-east-1:000000000000:cluster:c1");
        p.add("Filters.Filter.1.Values.Value.2", "c2");
        String body = (String) handler.handle("DescribeDBInstances", p).getEntity();

        assertTrue(body.contains("<DBInstanceIdentifier>c1-writer</DBInstanceIdentifier>"));
        assertTrue(body.contains("<DBInstanceIdentifier>c2-writer</DBInstanceIdentifier>"),
                "the identifier is matched without regard to case");
        assertFalse(body.contains("c3-writer"));
    }

    @Test
    void describeDbInstances_filterByDbClusterIdAndInstanceId_appliesBoth() {
        DbInstance writer = makeInstance("c1-writer");
        writer.setDbClusterIdentifier("c1");
        when(service.listDbInstances("c1-writer", null)).thenReturn(List.of(writer));

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "db-instance-id");
        p.add("Filters.Filter.1.Values.Value.1", "c1-writer");
        p.add("Filters.Filter.2.Name", "db-cluster-id");
        p.add("Filters.Filter.2.Values.Value.1", "another-cluster");
        String body = (String) handler.handle("DescribeDBInstances", p).getEntity();

        assertFalse(body.contains("c1-writer"), "both filters must hold: the instance is not in that cluster");
    }

    @Test
    void describeDbInstances_directIdentifierTakesPriorityOverFilters() {
        when(service.listDbInstances(any(), ArgumentMatchers.isNull()))
                .thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "direct-id");
        p.add("Filters.Filter.1.Name", "db-instance-id");
        p.add("Filters.Filter.1.Values.Value.1", "filter-id");
        handler.handle("DescribeDBInstances", p);

        verify(service).listDbInstances("direct-id", null);
    }

    @Test
    void describeDbInstances_dbSubnetGroupUsesSubnetTag() {
        DbInstance instance = makeInstance("mydb");
        instance.setDbSubnetGroupName("custom-group");
        when(service.getDbSubnetGroup("custom-group", "us-east-1")).thenReturn(customSubnetGroup());
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<Subnets><Subnet>") || body.contains("<Subnets>\n<Subnet>"));
        assertFalse(body.contains("<Subnets><member>"), "Did not expect <member> elements inside DBSubnetGroup.Subnets");
        assertTrue(body.contains("<SubnetIdentifier>subnet-a</SubnetIdentifier>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-b</SubnetIdentifier>"));
    }

    // ──────────────────────────── DBClusters XML tag ────────────────────────────

    @Test
    void describeDbClusters_usesDBClusterTag() {
        DbCluster cluster = makeCluster("mycluster");
        when(service.listDbClusters(null, null)).thenReturn(List.of(cluster));

        Response response = handler.handle("DescribeDBClusters", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBCluster>"), "Expected <DBCluster> element in response");
        assertFalse(body.contains("<member><DBClusterIdentifier>"), "Did not expect <member> wrapping DBCluster");
    }

    @Test
    void describeDbClusters_filterByFiltersParam() {
        when(service.listDbClusters("mycluster", null)).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "db-cluster-id");
        p.add("Filters.Filter.1.Values.Value.1", "mycluster");
        handler.handle("DescribeDBClusters", p);

        verify(service).listDbClusters("mycluster", null);
    }

    @Test
    void describeDbInstances_unknownFilterFallsBackToUnfilteredList() {
        when(service.listDbInstances(null, null)).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "postgres");
        handler.handle("DescribeDBInstances", p);

        verify(service).listDbInstances(null, null);
    }

    @Test
    void instanceAndClusterActionsPropagateSignedRegion() {
        DbInstance instance = makeInstance("mydb");
        DbCluster cluster = makeCluster("mycluster");
        when(service.listDbInstances(null, "us-west-2")).thenReturn(List.of());
        when(service.getDbInstance("mydb", "us-west-2")).thenReturn(instance);
        when(service.modifyDbInstance(
                eq("mydb"), isNull(), isNull(), isNull(), anyList(), isNull(), eq("us-west-2"), isNull(),
                any(DbInstanceSettings.class), isNull(), any(DbInstanceScalingChanges.class), isNull(), isNull()))
                .thenReturn(instance);
        when(service.rebootDbInstance("mydb", "us-west-2")).thenReturn(instance);
        when(service.listDbClusters(null, "us-west-2")).thenReturn(List.of());
        when(service.getDbCluster("mycluster", "us-west-2")).thenReturn(cluster);
        when(service.modifyDbCluster("mycluster", null, null,
                null, null, null, null, null, null, false, false, "us-west-2"))
                .thenReturn(cluster);

        handler.handle("DescribeDBInstances", params(), "us-west-2");
        MultivaluedMap<String, String> instanceParams = params();
        instanceParams.add("DBInstanceIdentifier", "mydb");
        handler.handle("DeleteDBInstance", instanceParams, "us-west-2");
        handler.handle("ModifyDBInstance", instanceParams, "us-west-2");
        handler.handle("RebootDBInstance", instanceParams, "us-west-2");

        handler.handle("DescribeDBClusters", params(), "us-west-2");
        MultivaluedMap<String, String> clusterParams = params();
        clusterParams.add("DBClusterIdentifier", "mycluster");
        handler.handle("DeleteDBCluster", clusterParams, "us-west-2");
        handler.handle("ModifyDBCluster", clusterParams, "us-west-2");

        verify(service).listDbInstances(null, "us-west-2");
        verify(service).getDbInstance("mydb", "us-west-2");
        verify(service).deleteDbInstance("mydb", "us-west-2", true);
        verify(service).modifyDbInstance(
                eq("mydb"), isNull(), isNull(), isNull(), anyList(), isNull(), eq("us-west-2"), isNull(),
                any(DbInstanceSettings.class), isNull(), any(DbInstanceScalingChanges.class), isNull(), isNull());
        verify(service).rebootDbInstance("mydb", "us-west-2");
        verify(service).listDbClusters(null, "us-west-2");
        verify(service, times(2)).getDbCluster("mycluster", "us-west-2");
        verify(service).deleteDbCluster("mycluster", "us-west-2", true);
        verify(service).modifyDbCluster("mycluster", null, null,
                null, null, null, null, null, null, false, false, "us-west-2");
    }

    /**
     * CreateDBCluster gives a Multi-AZ DB cluster's instances their class, storage, storage type and Provisioned IOPS,
     * which its response and DescribeDBClusters report back as DBClusterInstanceClass, AllocatedStorage, StorageType
     * and Iops; ModifyDBCluster and the cluster restores give them what their requests name.
     */
    @Test
    void createDbClusterKeepsAndReportsItsMultiAzInstances() {
        DbCluster cluster = makeCluster("multi-az");
        cluster.setDbClusterInstanceClass("db.m6gd.large");
        cluster.setAllocatedStorage(100);
        cluster.setStorageType("io1");
        cluster.setIops(1000);
        when(service.setDbClusterRequestSettings(any(), any(), any(), any(), any())).thenReturn(cluster);
        when(service.createDbCluster(eq("multi-az"), eq("postgres"), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(),
                any(), anyBoolean())).thenReturn(cluster);

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "multi-az");
        p.add("Engine", "postgres");
        p.add("MasterUsername", "admin");
        p.add("MasterUserPassword", "password");
        p.add("DBClusterInstanceClass", "db.m6gd.large");
        p.add("AllocatedStorage", "100");
        p.add("StorageType", "io1");
        p.add("Iops", "1000");
        String body = (String) handler.handle("CreateDBCluster", p).getEntity();

        verify(service).setMultiAzClusterInstances(any(), eq("multi-az"), eq("db.m6gd.large"), eq(100), eq("io1"),
                eq(1000));
        when(service.listDbClusters(null, null)).thenReturn(List.of(cluster));
        String described = (String) handler.handle("DescribeDBClusters", params()).getEntity();
        for (String reported : List.of(body, described)) {
            assertTrue(reported.contains("<DBClusterInstanceClass>db.m6gd.large</DBClusterInstanceClass>"), reported);
            assertTrue(reported.contains("<AllocatedStorage>100</AllocatedStorage>"), reported);
            assertTrue(reported.contains("<StorageType>io1</StorageType>"), reported);
            assertTrue(reported.contains("<Iops>1000</Iops>"), reported);
        }

        when(service.getDbCluster(eq("multi-az"), any())).thenReturn(cluster);
        when(service.modifyDbCluster(eq("multi-az"), any(), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), anyBoolean(), any())).thenReturn(cluster);
        MultivaluedMap<String, String> modify = params();
        modify.add("DBClusterIdentifier", "multi-az");
        modify.add("DBClusterInstanceClass", "db.m6gd.xlarge");
        modify.add("AllocatedStorage", "200");
        assertEquals(200, handler.handle("ModifyDBCluster", modify).getStatus());
        verify(service).setMultiAzClusterInstances(any(), eq("multi-az"), eq("db.m6gd.xlarge"), eq(200), isNull(),
                isNull());

        MultivaluedMap<String, String> restore = params();
        restore.add("DBClusterIdentifier", "restored");
        restore.add("SnapshotIdentifier", "multi-snap");
        restore.add("Engine", "postgres");
        restore.add("DBClusterInstanceClass", "db.m6gd.2xlarge");
        restore.add("StorageType", "io2");
        restore.add("Iops", "3000");
        assertEquals(200, handler.handle("RestoreDBClusterFromSnapshot", restore).getStatus());
        verify(service).setMultiAzClusterInstances(any(), eq("restored"), eq("db.m6gd.2xlarge"), isNull(),
                eq("io2"), eq(3000));
    }

    @Test
    void createDbClusterPassesManagedMasterUserSecretOptions() {
        DbCluster cluster = makeCluster("mycluster");
        cluster.setMasterUserSecretArn("arn:aws:secretsmanager:us-east-1:000000000000:secret:rds!cluster-ABC");
        cluster.setMasterUserSecretStatus("active");
        cluster.setMasterUserSecretKmsKeyId("kms-key-1");
        when(service.setDbClusterRequestSettings(any(), any(), any(), any(), any())).thenReturn(cluster);
        when(service.createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("omni_admin"), isNull(), eq("omni"), eq(false), isNull(),
                isNull(), isNull(), eq(false), any(),
                isNull(), isNull(), isNull(), eq(true), eq("kms-key-1"), isNull(), eq(false), isNull(), eq(false)))
                .thenReturn(cluster);

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "mycluster");
        p.add("Engine", "aurora-postgresql");
        p.add("MasterUsername", "omni_admin");
        p.add("DatabaseName", "omni");
        p.add("ManageMasterUserPassword", "true");
        p.add("MasterUserSecretKmsKeyId", "kms-key-1");
        Response response = handler.handle("CreateDBCluster", p);

        String body = (String) response.getEntity();
        assertTrue(body.contains("<MasterUserSecret>"));
        assertTrue(body.contains("<SecretArn>arn:aws:secretsmanager:us-east-1:000000000000:secret:rds!cluster-ABC</SecretArn>"));
        assertTrue(body.contains("<SecretStatus>active</SecretStatus>"));
        assertTrue(body.contains("<KmsKeyId>kms-key-1</KmsKeyId>"));
        verify(service).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("omni_admin"), isNull(), eq("omni"), eq(false), isNull(),
                isNull(), isNull(), eq(false), any(),
                isNull(), isNull(), isNull(), eq(true), eq("kms-key-1"), isNull(), eq(false), isNull(), eq(false));
    }

    @Test
    void createDbClusterWithoutManagedSecretOmitsMasterUserSecretElement() {
        DbCluster cluster = makeCluster("mycluster");
        when(service.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), eq(false), isNull(),
                any(), anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "mycluster");
        p.add("Engine", "aurora-postgresql");
        p.add("MasterUsername", "admin");
        Response response = handler.handle("CreateDBCluster", p);

        String body = (String) response.getEntity();
        assertFalse(body.contains("<MasterUserSecret>"));
    }

    @Test
    void createDbClusterAnswersADockerRejectionWithANonRetryableCapacityError() {
        when(service.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), anyBoolean(), any(), anyBoolean()))
                .thenThrow(new ContainerRejectedException(
                        new DockerException("authorization denied by plugin: --mounts is not allowed", 403)));

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "mycluster");
        p.add("Engine", "aurora-postgresql");
        p.add("MasterUsername", "admin");
        Response response = handler.handle("CreateDBCluster", p);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>InsufficientDBInstanceCapacity</Code>"));
        assertTrue(body.contains("--mounts is not allowed"));
    }

    @Test
    void createDbClusterDeletesTheClusterWhenItsRolesAreRefused() {
        DbCluster cluster = makeCluster("mycluster");
        when(service.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);
        // Another request associated the role between the create and the roles being added.
        when(service.addRolesToNewDbCluster(any(), eq("mycluster"), anyList()))
                .thenThrow(new AwsException("DBClusterRoleAlreadyExists", "already associated", 400));

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "mycluster");
        p.add("Engine", "aurora-postgresql");
        p.add("MasterUsername", "admin");
        p.add("AssociatedRoles.DBClusterAssociatedRole.1.RoleArn", "arn:aws:iam::000000000000:role/s3");
        Response response = handler.handle("CreateDBCluster", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>DBClusterRoleAlreadyExists</Code>"));
        verify(service).deleteDbCluster(eq("mycluster"), any());
    }

    @Test
    void modifyDbClusterPassesManagedMasterUserSecretOptions() {
        DbCluster cluster = makeCluster("mycluster");
        when(service.modifyDbCluster(eq("mycluster"), isNull(), isNull(),
                isNull(), isNull(), isNull(), eq(true), eq("kms-key-1"), isNull(), eq(false), eq(false), any()))
                .thenReturn(cluster);

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "mycluster");
        p.add("ManageMasterUserPassword", "true");
        p.add("MasterUserSecretKmsKeyId", "kms-key-1");
        handler.handle("ModifyDBCluster", p);

        verify(service).modifyDbCluster(eq("mycluster"), isNull(), isNull(),
                isNull(), isNull(), isNull(), eq(true), eq("kms-key-1"), isNull(), eq(false), eq(false), any());
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void modifyDbClusterForwardsRotationAndApplyImmediately(boolean rotatePassword, boolean applyImmediately) {
        DbCluster cluster = makeCluster("mycluster");
        when(service.setDbClusterRequestSettings(any(), any(), any(), any(), any())).thenReturn(cluster);
        when(service.modifyDbCluster("mycluster", null, null, null, null, null,
                null, null, null, rotatePassword, applyImmediately, "us-west-2")).thenReturn(cluster);
        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "mycluster");
        p.add("RotateMasterUserPassword", Boolean.toString(rotatePassword));
        p.add("ApplyImmediately", Boolean.toString(applyImmediately));

        assertEquals(200, handler.handle("ModifyDBCluster", p, "us-west-2").getStatus());

        verify(service).modifyDbCluster("mycluster", null, null, null, null, null,
                null, null, null, rotatePassword, applyImmediately, "us-west-2");
    }

    @Test
    void subnetAndParameterGroupActionsPropagateSignedRegion() {
        DbSubnetGroup subnetGroup = customSubnetGroup();
        DbParameterGroup parameterGroup = new DbParameterGroup(
                "pg1", "postgres16", "parameter group");
        DbClusterParameterGroup clusterParameterGroup = new DbClusterParameterGroup(
                "cpg1", "aurora-postgresql16", "cluster parameter group");
        when(service.modifyDbSubnetGroup(
                "custom-group", List.of("subnet-a", "subnet-b"), "us-west-2"))
                .thenReturn(subnetGroup);
        when(service.listDbParameterGroups(null, "us-west-2"))
                .thenReturn(List.of(parameterGroup));
        when(service.getDbParameterGroup("pg1", "us-west-2"))
                .thenReturn(parameterGroup);
        when(service.modifyDbParameterGroup(
                "pg1", Map.of("max_connections", "200"), Map.of(), "us-west-2"))
                .thenReturn(parameterGroup);
        when(service.listDbClusterParameterGroups(null, "us-west-2"))
                .thenReturn(List.of(clusterParameterGroup));
        when(service.getDbClusterParameterGroup("cpg1", "us-west-2"))
                .thenReturn(clusterParameterGroup);
        when(service.modifyDbClusterParameterGroup(
                "cpg1", Map.of("log_statement", "all"), Map.of(), "us-west-2"))
                .thenReturn(clusterParameterGroup);

        MultivaluedMap<String, String> subnetParams = params();
        subnetParams.add("DBSubnetGroupName", "custom-group");
        subnetParams.add("SubnetIds.SubnetIdentifier.1", "subnet-a");
        subnetParams.add("SubnetIds.SubnetIdentifier.2", "subnet-b");
        handler.handle("ModifyDBSubnetGroup", subnetParams, "us-west-2");
        handler.handle("DeleteDBSubnetGroup", subnetParams, "us-west-2");

        handler.handle("DescribeDBParameterGroups", params(), "us-west-2");
        MultivaluedMap<String, String> parameterParams = params();
        parameterParams.add("DBParameterGroupName", "pg1");
        parameterParams.add("Parameters.member.1.ParameterName", "max_connections");
        parameterParams.add("Parameters.member.1.ParameterValue", "200");
        handler.handle("ModifyDBParameterGroup", parameterParams, "us-west-2");
        handler.handle("DescribeDBParameters", parameterParams, "us-west-2");
        handler.handle("DeleteDBParameterGroup", parameterParams, "us-west-2");

        handler.handle("DescribeDBClusterParameterGroups", params(), "us-west-2");
        MultivaluedMap<String, String> clusterParameterParams = params();
        clusterParameterParams.add("DBClusterParameterGroupName", "cpg1");
        clusterParameterParams.add("Parameters.member.1.ParameterName", "log_statement");
        clusterParameterParams.add("Parameters.member.1.ParameterValue", "all");
        handler.handle("ModifyDBClusterParameterGroup", clusterParameterParams, "us-west-2");
        handler.handle("DescribeDBClusterParameters", clusterParameterParams, "us-west-2");
        handler.handle("DeleteDBClusterParameterGroup", clusterParameterParams, "us-west-2");

        verify(service).modifyDbSubnetGroup(
                "custom-group", List.of("subnet-a", "subnet-b"), "us-west-2");
        verify(service).deleteDbSubnetGroup("custom-group", "us-west-2");
        verify(service).listDbParameterGroups(null, "us-west-2");
        verify(service).modifyDbParameterGroup(
                "pg1", Map.of("max_connections", "200"), Map.of(), "us-west-2");
        verify(service).getDbParameterGroup("pg1", "us-west-2");
        verify(service).deleteDbParameterGroup("pg1", "us-west-2");
        verify(service).listDbClusterParameterGroups(null, "us-west-2");
        verify(service).modifyDbClusterParameterGroup(
                "cpg1", Map.of("log_statement", "all"), Map.of(), "us-west-2");
        verify(service).getDbClusterParameterGroup("cpg1", "us-west-2");
        verify(service).deleteDbClusterParameterGroup("cpg1", "us-west-2");
    }

    @Test
    void describeDbInstances_usesStoredDbSubnetGroup() {
        DbInstance instance = makeInstance("mydb");
        instance.setDbSubnetGroupName("sample-db-subnets");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));
        when(service.getDbSubnetGroup("sample-db-subnets", "us-east-1")).thenReturn(new DbSubnetGroup(
                "sample-db-subnets", "test subnets", "vpc-123", List.of("subnet-aaa", "subnet-bbb"),
                Map.of("subnet-aaa", "us-east-1a", "subnet-bbb", "us-east-1b")));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBSubnetGroupName>sample-db-subnets</DBSubnetGroupName>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-aaa</SubnetIdentifier>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-bbb</SubnetIdentifier>"));
        assertFalse(body.contains("<SubnetIdentifier>subnet-00000000</SubnetIdentifier>"));
    }

    @Test
    void describeDbInstances_includesTagList() {
        DbInstance instance = makeInstance("mydb");
        instance.setTags(Map.of("example:ClusterId", "cluster-a", "Name", "mydb"));
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<TagList>"));
        assertTrue(body.contains("<Key>example:ClusterId</Key>"));
        assertTrue(body.contains("<Value>cluster-a</Value>"));
        assertTrue(body.contains("<Key>Name</Key>"));
        assertTrue(body.contains("<Value>mydb</Value>"));
    }

    @Test
    void createDbInstance_passesCreateTagsToService() {
        DbInstance instance = makeInstance("mydb");
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq(null), eq(null), eq(null), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq(null), eq(null), eq(null), eq(false), eq(false), eq(null),
                eq(Map.of("example:ClusterId", "cluster-a", "Name", "mydb")), eq(List.of()), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("Tags.member.1.Key", "example:ClusterId");
        p.add("Tags.member.1.Value", "cluster-a");
        p.add("Tags.member.2.Key", "Name");
        p.add("Tags.member.2.Value", "mydb");
        handler.handle("CreateDBInstance", p);

        verify(service).beginCreateDbInstance("mydb", "postgres", "16.3",
                null, null, null, "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of("example:ClusterId", "cluster-a", "Name", "mydb"), List.of(), null, null, true, DbInstanceSettings.defaults(), null, null, null);
    }

    @Test
    void createDbInstance_passesVpcSecurityGroupsToServiceAndXml() {
        DbInstance instance = makeInstance("mydb");
        instance.setVpcSecurityGroupIds(List.of("sg-123", "sg-456"));
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq(null), eq(null), eq(null), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq(null), eq(null), eq(null), eq(false), eq(false), eq(null),
                eq(Map.of()), eq(List.of("sg-123", "sg-456")), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("VpcSecurityGroupIds.VpcSecurityGroupId.1", "sg-123");
        p.add("VpcSecurityGroupIds.VpcSecurityGroupId.2", "sg-456");
        Response response = handler.handle("CreateDBInstance", p);

        String body = (String) response.getEntity();
        assertTrue(body.contains("<VpcSecurityGroupId>sg-123</VpcSecurityGroupId>"));
        assertTrue(body.contains("<VpcSecurityGroupId>sg-456</VpcSecurityGroupId>"));
        verify(service).beginCreateDbInstance("mydb", "postgres", "16.3",
                null, null, null, "db.t3.micro", 20, false, null, null, null, null, false, false, null,
                Map.of(), List.of("sg-123", "sg-456"), null, null, true, DbInstanceSettings.defaults(), null, null, null);
    }

    @Test
    void createDbInstanceRejectsBlankVpcSecurityGroupMembers() {
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("VpcSecurityGroupIds.VpcSecurityGroupId.1", " ");

        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("InvalidParameterValue"));
        verify(service, never()).beginCreateDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), any(), any(), any(), anyBoolean(), any(DbInstanceSettings.class), isNull(), isNull(), isNull());
    }

    @Test
    void modifyDbInstanceRejectsBlankVpcSecurityGroupMembers() {
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("VpcSecurityGroupIds.VpcSecurityGroupId.1", "");

        Response response = handler.handle("ModifyDBInstance", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("InvalidParameterValue"));
        verify(service, never()).modifyDbInstance(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void listTagsForResource_returnsStoredTags() {
        when(service.listTagsForResource(
                "arn:aws:rds:us-east-1:000000000000:db:mydb", "us-west-2"))
                .thenReturn(Map.of("Name", "mydb"));

        MultivaluedMap<String, String> p = params();
        p.add("ResourceName", "arn:aws:rds:us-east-1:000000000000:db:mydb");
        Response response = handler.handle("ListTagsForResource", p, "us-west-2");

        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<TagList>"));
        assertTrue(body.contains("<Key>Name</Key>"));
        assertTrue(body.contains("<Value>mydb</Value>"));
        verify(service).listTagsForResource(
                "arn:aws:rds:us-east-1:000000000000:db:mydb", "us-west-2");
    }

    @Test
    void addAndRemoveTagsForResource_passThrough() {
        MultivaluedMap<String, String> add = params();
        add.add("ResourceName", "arn:aws:rds:us-east-1:000000000000:db:mydb");
        add.add("Tags.member.1.Key", "Name");
        add.add("Tags.member.1.Value", "mydb");
        Response addResponse = handler.handle("AddTagsToResource", add, "us-west-2");

        assertEquals(200, addResponse.getStatus());
        verify(service).addTagsToResource(
                "arn:aws:rds:us-east-1:000000000000:db:mydb",
                Map.of("Name", "mydb"), "us-west-2");

        MultivaluedMap<String, String> remove = params();
        remove.add("ResourceName", "arn:aws:rds:us-east-1:000000000000:db:mydb");
        remove.add("TagKeys.member.1", "Name");
        Response removeResponse = handler.handle("RemoveTagsFromResource", remove, "us-west-2");

        assertEquals(200, removeResponse.getStatus());
        verify(service).removeTagsFromResource(
                "arn:aws:rds:us-east-1:000000000000:db:mydb",
                List.of("Name"), "us-west-2");
    }

    @Test
    void describeOrderableDbInstanceOptions_usesServiceCatalog() {
        when(service.describeOrderableDbInstanceOptions("postgres", "16.3", "db.t4g.medium"))
                .thenReturn(List.of(Map.of(
                        "engine", "postgres",
                        "engineVersion", "16.3",
                        "dbInstanceClass", "db.t4g.medium")));

        MultivaluedMap<String, String> p = params();
        p.add("Engine", "postgres");
        p.add("EngineVersion", "16.3");
        p.add("DBInstanceClass", "db.t4g.medium");
        Response response = handler.handle("DescribeOrderableDBInstanceOptions", p);

        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<OrderableDBInstanceOption>"));
        assertTrue(body.contains("<DBInstanceClass>db.t4g.medium</DBInstanceClass>"));
    }

    @Test
    void describeOrderableDbInstanceOptions_auroraMysqlReportsGeneralPublicLicense() {
        when(service.describeOrderableDbInstanceOptions("aurora-mysql", null, null))
                .thenReturn(List.of(Map.of(
                        "engine", "aurora-mysql",
                        "engineVersion", "8.0.mysql_aurora.3.05.2",
                        "dbInstanceClass", "db.r5.large")));

        MultivaluedMap<String, String> p = params();
        p.add("Engine", "aurora-mysql");
        String body = (String) handler.handle("DescribeOrderableDBInstanceOptions", p).getEntity();

        assertTrue(body.contains("<LicenseModel>general-public-license</LicenseModel>"));
        assertFalse(body.contains("postgresql-license"));
    }

    // ──────────────────────────── DBParameterGroups XML tag ──────────────────────

    @Test
    void describeDbParameterGroups_usesDBParameterGroupTag() {
        DbParameterGroup group = new DbParameterGroup("pg1", "postgres15", "test group");
        when(service.listDbParameterGroups(null, null)).thenReturn(List.of(group));

        Response response = handler.handle("DescribeDBParameterGroups", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBParameterGroup>"), "Expected <DBParameterGroup> element in response");
        assertFalse(body.contains("<member><DBParameterGroupName>"), "Did not expect <member> wrapping DBParameterGroup");
    }

    @Test
    void createDbInstance_invalidAllocatedStorageFallsBackToDefaultAndEngineVersionDefaults() {
        DbInstance instance = makeInstance("mydb");
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq("admin"), eq("secret"), eq("dbname"), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq(null), eq(null), eq(null), eq(false), eq(false),
                eq(null), eq(Map.of()), eq(List.of()), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("MasterUsername", "admin");
        p.add("MasterUserPassword", "secret");
        p.add("DBName", "dbname");
        p.add("AllocatedStorage", "not-a-number");
        handler.handle("CreateDBInstance", p);

        verify(service).beginCreateDbInstance("mydb", "postgres", "16.3",
                "admin", "secret", "dbname", "db.t3.micro", 20, false, null, null, null, null, false, false,
                null, Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, null, null);
    }

    @Test
    void createDbInstancePassesManagedMasterUserSecretOptions() {
        DbInstance instance = makeInstance("mydb");
        instance.setMasterUserSecretArn("arn:aws:secretsmanager:us-east-1:000000000000:secret:rds!db-123456");
        instance.setMasterUserSecretStatus("active");
        instance.setMasterUserSecretKmsKeyId("kms-key-1");
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq("admin"), eq(null), eq("dbname"), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq(null), eq(null), eq(null), eq(false), eq(true),
                eq("kms-key-1"), eq(Map.of()), eq(List.of()), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("MasterUsername", "admin");
        p.add("DBName", "dbname");
        p.add("ManageMasterUserPassword", "true");
        p.add("MasterUserSecretKmsKeyId", "kms-key-1");
        Response response = handler.handle("CreateDBInstance", p);

        String body = (String) response.getEntity();
        assertTrue(body.contains("<MasterUserSecret>"));
        assertTrue(body.contains("<SecretArn>arn:aws:secretsmanager:us-east-1:000000000000:secret:rds!db-123456</SecretArn>"));
        assertTrue(body.contains("<SecretStatus>active</SecretStatus>"));
        assertTrue(body.contains("<KmsKeyId>kms-key-1</KmsKeyId>"));
        verify(service).beginCreateDbInstance("mydb", "postgres", "16.3",
                "admin", null, "dbname", "db.t3.micro", 20, false, null, null, null, null, false, true,
                "kms-key-1", Map.of(), List.of(), null, null, true, DbInstanceSettings.defaults(), null, null, null);
    }

    @Test
    void createDbInstance_withPlacementInputsShouldReflectRequestedPlacement() {
        DbInstance instance = makeInstance("mydb");
        instance.setDbInstanceArn("arn:aws:rds:us-east-1:123456789012:db:mydb");
        instance.setDbSubnetGroupName("default");
        instance.setAvailabilityZone("ap-northeast-1a");
        instance.setMultiAz(true);
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq("admin"), eq("secret"), eq("dbname"), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq("default"), eq(null), eq("ap-northeast-1a"), eq(true),
                eq(false), eq(null), eq(Map.of()), eq(List.of()), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("MasterUsername", "admin");
        p.add("MasterUserPassword", "secret");
        p.add("DBName", "dbname");
        p.add("DBSubnetGroupName", "default");
        p.add("AvailabilityZone", "ap-northeast-1a");
        p.add("MultiAZ", "true");

        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<AvailabilityZone>ap-northeast-1a</AvailabilityZone>"));
        assertTrue(body.contains("<DBSubnetGroupName>default</DBSubnetGroupName>"));
        assertTrue(body.contains("<DBSubnetGroupArn>arn:aws:rds:us-east-1:123456789012:subgrp:default</DBSubnetGroupArn>"));
        assertTrue(body.contains("<MultiAZ>true</MultiAZ>"));
    }

    @Test
    void createDbInstance_honorsExplicitAutoMinorVersionUpgradeFalse() {
        DbInstance instance = makeInstance("mydb");
        instance.setAutoMinorVersionUpgrade(false);
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq(null), eq(null), eq(null), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq(null), eq(null), eq(null), eq(false),
                eq(false), eq(null), eq(Map.of()), eq(List.of()), isNull(), isNull(), eq(false), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("AutoMinorVersionUpgrade", "false");

        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<AutoMinorVersionUpgrade>false</AutoMinorVersionUpgrade>"));
    }

    @Test
    void createDbInstance_unknownSubnetGroupShouldFailValidation() {
        when(service.beginCreateDbInstance(eq("mydb"), eq("postgres"), eq("16.3"),
                eq("admin"), eq("secret"), eq("dbname"), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq("missing-subnet-group"), eq(null), eq(null), eq(false),
                eq(false), eq(null), eq(Map.of()), eq(List.of()), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenThrow(new AwsException("DBSubnetGroupNotFoundFault",
                        "DBSubnetGroup 'missing-subnet-group' not found.", 404));

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("MasterUsername", "admin");
        p.add("MasterUserPassword", "secret");
        p.add("DBName", "dbname");
        p.add("DBSubnetGroupName", "missing-subnet-group");

        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(404, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("DBSubnetGroupNotFoundFault"));
    }

    @Test
    void createDbSubnetGroup_passesSubnetMembersToService() {
        when(service.createDbSubnetGroup("sample-db-subnets", "test", List.of("subnet-aaa", "subnet-bbb"), null, Map.of()))
                .thenReturn(new DbSubnetGroup(
                        "sample-db-subnets", "test", "vpc-123", List.of("subnet-aaa", "subnet-bbb"),
                        Map.of("subnet-aaa", "us-east-1a", "subnet-bbb", "us-east-1b")));

        MultivaluedMap<String, String> p = params();
        p.add("DBSubnetGroupName", "sample-db-subnets");
        p.add("DBSubnetGroupDescription", "test");
        p.add("SubnetIds.SubnetIdentifier.1", "subnet-aaa");
        p.add("SubnetIds.SubnetIdentifier.2", "subnet-bbb");
        Response response = handler.handle("CreateDBSubnetGroup", p);

        verify(service).createDbSubnetGroup("sample-db-subnets", "test", List.of("subnet-aaa", "subnet-bbb"), null, Map.of());
        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<DBSubnetGroupName>sample-db-subnets</DBSubnetGroupName>"));
        assertTrue(body.contains("<Subnets><Subnet>"));
        assertFalse(body.contains("<Subnets><member>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-aaa</SubnetIdentifier>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-bbb</SubnetIdentifier>"));
    }

    @Test
    void createDbSubnetGroupPassesRequestRegionToService() {
        when(service.createDbSubnetGroup("sample-db-subnets", "test", List.of("subnet-aaa", "subnet-bbb"), "us-west-2", Map.of()))
                .thenReturn(new DbSubnetGroup(
                        "sample-db-subnets", "test", "vpc-123", List.of("subnet-aaa", "subnet-bbb"),
                        Map.of("subnet-aaa", "us-west-2a", "subnet-bbb", "us-west-2b")));

        MultivaluedMap<String, String> p = params();
        p.add("DBSubnetGroupName", "sample-db-subnets");
        p.add("DBSubnetGroupDescription", "test");
        p.add("SubnetIds.SubnetIdentifier.1", "subnet-aaa");
        p.add("SubnetIds.SubnetIdentifier.2", "subnet-bbb");

        Response response = handler.handle("CreateDBSubnetGroup", p, "us-west-2");

        assertEquals(200, response.getStatus());
        verify(service).createDbSubnetGroup("sample-db-subnets", "test", List.of("subnet-aaa", "subnet-bbb"), "us-west-2", Map.of());
    }

    @Test
    void modifyDbSubnetGroup_passesSubnetMembersToService() {
        when(service.modifyDbSubnetGroup("sample-db-subnets", List.of("subnet-new-a", "subnet-new-b"), null))
                .thenReturn(new DbSubnetGroup(
                        "sample-db-subnets", "test", "vpc-123", List.of("subnet-new-a", "subnet-new-b"),
                        Map.of("subnet-new-a", "us-east-1a", "subnet-new-b", "us-east-1b")));

        MultivaluedMap<String, String> p = params();
        p.add("DBSubnetGroupName", "sample-db-subnets");
        p.add("SubnetIds.SubnetIdentifier.1", "subnet-new-a");
        p.add("SubnetIds.SubnetIdentifier.2", "subnet-new-b");
        Response response = handler.handle("ModifyDBSubnetGroup", p);

        verify(service).modifyDbSubnetGroup("sample-db-subnets", List.of("subnet-new-a", "subnet-new-b"), null);
        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<DBSubnetGroupName>sample-db-subnets</DBSubnetGroupName>"));
        assertTrue(body.contains("<Subnets><Subnet>"));
        assertFalse(body.contains("<Subnets><member>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-new-a</SubnetIdentifier>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-new-b</SubnetIdentifier>"));
    }

    @Test
    void createDbInstance_unknownEngineReturnsInvalidParameterValue() {
        // Handler defaults version to "1.0" for unknown engines, then the service
        // rejects the engine. Verify the full error path: version defaulting +
        // AwsException wrapping into a 400 query error.
        when(service.beginCreateDbInstance(eq("mydb"), eq("oracle"), eq("1.0"),
                eq(null), eq(null), eq(null), eq("db.t3.micro"),
                eq(20), eq(false), eq(null), eq(null), eq(null), eq(null), eq(false), eq(false),
                eq(null), eq(Map.of()), eq(List.of()), isNull(), isNull(), eq(true), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenThrow(new AwsException("InvalidParameterValue",
                        "Unsupported engine: oracle. Supported: postgres, mysql, mariadb.", 400));

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "oracle");
        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("InvalidParameterValue"));
    }

    @Test
    void modifyDbParameterGroup_ignoresParametersWithoutValue() {
        DbParameterGroup group = new DbParameterGroup("pg1", "postgres15", "test group");
        when(service.modifyDbParameterGroup(
                eq("pg1"), eq(Map.of("max_connections", "200")), eq(Map.of()), isNull()))
                .thenReturn(group);

        MultivaluedMap<String, String> p = params();
        p.add("DBParameterGroupName", "pg1");
        p.add("Parameters.member.1.ParameterName", "max_connections");
        p.add("Parameters.member.1.ParameterValue", "200");
        p.add("Parameters.member.2.ParameterName", "ignored_without_value");
        handler.handle("ModifyDBParameterGroup", p);

        verify(service).modifyDbParameterGroup(
                "pg1", Map.of("max_connections", "200"), Map.of(), null);
    }

    @Test
    void describeDbParameters_requiresParameterGroupName() {
        Response response = handler.handle("DescribeDBParameters", params());

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("DBParameterGroupName is required."));
    }

    @Test
    void describeDbParameters_wrapsEachRowInParameterAndFiltersBySource() {
        DbParameterGroup group = new DbParameterGroup("pg1", "postgres16", "test group");
        group.getParameters().put("max_connections", "250");
        group.getParameters().put("work_mem", "64MB");
        group.getApplyMethods().put("max_connections", "pending-reboot");
        when(service.getDbParameterGroup("pg1", null)).thenReturn(group);

        MultivaluedMap<String, String> p = params();
        p.add("DBParameterGroupName", "pg1");
        String body = (String) handler.handle("DescribeDBParameters", p).getEntity();

        assertTrue(body.contains("<Parameter>"), "Each row must be wrapped in <Parameter>");
        assertFalse(body.contains("<member>"), "Must not use <member> wrapper");
        assertTrue(body.contains("<ParameterName>max_connections</ParameterName>"));
        assertTrue(body.contains("<ParameterValue>250</ParameterValue>"));
        assertTrue(body.contains("<Source>user</Source>"));
        assertTrue(body.contains("<ApplyMethod>pending-reboot</ApplyMethod>"));
        assertTrue(body.contains("<ParameterName>work_mem</ParameterName>"));
    }

    @Test
    void describeDbParameters_filtersBySource() {
        DbParameterGroup group = new DbParameterGroup("pg1", "postgres16", "test group");
        group.getParameters().put("max_connections", "250");
        when(service.getDbParameterGroup("pg1", null)).thenReturn(group);

        MultivaluedMap<String, String> pUser = params();
        pUser.add("DBParameterGroupName", "pg1");
        pUser.add("Source", "user");
        String bodyUser = (String) handler.handle("DescribeDBParameters", pUser).getEntity();
        assertTrue(bodyUser.contains("<ParameterName>max_connections</ParameterName>"),
                "Source=user must return user rows");

        MultivaluedMap<String, String> pSystem = params();
        pSystem.add("DBParameterGroupName", "pg1");
        pSystem.add("Source", "system");
        String bodySystem = (String) handler.handle("DescribeDBParameters", pSystem).getEntity();
        assertFalse(bodySystem.contains("<Parameter>"),
                "Source=system must filter out all rows (unmodelled)");

        MultivaluedMap<String, String> pEngineDefault = params();
        pEngineDefault.add("DBParameterGroupName", "pg1");
        pEngineDefault.add("Source", "engine-default");
        String bodyEngineDefault = (String) handler.handle("DescribeDBParameters", pEngineDefault).getEntity();
        assertFalse(bodyEngineDefault.contains("<Parameter>"),
                "Source=engine-default must filter out all rows (unmodelled)");
    }

    @Test
    void describeDbClusterParameters_wrapsEachRowInParameterAndFiltersBySource() {
        DbClusterParameterGroup group = new DbClusterParameterGroup("cpg1", "aurora-postgresql16", "test group");
        group.getParameters().put("log_statement", "all");
        group.getApplyMethods().put("log_statement", "immediate");
        when(service.getDbClusterParameterGroup("cpg1", null)).thenReturn(group);

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterParameterGroupName", "cpg1");
        String body = (String) handler.handle("DescribeDBClusterParameters", p).getEntity();

        assertTrue(body.contains("<Parameter>"), "Each row must be wrapped in <Parameter>");
        assertFalse(body.contains("<member>"), "Must not use <member> wrapper");
        assertTrue(body.contains("<ParameterName>log_statement</ParameterName>"));
        assertTrue(body.contains("<ParameterValue>all</ParameterValue>"));
        assertTrue(body.contains("<Source>user</Source>"));
        assertTrue(body.contains("<ApplyMethod>immediate</ApplyMethod>"));
    }

    @Test
    void describeDbClusterParameters_filtersBySource() {
        DbClusterParameterGroup group = new DbClusterParameterGroup("cpg1", "aurora-postgresql16", "test group");
        group.getParameters().put("log_statement", "all");
        when(service.getDbClusterParameterGroup("cpg1", null)).thenReturn(group);

        MultivaluedMap<String, String> pUser = params();
        pUser.add("DBClusterParameterGroupName", "cpg1");
        pUser.add("Source", "user");
        String bodyUser = (String) handler.handle("DescribeDBClusterParameters", pUser).getEntity();
        assertTrue(bodyUser.contains("<ParameterName>log_statement</ParameterName>"),
                "Source=user must return user rows");

        MultivaluedMap<String, String> pSystem = params();
        pSystem.add("DBClusterParameterGroupName", "cpg1");
        pSystem.add("Source", "system");
        String bodySystem = (String) handler.handle("DescribeDBClusterParameters", pSystem).getEntity();
        assertFalse(bodySystem.contains("<Parameter>"),
                "Source=system must filter out all rows (unmodelled)");

        MultivaluedMap<String, String> pEngineDefault = params();
        pEngineDefault.add("DBClusterParameterGroupName", "cpg1");
        pEngineDefault.add("Source", "engine-default");
        String bodyEngineDefault = (String) handler.handle("DescribeDBClusterParameters", pEngineDefault).getEntity();
        assertFalse(bodyEngineDefault.contains("<Parameter>"),
                "Source=engine-default must filter out all rows (unmodelled)");
    }

    @Test
    void unsupportedOperationReturnsQueryError() {
        Response response = handler.handle("NoSuchAction", params());

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("UnsupportedOperation"));
    }

    // ──────────────────────────── DBClusterParameterGroups ──────────────────────

    @Test
    void describeDbClusterParameterGroups_usesDBClusterParameterGroupTag() {
        DbClusterParameterGroup group = new DbClusterParameterGroup("cpg1", "aurora-postgresql16", "test cluster group");
        when(service.listDbClusterParameterGroups(null, null)).thenReturn(List.of(group));

        Response response = handler.handle("DescribeDBClusterParameterGroups", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBClusterParameterGroup>"), "Expected <DBClusterParameterGroup> element in response");
        assertFalse(body.contains("<member><DBClusterParameterGroupName>"), "Did not expect <member> wrapping DBClusterParameterGroup");
        assertFalse(body.contains("<Marker>"), "Did not expect <Marker> on terminal page");
    }

    @Test
    void describeDbClusterParameterGroups_paginatesAndOmitsTerminalMarker() {
        List<DbClusterParameterGroup> all = new ArrayList<>();
        for (int i = 0; i < 23; i++) {
            all.add(new DbClusterParameterGroup(String.format("cpg-%02d", i), "aurora-postgresql16", "desc"));
        }
        when(service.listDbClusterParameterGroups(null, null)).thenReturn(all);

        MultivaluedMap<String, String> firstParams = params();
        firstParams.add("MaxRecords", "20");
        Response firstResponse = handler.handle("DescribeDBClusterParameterGroups", firstParams);
        assertEquals(200, firstResponse.getStatus());
        String firstBody = (String) firstResponse.getEntity();
        assertTrue(firstBody.contains("<DBClusterParameterGroupName>cpg-00</DBClusterParameterGroupName>"));
        assertTrue(firstBody.contains("<DBClusterParameterGroupName>cpg-19</DBClusterParameterGroupName>"));
        assertFalse(firstBody.contains("<DBClusterParameterGroupName>cpg-20</DBClusterParameterGroupName>"));
        assertTrue(firstBody.contains("<Marker>20</Marker>"));

        MultivaluedMap<String, String> secondParams = params();
        secondParams.add("MaxRecords", "20");
        secondParams.add("Marker", "20");
        Response secondResponse = handler.handle("DescribeDBClusterParameterGroups", secondParams);
        assertEquals(200, secondResponse.getStatus());
        String secondBody = (String) secondResponse.getEntity();
        assertFalse(secondBody.contains("<DBClusterParameterGroupName>cpg-19</DBClusterParameterGroupName>"));
        assertTrue(secondBody.contains("<DBClusterParameterGroupName>cpg-20</DBClusterParameterGroupName>"));
        assertTrue(secondBody.contains("<DBClusterParameterGroupName>cpg-22</DBClusterParameterGroupName>"));
        assertFalse(secondBody.contains("<Marker>"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"19", "101", "abc"})
    void describeDbClusterParameterGroups_rejectsInvalidMaxRecords(String maxRecords) {
        MultivaluedMap<String, String> queryParams = params();
        queryParams.add("MaxRecords", maxRecords);

        Response response = handler.handle("DescribeDBClusterParameterGroups", queryParams);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "abc"})
    void describeDbClusterParameterGroups_rejectsInvalidMarker(String marker) {
        MultivaluedMap<String, String> queryParams = params();
        queryParams.add("Marker", marker);

        Response response = handler.handle("DescribeDBClusterParameterGroups", queryParams);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
    }

    @Test
    void createDbClusterParameterGroup_requiresName() {
        Response response = handler.handle("CreateDBClusterParameterGroup", params());

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("DBClusterParameterGroupName is required."));
    }

    @Test
    void createDbSubnetGroup_requiresNameWithMissingParameter() {
        Response response = handler.handle("CreateDBSubnetGroup", params());

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("MissingParameter"));
        assertTrue(((String) response.getEntity()).contains("DBSubnetGroupName"));
    }

    @Test
    void createDbClusterParameterGroup_passesArgumentsToService() {
        DbClusterParameterGroup group = new DbClusterParameterGroup("cpg1", "aurora-postgresql16", "desc");
        when(service.createDbClusterParameterGroup(
                "cpg1", "aurora-postgresql16", "desc", null)).thenReturn(group);

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterParameterGroupName", "cpg1");
        p.add("DBParameterGroupFamily", "aurora-postgresql16");
        p.add("Description", "desc");
        Response response = handler.handle("CreateDBClusterParameterGroup", p);

        verify(service).createDbClusterParameterGroup(
                "cpg1", "aurora-postgresql16", "desc", null);
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBClusterParameterGroupName>cpg1</DBClusterParameterGroupName>"));
        assertTrue(body.contains("<DBParameterGroupFamily>aurora-postgresql16</DBParameterGroupFamily>"));
    }

    @Test
    void modifyDbClusterParameterGroup_ignoresParametersWithoutValue() {
        DbClusterParameterGroup group = new DbClusterParameterGroup("cpg1", "aurora-postgresql16", "test group");
        when(service.modifyDbClusterParameterGroup(
                eq("cpg1"), eq(Map.of("log_statement", "all")), eq(Map.of()), isNull()))
                .thenReturn(group);

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterParameterGroupName", "cpg1");
        p.add("Parameters.member.1.ParameterName", "log_statement");
        p.add("Parameters.member.1.ParameterValue", "all");
        p.add("Parameters.member.2.ParameterName", "ignored_without_value");
        handler.handle("ModifyDBClusterParameterGroup", p);

        verify(service).modifyDbClusterParameterGroup(
                "cpg1", Map.of("log_statement", "all"), Map.of(), null);
    }

    @Test
    void describeDbClusterParameters_requiresParameterGroupName() {
        Response response = handler.handle("DescribeDBClusterParameters", params());

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("DBClusterParameterGroupName is required."));
    }

    @Test
    void deleteDbClusterParameterGroup_requiresName() {
        Response response = handler.handle("DeleteDBClusterParameterGroup", params());

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("DBClusterParameterGroupName is required."));
    }

    // ──────────────────────────── DBSubnetGroup shape ───────────────────────────

    @Test
    void describeDbClusters_dbSubnetGroupIsPlainString() {
        DbCluster cluster = makeCluster("mycluster");
        when(service.listDbClusters(null, null)).thenReturn(List.of(cluster));

        Response response = handler.handle("DescribeDBClusters", params());

        String body = (String) response.getEntity();
        // DBCluster.DBSubnetGroup is shape: String in the AWS service model — not a nested struct
        assertTrue(body.contains("<DBSubnetGroup>default</DBSubnetGroup>"),
                "Expected DBSubnetGroup as plain string element");
        assertFalse(body.contains("<DBSubnetGroupName>"),
                "Did not expect nested DBSubnetGroupName inside DBCluster");
    }

    @Test
    void createDbSubnetGroup_shouldBeSupportedForCustomSubnetGroups() {
        DbSubnetGroup group = new DbSubnetGroup();
        group.setDbSubnetGroupName("my-subnet-group");
        group.setDescription("test subnet group");
        group.setDbSubnetGroupArn("arn:aws:rds:us-east-1:123456789012:subgrp:my-subnet-group");
        group.setVpcId("vpc-12345678");
        group.setSubnetIds(List.of("subnet-a", "subnet-b"));
        group.setSubnetAvailabilityZones(Map.of("subnet-a", "us-east-1a", "subnet-b", "us-east-1b"));
        when(service.createDbSubnetGroup("my-subnet-group", "test subnet group", List.of("subnet-a", "subnet-b"), null, Map.of()))
                .thenReturn(group);

        MultivaluedMap<String, String> p = params();
        p.add("DBSubnetGroupName", "my-subnet-group");
        p.add("DBSubnetGroupDescription", "test subnet group");
        p.add("SubnetIds.SubnetIdentifier.1", "subnet-a");
        p.add("SubnetIds.SubnetIdentifier.2", "subnet-b");

        Response response = handler.handle("CreateDBSubnetGroup", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBSubnetGroupName>my-subnet-group</DBSubnetGroupName>"));
        assertTrue(body.contains("<DBSubnetGroupArn>arn:aws:rds:us-east-1:123456789012:subgrp:my-subnet-group</DBSubnetGroupArn>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-a</SubnetIdentifier>"));
        assertTrue(body.contains("<SubnetIdentifier>subnet-b</SubnetIdentifier>"));
    }

    @Test
    void describeDbSubnetGroups_shouldBeSupported() {
        DbSubnetGroup group = new DbSubnetGroup();
        group.setDbSubnetGroupName("default");
        group.setDbSubnetGroupArn("arn:aws:rds:us-east-1:123456789012:subgrp:default");
        when(service.listDbSubnetGroups(null, null)).thenReturn(List.of(group));

        Response response = handler.handle("DescribeDBSubnetGroups", params());

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBSubnetGroups>"));
        assertTrue(body.contains("<DBSubnetGroupArn>arn:aws:rds:us-east-1:123456789012:subgrp:default</DBSubnetGroupArn>"));
    }

    // ──────────────────────────── Snapshots & Proxies (empty lists) ─────────────

    @Test
    void describeDbSnapshots_returnsEmptyListWith200() {
        when(service.describeDbSnapshots(null, null)).thenReturn(List.of());
        Response response = handler.handle("DescribeDBSnapshots", params());

        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<DescribeDBSnapshotsResult>"));
        assertTrue(body.contains("<DBSnapshots></DBSnapshots>"));
        assertFalse(body.contains("<Marker>"));
    }

    @Test
    void describeDbSnapshots_returnsSnapshotListWith200() {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotIdentifier("mysnap");
        snapshot.setDbInstanceIdentifier("mydb");
        snapshot.setEngine(DatabaseEngine.POSTGRES);
        snapshot.setSnapshotType("manual");
        snapshot.setSourceDbSnapshotIdentifier(
                "arn:aws:rds:us-east-1:123456789012:snapshot:source");
        when(service.describeDbSnapshots(eq("mysnap"), eq("mydb"), isNull())).thenReturn(List.of(snapshot));

        MultivaluedMap<String, String> p = params();
        p.add("DBSnapshotIdentifier", "mysnap");
        p.add("DBInstanceIdentifier", "mydb");
        Response response = handler.handle("DescribeDBSnapshots", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DescribeDBSnapshotsResult>"));
        assertTrue(body.contains("<DBSnapshotIdentifier>mysnap</DBSnapshotIdentifier>"));
        assertTrue(body.contains("<DBInstanceIdentifier>mydb</DBInstanceIdentifier>"));
        assertTrue(body.contains("<SnapshotType>manual</SnapshotType>"));
        assertTrue(body.contains("<SourceDBSnapshotIdentifier>arn:aws:rds:us-east-1:123456789012:snapshot:source</SourceDBSnapshotIdentifier>"));
        assertTrue(body.contains("<Encrypted>false</Encrypted>"));
    }

    @Test
    void describeDbSnapshotsReportsEncryptionWithoutExplicitKmsKey() {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotIdentifier("encrypted-snapshot");
        snapshot.setStorageEncrypted(true);
        when(service.describeDbSnapshots(eq("encrypted-snapshot"), isNull(), isNull()))
                .thenReturn(List.of(snapshot));

        MultivaluedMap<String, String> p = params();
        p.add("DBSnapshotIdentifier", "encrypted-snapshot");
        Response response = handler.handle("DescribeDBSnapshots", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Encrypted>true</Encrypted>"), body);
        assertFalse(body.contains("<KmsKeyId>"), body);
    }

    @Test
    void describeDbProxies_returnsEmptyListWith200() {
        Response response = handler.handle("DescribeDBProxies", params());

        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<DescribeDBProxiesResult>"));
        assertTrue(body.contains("<DBProxies></DBProxies>"));
        assertFalse(body.contains("<Marker>"));
    }

    @Test
    void describeDbClusterSnapshots_returnsEmptyListWith200() {
        Response response = handler.handle("DescribeDBClusterSnapshots", params());

        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<DescribeDBClusterSnapshotsResult>"));
        assertTrue(body.contains("<DBClusterSnapshots></DBClusterSnapshots>"));
        assertFalse(body.contains("<Marker>"));
    }

    // ─────────────────────────── Global clusters ───────────────────────────────

    @Test
    void describeGlobalClusters_returnsEmptyListWith200() {
        // The RDS and DocumentDB providers both read this on every cluster read, and DocumentDB
        // signs with the "rds" scope, so this handler answers for both. A live account with no
        // global clusters answers with an empty list, not an error.
        Response response = handler.handle("DescribeGlobalClusters", params());

        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<DescribeGlobalClustersResult>"));
        assertTrue(body.contains("<GlobalClusters></GlobalClusters>"));
        assertTrue(body.contains("rds.amazonaws.com/doc/2014-10-31"));
    }

    @Test
    void describeGlobalClusters_unknownIdentifierIsNotFound() {
        // Naming one that does not exist is a different question from listing none, and AWS
        // answers it with GlobalClusterNotFoundFault rather than an empty list.
        MultivaluedMap<String, String> params = params();
        params.putSingle("GlobalClusterIdentifier", "no-such-gc");
        when(service.describeGlobalCluster("no-such-gc")).thenThrow(
                new AwsException("GlobalClusterNotFoundFault", "Global cluster 'no-such-gc' not found", 404));

        Response response = handler.handle("DescribeGlobalClusters", params);

        String body = (String) response.getEntity();
        assertEquals(404, response.getStatus());
        assertTrue(body.contains("<Code>GlobalClusterNotFoundFault</Code>"));
        assertTrue(body.contains("Global cluster &apos;no-such-gc&apos; not found"));
    }

    @Test
    void describeGlobalClusters_blankIdentifierListsRatherThanFailing() {
        // An empty form field is the SDK omitting the filter, not a request for a cluster named "".
        MultivaluedMap<String, String> params = params();
        params.putSingle("GlobalClusterIdentifier", "");

        Response response = handler.handle("DescribeGlobalClusters", params);

        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<GlobalClusters></GlobalClusters>"));
    }

    @Test
    void describeGlobalClusters_rejectsMaxRecordsOutsideTheAllowedRange() {
        // A live account rejects this before it looks the identifier up, so an empty model is no
        // reason to accept a value AWS refuses.
        when(service.describeGlobalCluster("no-such-gc")).thenThrow(
                new AwsException("GlobalClusterNotFoundFault", "Global cluster 'no-such-gc' not found", 404));
        for (String value : new String[]{"5", "101", "abc"}) {
            MultivaluedMap<String, String> params = params();
            params.putSingle("MaxRecords", value);
            params.putSingle("GlobalClusterIdentifier", "no-such-gc");

            Response response = handler.handle("DescribeGlobalClusters", params);

            assertEquals(400, response.getStatus(), "MaxRecords=" + value);
            String body = (String) response.getEntity();
            assertTrue(body.contains("Invalid value " + value + " for MaxRecords"), body);
        }
    }

    @Test
    void describeGlobalClusters_acceptsMaxRecordsInsideTheAllowedRange() {
        MultivaluedMap<String, String> params = params();
        params.putSingle("MaxRecords", "20");

        Response response = handler.handle("DescribeGlobalClusters", params);

        assertEquals(200, response.getStatus());
    }

    @Test
    void describeGlobalClusters_rejectsAMarkerItNeverIssued() {
        // No page is ever handed out, so a marker cannot have come from here. AWS checks this
        // after the identifier, which is why the not-found wins when both are present.
        MultivaluedMap<String, String> params = params();
        params.putSingle("Marker", "bogus");

        Response response = handler.handle("DescribeGlobalClusters", params);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("The request token is invalid."));

        params.putSingle("GlobalClusterIdentifier", "no-such-gc");
        when(service.describeGlobalCluster("no-such-gc")).thenThrow(
                new AwsException("GlobalClusterNotFoundFault", "Global cluster 'no-such-gc' not found", 404));
        Response withBoth = handler.handle("DescribeGlobalClusters", params);
        assertEquals(404, withBoth.getStatus());
        assertTrue(((String) withBoth.getEntity()).contains("GlobalClusterNotFoundFault"));
    }

    @Test
    void describeGlobalClusters_acceptsFiltersWithoutValidatingThem() {
        // Every filter name AWS accepts answers empty here, and Floci carries no list of the
        // accepted names — rejecting one would refuse a filter a live account allows.
        MultivaluedMap<String, String> params = params();
        params.putSingle("Filters.Filter.1.Name", "db-cluster-id");
        params.putSingle("Filters.Filter.1.Values.Value.1", "anything");

        Response response = handler.handle("DescribeGlobalClusters", params);

        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<GlobalClusters></GlobalClusters>"));
    }

    // ──────────────────────────── DBProxy wire shapes ──────────────────────────

    @Test
    void createDbProxy_mapsParamsAndReturnsProxyEnvelope() {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName("app-proxy");
        proxy.setEngineFamily("POSTGRESQL");
        proxy.setEndpointHost("app-proxy.host");
        proxy.setDbProxyArn("arn:aws:rds:us-west-2:000000000000:db-proxy:prx-abc");
        proxy.setDefaultAuthScheme("IAM_AUTH");
        proxy.setIdleClientTimeout(120);
        proxy.setDebugLogging(true);
        proxy.setVpcId("vpc-default");
        proxy.setVpcSecurityGroupIds(List.of("sg-a"));
        DbProxyAuth proxyAuth = new DbProxyAuth("SECRETS", "arn:secret", "DISABLED",
                "POSTGRES_SCRAM_SHA_256", "application credentials");
        proxyAuth.setUserName("database-user");
        proxy.setAuth(List.of(proxyAuth));
        when(service.createDbProxy(eq("app-proxy"), eq("POSTGRESQL"), eq(true), eq(true),
                eq("IAM_AUTH"), eq("arn:aws:iam::000000000000:role/proxy"),
                anyList(), anyList(), anyList(),
                eq(120), eq(true), eq(Map.of("owner", "platform")), eq("us-west-2"),
                eq("IPV4"), eq("IPV4")))
                .thenReturn(proxy);

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("EngineFamily", "POSTGRESQL");
        p.add("DefaultAuthScheme", "IAM_AUTH");
        p.add("EndpointNetworkType", "IPV4");
        p.add("TargetConnectionNetworkType", "IPV4");
        p.add("RequireTLS", "true");
        p.add("DebugLogging", "true");
        p.add("IdleClientTimeout", "120");
        p.add("RoleArn", "arn:aws:iam::000000000000:role/proxy");
        p.add("VpcSubnetIds.member.1", "subnet-a");
        p.add("VpcSubnetIds.member.2", "subnet-b");
        p.add("VpcSecurityGroupIds.member.1", "sg-a");
        p.add("Tags.Tag.1.Key", "owner");
        p.add("Tags.Tag.1.Value", "platform");
        p.add("Auth.member.1.AuthScheme", "SECRETS");
        p.add("Auth.member.1.SecretArn", "arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf");
        p.add("Auth.member.1.IAMAuth", "DISABLED");
        p.add("Auth.member.1.UserName", "database-user");
        Response response = handler.handle("CreateDBProxy", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<CreateDBProxyResult>"));
        assertTrue(body.contains("<DBProxy>"));
        assertTrue(body.contains("<DBProxyName>app-proxy</DBProxyName>"));
        assertTrue(body.contains("<Endpoint>app-proxy.host</Endpoint>"));
        assertTrue(body.contains("<DBProxyArn>arn:aws:rds:us-west-2:000000000000:db-proxy:prx-abc</DBProxyArn>"));
        assertTrue(body.contains("<DefaultAuthScheme>IAM_AUTH</DefaultAuthScheme>"));
        assertTrue(body.contains("<EndpointNetworkType>IPV4</EndpointNetworkType>"));
        assertTrue(body.contains("<TargetConnectionNetworkType>IPV4</TargetConnectionNetworkType>"));
        assertTrue(body.contains("<VpcId>vpc-default</VpcId>"));
        assertTrue(body.contains("<IdleClientTimeout>120</IdleClientTimeout>"));
        assertTrue(body.contains("<DebugLogging>true</DebugLogging>"));
        assertTrue(body.contains("<VpcSecurityGroupIds><member>sg-a</member></VpcSecurityGroupIds>"));
        assertTrue(body.contains("<ClientPasswordAuthType>POSTGRES_SCRAM_SHA_256</ClientPasswordAuthType>"));
        assertTrue(body.contains("<Description>application credentials</Description>"));
        assertTrue(body.contains("<UserName>database-user</UserName>"));
        // DefaultAuthScheme=IAM_AUTH enables IAM even when the Auth entry itself is DISABLED.
        verify(service).createDbProxy(eq("app-proxy"), eq("POSTGRESQL"), eq(true), eq(true),
                eq("IAM_AUTH"), eq("arn:aws:iam::000000000000:role/proxy"),
                anyList(), anyList(), argThat(auth -> auth.size() == 1
                        && "database-user".equals(auth.getFirst().getUserName())),
                eq(120), eq(true), eq(Map.of("owner", "platform")), eq("us-west-2"),
                eq("IPV4"), eq("IPV4"));
    }

    @Test
    void createSqlServerDbProxyEnablesIamFromAuthEntryAndPreservesUserName() {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName("sqlserver-proxy");
        proxy.setEngineFamily("SQLSERVER");
        proxy.setEndpointHost("sqlserver-proxy.host");
        proxy.setDbProxyArn(
                "arn:aws:rds:us-west-2:000000000000:db-proxy:prx-sqlserver");
        DbProxyAuth returnedAuth = new DbProxyAuth(
                "SECRETS", "arn:aws:secretsmanager:us-west-2:000000000000:secret:sqlserver",
                "ENABLED", "SQL_SERVER_AUTHENTICATION", "SQL Server credentials");
        returnedAuth.setUserName("database-user");
        proxy.setAuth(List.of(returnedAuth));
        when(service.createDbProxy(
                eq("sqlserver-proxy"), eq("SQLSERVER"), eq(true), eq(true), isNull(),
                eq("arn:aws:iam::000000000000:role/proxy"), anyList(), anyList(),
                argThat(auth -> auth.size() == 1
                        && "ENABLED".equals(auth.getFirst().getIamAuth())
                        && "database-user".equals(auth.getFirst().getUserName())),
                eq(1800), eq(false), eq(Map.of()), eq("us-west-2"), isNull(), isNull()))
                .thenReturn(proxy);

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "sqlserver-proxy");
        p.add("EngineFamily", "SQLSERVER");
        p.add("RequireTLS", "true");
        p.add("RoleArn", "arn:aws:iam::000000000000:role/proxy");
        p.add("VpcSubnetIds.member.1", "subnet-a");
        p.add("VpcSubnetIds.member.2", "subnet-b");
        p.add("Auth.member.1.AuthScheme", "SECRETS");
        p.add("Auth.member.1.SecretArn",
                "arn:aws:secretsmanager:us-west-2:000000000000:secret:sqlserver");
        p.add("Auth.member.1.IAMAuth", "ENABLED");
        p.add("Auth.member.1.ClientPasswordAuthType", "SQL_SERVER_AUTHENTICATION");
        p.add("Auth.member.1.UserName", "database-user");

        Response response = handler.handle("CreateDBProxy", p, "us-west-2");

        assertEquals(200, response.getStatus());
        verify(service).createDbProxy(
                eq("sqlserver-proxy"), eq("SQLSERVER"), eq(true), eq(true), isNull(),
                eq("arn:aws:iam::000000000000:role/proxy"), anyList(), anyList(),
                argThat(auth -> auth.size() == 1
                        && "ENABLED".equals(auth.getFirst().getIamAuth())
                        && "database-user".equals(auth.getFirst().getUserName())),
                eq(1800), eq(false), eq(Map.of()), eq("us-west-2"), isNull(), isNull());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RequireTLS", "DebugLogging"})
    void createDbProxyRejectsMalformedBooleanFlagsBeforeCallingService(String parameter) {
        when(service.createDbProxy(any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any()))
                .thenReturn(new DbProxy());
        for (String invalid : List.of("yes", "", "1", "0", " true", "false ", "not-a-boolean")) {
            MultivaluedMap<String, String> p = params();
            p.putSingle("DBProxyName", "app-proxy");
            p.putSingle("EngineFamily", "POSTGRESQL");
            p.putSingle(parameter, invalid);

            Response response = handler.handle("CreateDBProxy", p, "us-west-2");

            assertEquals(400, response.getStatus(), parameter + "=" + invalid);
            String body = (String) response.getEntity();
            assertTrue(body.contains("<Code>InvalidParameterValue</Code>"));
            assertTrue(body.contains(parameter + " must be true or false."));
            verifyNoInteractions(service);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void createDbProxyBooleanFlagsPreserveValuesAndDefaults(String value) {
        boolean enabled = Boolean.parseBoolean(value);
        DbProxy proxy = new DbProxy();
        proxy.setRequireTls(enabled);
        proxy.setDebugLogging(enabled);
        when(service.createDbProxy(eq("app-proxy"), eq("POSTGRESQL"), eq(enabled), eq(false),
                isNull(), isNull(), eq(List.of()), eq(List.of()), eq(List.of()), eq(1800),
                eq(enabled), eq(Map.of()), eq("us-west-2"), isNull(), isNull())).thenReturn(proxy);
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBProxyName", "app-proxy");
        p.putSingle("EngineFamily", "POSTGRESQL");
        if (value != null) {
            p.putSingle("RequireTLS", value);
            p.putSingle("DebugLogging", value);
        }

        Response response = handler.handle("CreateDBProxy", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<RequireTLS>" + enabled + "</RequireTLS>"));
        assertTrue(body.contains("<DebugLogging>" + enabled + "</DebugLogging>"));
        verify(service).createDbProxy(eq("app-proxy"), eq("POSTGRESQL"), eq(enabled), eq(false),
                isNull(), isNull(), eq(List.of()), eq(List.of()), eq(List.of()), eq(1800),
                eq(enabled), eq(Map.of()), eq("us-west-2"), isNull(), isNull());
    }

    @Test
    void createDbProxyRejectsInvalidNetworkTypeValuesBeforeCallingService() {
        // TargetConnectionNetworkType has no DUAL value on real AWS (only EndpointNetworkType does).
        MultivaluedMap<String, String> invalidTargetType = params();
        invalidTargetType.add("TargetConnectionNetworkType", "DUAL");

        Response invalidResponse = handler.handle(
                "CreateDBProxy", invalidTargetType, "us-west-2");

        assertEquals(400, invalidResponse.getStatus());
        assertTrue(((String) invalidResponse.getEntity()).contains("InvalidParameterValue"));

        MultivaluedMap<String, String> bogus = params();
        bogus.add("EndpointNetworkType", "BOGUS");

        Response bogusResponse = handler.handle("CreateDBProxy", bogus, "us-west-2");

        assertEquals(400, bogusResponse.getStatus());
        assertTrue(((String) bogusResponse.getEntity()).contains("InvalidParameterValue"));
        verifyNoInteractions(service);
    }

    @Test
    void createDbProxyAcceptsIpv6AndDualNetworkTypes() {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName("app-proxy");
        proxy.setEngineFamily("POSTGRESQL");
        proxy.setEndpointHost("app-proxy.host");
        proxy.setEndpointNetworkType("DUAL");
        proxy.setTargetConnectionNetworkType("IPV6");
        when(service.createDbProxy(eq("app-proxy"), eq("POSTGRESQL"), eq(false), eq(false),
                isNull(), eq("arn:aws:iam::000000000000:role/proxy"),
                anyList(), anyList(), anyList(),
                eq(1800), eq(false), eq(Map.of()), eq("us-west-2"),
                eq("DUAL"), eq("IPV6")))
                .thenReturn(proxy);

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("EngineFamily", "POSTGRESQL");
        p.add("EndpointNetworkType", "DUAL");
        p.add("TargetConnectionNetworkType", "IPV6");
        p.add("RoleArn", "arn:aws:iam::000000000000:role/proxy");
        p.add("VpcSubnetIds.member.1", "subnet-a");
        p.add("VpcSubnetIds.member.2", "subnet-b");
        p.add("Auth.member.1.AuthScheme", "SECRETS");
        p.add("Auth.member.1.SecretArn", "arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf");

        Response response = handler.handle("CreateDBProxy", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<EndpointNetworkType>DUAL</EndpointNetworkType>"));
        assertTrue(body.contains("<TargetConnectionNetworkType>IPV6</TargetConnectionNetworkType>"));
    }

    @Test
    void modifyDbProxy_mapsOptionalFieldsAndReturnsUpdatedProxy() {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName("app-proxy");
        proxy.setDbProxyArn("arn:aws:rds:us-west-2:000000000000:db-proxy:prx-abc");
        proxy.setEngineFamily("POSTGRESQL");
        proxy.setEndpointHost("app-proxy.host");
        proxy.setDefaultAuthScheme("IAM_AUTH");
        proxy.setRequireTls(false);
        proxy.setIdleClientTimeout(900);
        proxy.setDebugLogging(true);
        proxy.setRoleArn("arn:aws:iam::000000000000:role/updated-proxy");
        proxy.setVpcSecurityGroupIds(List.of("sg-a", "sg-b"));
        proxy.setAuth(List.of(new DbProxyAuth(
                "SECRETS", "arn:secret", "DISABLED", "POSTGRES_MD5", "updated")));
        when(service.modifyDbProxy(
                eq("app-proxy"), eq("IAM_AUTH"), anyList(), eq(false), eq(900), eq(true),
                eq("arn:aws:iam::000000000000:role/updated-proxy"),
                eq(List.of("sg-a", "sg-b")), isNull(), eq("us-west-2")))
                .thenReturn(proxy);

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("DefaultAuthScheme", "IAM_AUTH");
        p.add("RequireTLS", "false");
        p.add("IdleClientTimeout", "900");
        p.add("DebugLogging", "true");
        p.add("RoleArn", "arn:aws:iam::000000000000:role/updated-proxy");
        p.add("SecurityGroups.member.1", "sg-a");
        p.add("SecurityGroups.member.2", "sg-b");
        p.add("Auth.member.1.AuthScheme", "SECRETS");
        p.add("Auth.member.1.SecretArn", "arn:secret");
        p.add("Auth.member.1.IAMAuth", "DISABLED");
        p.add("Auth.member.1.ClientPasswordAuthType", "POSTGRES_MD5");
        p.add("Auth.member.1.Description", "updated");

        Response response = handler.handle("ModifyDBProxy", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<ModifyDBProxyResult>"));
        assertTrue(body.contains("<DefaultAuthScheme>IAM_AUTH</DefaultAuthScheme>"));
        assertTrue(body.contains("<RequireTLS>false</RequireTLS>"));
        assertTrue(body.contains("<IdleClientTimeout>900</IdleClientTimeout>"));
        assertTrue(body.contains("<DebugLogging>true</DebugLogging>"));
        assertTrue(body.contains("<VpcSecurityGroupIds><member>sg-a</member><member>sg-b</member>"));
        assertTrue(body.contains("<ClientPasswordAuthType>POSTGRES_MD5</ClientPasswordAuthType>"));
        verify(service).modifyDbProxy(
                eq("app-proxy"), eq("IAM_AUTH"), argThat(auth -> auth.size() == 1
                        && "arn:secret".equals(auth.getFirst().getSecretArn())
                        && "DISABLED".equals(auth.getFirst().getIamAuth())),
                eq(false), eq(900), eq(true),
                eq("arn:aws:iam::000000000000:role/updated-proxy"),
                eq(List.of("sg-a", "sg-b")), isNull(), eq("us-west-2"));
    }

    @Test
    void modifyDbProxy_rejectsMalformedOptionalValuesBeforeCallingService() {
        MultivaluedMap<String, String> invalidBoolean = params();
        invalidBoolean.add("DBProxyName", "app-proxy");
        invalidBoolean.add("RequireTLS", "sometimes");

        Response booleanResponse = handler.handle(
                "ModifyDBProxy", invalidBoolean, "us-west-2");

        assertEquals(400, booleanResponse.getStatus());
        assertTrue(((String) booleanResponse.getEntity()).contains("InvalidParameterValue"));
        assertTrue(((String) booleanResponse.getEntity()).contains("RequireTLS"));

        MultivaluedMap<String, String> invalidInteger = params();
        invalidInteger.add("DBProxyName", "app-proxy");
        invalidInteger.add("IdleClientTimeout", "not-an-integer");

        Response integerResponse = handler.handle(
                "ModifyDBProxy", invalidInteger, "us-west-2");

        assertEquals(400, integerResponse.getStatus());
        assertTrue(((String) integerResponse.getEntity()).contains("InvalidParameterValue"));
        assertTrue(((String) integerResponse.getEntity()).contains("IdleClientTimeout"));
        verifyNoInteractions(service);
    }

    @Test
    void modifyDbProxy_rejectsNewDbProxyNameBeforeCallingService() {
        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("NewDBProxyName", "renamed-proxy");

        Response response = handler.handle("ModifyDBProxy", p, "us-west-2");

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("UnsupportedOperation"));
        assertTrue(body.contains("NewDBProxyName"));
        verifyNoInteractions(service);
    }

    @Test
    void describeDbProxies_rendersProxyMembers() {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName("app-proxy");
        proxy.setEndpointHost("app-proxy.host");
        proxy.setDbProxyArn("arn:aws:rds:us-east-1:000000000000:db-proxy:prx-abc");
        when(service.listDbProxies("app-proxy", "us-west-2")).thenReturn(List.of(proxy));

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        Response response = handler.handle("DescribeDBProxies", p, "us-west-2");

        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus());
        assertTrue(body.contains("<DescribeDBProxiesResult>"));
        assertTrue(body.contains("<DBProxies><member>"));
        assertTrue(body.contains("<DBProxyName>app-proxy</DBProxyName>"));
        verify(service).listDbProxies("app-proxy", "us-west-2");
    }

    @Test
    void registerDbProxyTargets_mapsClusterIdsAndRendersTargets() {
        DbProxyTargetGroup tg = new DbProxyTargetGroup();
        tg.setDbProxyName("app-proxy");
        tg.getTargets().add(new DbProxyTarget("TRACKED_CLUSTER", "cluster1",
                "arn:aws:rds:us-east-1:000000000000:cluster:cluster1", "cluster1.host", 5432));
        when(service.registerDbProxyTargets(
                any(), any(), anyList(), anyList(), anyInt(), anyInt(), any()))
                .thenReturn(tg);

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("TargetGroupName", "default");
        p.add("DBClusterIdentifiers.member.1", "cluster1");
        Response response = handler.handle("RegisterDBProxyTargets", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<RegisterDBProxyTargetsResult>"));
        assertTrue(body.contains("<DBProxyTargets><member>"));
        assertTrue(body.contains("<Type>TRACKED_CLUSTER</Type>"));
        assertTrue(body.contains("<RdsResourceId>cluster1</RdsResourceId>"));
        verify(service).registerDbProxyTargets(
                "app-proxy", "default", List.of("cluster1"), List.of(), 0, 0, "us-west-2");
    }

    @Test
    void registerDbProxyTargets_defaultsOmittedTargetGroupName() {
        DbProxyTargetGroup targetGroup = new DbProxyTargetGroup();
        targetGroup.setDbProxyName("app-proxy");
        when(service.registerDbProxyTargets(
                "app-proxy", null, List.of(), List.of("instance1"), 0, 0, "us-west-2"))
                .thenReturn(targetGroup);

        MultivaluedMap<String, String> params = params();
        params.add("DBProxyName", "app-proxy");
        params.add("DBInstanceIdentifiers.member.1", "instance1");

        Response response = handler.handle(
                "RegisterDBProxyTargets", params, "us-west-2");

        assertEquals(200, response.getStatus());
        verify(service).registerDbProxyTargets(
                "app-proxy", null, List.of(), List.of("instance1"), 0, 0, "us-west-2");
    }

    @Test
    void deregisterDbProxyTargetsMapsIdentifiersAndReturnsEmptyResult() {
        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("TargetGroupName", "default");
        p.add("DBInstanceIdentifiers.member.1", "instance1");

        Response response = handler.handle("DeregisterDBProxyTargets", p, "us-west-2");

        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<DeregisterDBProxyTargetsResult>"));
        verify(service).deregisterDbProxyTargets("app-proxy", "default",
                List.of(), List.of("instance1"), "us-west-2");
    }

    @Test
    void deregisterDbProxyTargets_defaultsOmittedTargetGroupName() {
        MultivaluedMap<String, String> params = params();
        params.add("DBProxyName", "app-proxy");
        params.add("DBClusterIdentifiers.member.1", "cluster1");

        Response response = handler.handle(
                "DeregisterDBProxyTargets", params, "us-west-2");

        assertEquals(200, response.getStatus());
        verify(service).deregisterDbProxyTargets(
                "app-proxy", null, List.of("cluster1"), List.of(), "us-west-2");
    }

    @Test
    void describeDbProxyTargetGroups_rendersTargetGroupMembers() {
        DbProxyTargetGroup tg = new DbProxyTargetGroup();
        tg.setDbProxyName("app-proxy");
        tg.setTargetGroupName("default");
        tg.setTargetGroupArn("arn:aws:rds:us-east-1:000000000000:target-group:app-proxy/default");
        when(service.describeDbProxyTargetGroups("app-proxy", null, "us-west-2"))
                .thenReturn(List.of(tg));

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        Response response = handler.handle("DescribeDBProxyTargetGroups", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DescribeDBProxyTargetGroupsResult>"));
        assertTrue(body.contains("<TargetGroups><member>"));
        assertTrue(body.contains("<TargetGroupName>default</TargetGroupName>"));
        assertTrue(body.contains("<ConnectionPoolConfig>"));
        verify(service).describeDbProxyTargetGroups("app-proxy", null, "us-west-2");
    }

    @Test
    void modifyDbProxyTargetGroup_mapsFullPoolConfigurationAndReturnsUpdatedGroup() {
        DbProxyTargetGroup targetGroup = new DbProxyTargetGroup();
        targetGroup.setDbProxyName("app-proxy");
        targetGroup.setTargetGroupName("default");
        targetGroup.setTargetGroupArn(
                "arn:aws:rds:us-west-2:000000000000:target-group:prx-tg-abc");
        targetGroup.setMaxConnectionsPercent(90);
        targetGroup.setMaxIdleConnectionsPercent(40);
        targetGroup.setConnectionBorrowTimeout(55);
        targetGroup.setInitQuery("SET application_name = 'floci'");
        targetGroup.setSessionPinningFilters(List.of("EXCLUDE_VARIABLE_SETS"));
        when(service.configureDbProxyTargetGroup(
                "app-proxy", "default", 90, 40, 55,
                "SET application_name = 'floci'",
                List.of("EXCLUDE_VARIABLE_SETS"),
                "us-west-2"))
                .thenReturn(targetGroup);

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("TargetGroupName", "default");
        p.add("ConnectionPoolConfig.MaxConnectionsPercent", "90");
        p.add("ConnectionPoolConfig.MaxIdleConnectionsPercent", "40");
        p.add("ConnectionPoolConfig.ConnectionBorrowTimeout", "55");
        p.add("ConnectionPoolConfig.InitQuery", "SET application_name = 'floci'");
        p.add("ConnectionPoolConfig.SessionPinningFilters.member.1", "EXCLUDE_VARIABLE_SETS");

        Response response = handler.handle(
                "ModifyDBProxyTargetGroup", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<ModifyDBProxyTargetGroupResult>"));
        assertTrue(body.contains("<DBProxyTargetGroup>"));
        assertTrue(body.contains("<MaxConnectionsPercent>90</MaxConnectionsPercent>"));
        assertTrue(body.contains("<MaxIdleConnectionsPercent>40</MaxIdleConnectionsPercent>"));
        assertTrue(body.contains("<ConnectionBorrowTimeout>55</ConnectionBorrowTimeout>"));
        assertTrue(body.contains("<InitQuery>SET application_name = &apos;floci&apos;</InitQuery>"));
        assertTrue(body.contains("<SessionPinningFilters><member>EXCLUDE_VARIABLE_SETS</member>"
                + "</SessionPinningFilters>"));
        verify(service).configureDbProxyTargetGroup(
                "app-proxy", "default", 90, 40, 55,
                "SET application_name = 'floci'",
                List.of("EXCLUDE_VARIABLE_SETS"),
                "us-west-2");
    }

    @Test
    void modifyDbProxyTargetGroup_rejectsNewNameBeforeCallingService() {
        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("TargetGroupName", "default");
        p.add("NewName", "renamed-target-group");

        Response response = handler.handle(
                "ModifyDBProxyTargetGroup", p, "us-west-2");

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("UnsupportedOperation"));
        assertTrue(body.contains("cannot be renamed"));
        verifyNoInteractions(service);
    }

    @Test
    void modifyDbProxyTargetGroupRequiresTargetGroupName() {
        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");

        Response response = handler.handle(
                "ModifyDBProxyTargetGroup", p, "us-west-2");

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("TargetGroupName"));
        verifyNoInteractions(service);
    }

    @Test
    void proxyTargetActionsRejectBlankTargetGroupName() {
        for (String action : List.of(
                "RegisterDBProxyTargets",
                "DeregisterDBProxyTargets",
                "DescribeDBProxyTargets")) {
            MultivaluedMap<String, String> params = params();
            params.add("DBProxyName", "app-proxy");
            params.add("TargetGroupName", " ");

            Response response = handler.handle(action, params, "us-west-2");

            assertEquals(400, response.getStatus(), action);
            assertTrue(((String) response.getEntity())
                    .contains("TargetGroupName must be at least 1 character"), action);
        }
        verifyNoInteractions(service);
    }

    @Test
    void describeDbProxyTargets_rendersTargetMembers() {
        when(service.describeDbProxyTargets("app-proxy", "default", "us-west-2")).thenReturn(List.of(
                new DbProxyTarget("RDS_INSTANCE", "inst1",
                        "arn:aws:rds:us-east-1:000000000000:db:inst1", "inst1.host", 5432)));

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        p.add("TargetGroupName", "default");
        Response response = handler.handle("DescribeDBProxyTargets", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DescribeDBProxyTargetsResult>"));
        assertTrue(body.contains("<Targets><member>"));
        assertTrue(body.contains("<Type>RDS_INSTANCE</Type>"));
        assertTrue(body.contains("<RdsResourceId>inst1</RdsResourceId>"));
        verify(service).describeDbProxyTargets("app-proxy", "default", "us-west-2");
    }

    @Test
    void describeDbProxyTargets_defaultsOmittedTargetGroupName() {
        when(service.describeDbProxyTargets("app-proxy", null, "us-west-2"))
                .thenReturn(List.of());

        MultivaluedMap<String, String> params = params();
        params.add("DBProxyName", "app-proxy");

        Response response = handler.handle(
                "DescribeDBProxyTargets", params, "us-west-2");

        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity())
                .contains("<DescribeDBProxyTargetsResult>"));
        verify(service).describeDbProxyTargets("app-proxy", null, "us-west-2");
    }

    @Test
    void deleteDbProxy_delegatesToServiceAndReturnsProxy() {
        DbProxy proxy = new DbProxy();
        proxy.setDbProxyName("app-proxy");
        proxy.setDbProxyArn("arn:aws:rds:us-east-1:000000000000:db-proxy:prx-abc");
        when(service.getDbProxy("app-proxy", "us-west-2")).thenReturn(proxy);

        MultivaluedMap<String, String> p = params();
        p.add("DBProxyName", "app-proxy");
        Response response = handler.handle("DeleteDBProxy", p, "us-west-2");

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DeleteDBProxyResult>"));
        assertTrue(body.contains("<DBProxyName>app-proxy</DBProxyName>"));
        verify(service).getDbProxy("app-proxy", "us-west-2");
        verify(service).deleteDbProxy("app-proxy", "us-west-2");
    }

    @Test
    void describeDbSubnetGroupsPassesSignedRegionToService() {
        DbSubnetGroup group = new DbSubnetGroup();
        group.setDbSubnetGroupName("default");
        group.setDbSubnetGroupArn("arn:aws:rds:us-west-2:123456789012:subgrp:default");
        when(service.listDbSubnetGroups(null, "us-west-2")).thenReturn(List.of(group));

        Response response = handler.handle("DescribeDBSubnetGroups", params(), "us-west-2");

        assertEquals(200, response.getStatus());
        verify(service).listDbSubnetGroups(null, "us-west-2");
    }

    @Test
    void createDbSnapshot_success() {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotIdentifier("mysnap");
        snapshot.setDbInstanceIdentifier("mydb");
        snapshot.setEngine(DatabaseEngine.POSTGRES);
        snapshot.setTags(Map.of("owner", "platform"));
        when(service.createDbSnapshot(eq("mysnap"), eq("mydb"), eq(Map.of("owner", "platform")), isNull()))
                .thenReturn(snapshot);

        MultivaluedMap<String, String> p = params();
        p.add("DBSnapshotIdentifier", "mysnap");
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Tags.Tag.1.Key", "owner");
        p.add("Tags.Tag.1.Value", "platform");
        Response response = handler.handle("CreateDBSnapshot", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<CreateDBSnapshotResult>"));
        assertTrue(body.contains("<DBSnapshotIdentifier>mysnap</DBSnapshotIdentifier>"));
        assertTrue(body.contains("<DBInstanceIdentifier>mydb</DBInstanceIdentifier>"));
        assertTrue(body.contains("<Engine>postgres</Engine>"));
        assertTrue(body.contains("<Key>owner</Key>"));
        assertTrue(body.contains("<Value>platform</Value>"));
    }

    @Test
    void deleteDbSnapshot_success() {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotIdentifier("mysnap");
        snapshot.setStatus("deleted");
        when(service.deleteDbSnapshot(eq("mysnap"), isNull())).thenReturn(snapshot);

        MultivaluedMap<String, String> p = params();
        p.add("DBSnapshotIdentifier", "mysnap");
        Response response = handler.handle("DeleteDBSnapshot", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DeleteDBSnapshotResult>"));
        assertTrue(body.contains("<DBSnapshotIdentifier>mysnap</DBSnapshotIdentifier>"));
        assertTrue(body.contains("<Status>deleted</Status>"));
        verify(service).deleteDbSnapshot("mysnap", null);
    }

    @Test
    void copyDbSnapshot_forwardsSourceTagsAndOverrides() {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotIdentifier("copy");
        snapshot.setSnapshotType("manual");
        snapshot.setSourceDbSnapshotIdentifier(
                "arn:aws:rds:us-east-1:123456789012:snapshot:source");
        snapshot.setStorageEncrypted(true);
        snapshot.setKmsKeyId("kms-key");
        when(service.copyDbSnapshot(eq("source"), eq("copy"), eq(true),
                eq(Map.of("owner", "platform")), eq("custom-options"), eq("kms-key"), isNull()))
                .thenReturn(snapshot);

        MultivaluedMap<String, String> p = params();
        p.add("SourceDBSnapshotIdentifier", "source");
        p.add("TargetDBSnapshotIdentifier", "copy");
        p.add("CopyTags", "true");
        p.add("OptionGroupName", "custom-options");
        p.add("KmsKeyId", "kms-key");
        p.add("Tags.Tag.1.Key", "owner");
        p.add("Tags.Tag.1.Value", "platform");
        Response response = handler.handle("CopyDBSnapshot", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<CopyDBSnapshotResult>"));
        assertTrue(body.contains("<SnapshotType>manual</SnapshotType>"));
        assertTrue(body.contains("<SourceDBSnapshotIdentifier>arn:aws:rds:us-east-1:123456789012:snapshot:source</SourceDBSnapshotIdentifier>"));
        assertTrue(body.contains("<Encrypted>true</Encrypted>"));
        verify(service).copyDbSnapshot("source", "copy", true,
                Map.of("owner", "platform"), "custom-options", "kms-key", null);
    }

    @Test
    void modifyDbSnapshot_forwardsMutableFields() {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotIdentifier("mysnap");
        snapshot.setEngineVersion("14");
        snapshot.setOptionGroupName("new-options");
        when(service.modifyDbSnapshot(eq("mysnap"), eq("14"), eq("new-options"), isNull()))
                .thenReturn(snapshot);

        MultivaluedMap<String, String> p = params();
        p.add("DBSnapshotIdentifier", "mysnap");
        p.add("EngineVersion", "14");
        p.add("OptionGroupName", "new-options");
        Response response = handler.handle("ModifyDBSnapshot", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<ModifyDBSnapshotResult>"));
        assertTrue(body.contains("<EngineVersion>14</EngineVersion>"));
        assertTrue(body.contains("<OptionGroupName>new-options</OptionGroupName>"));
        verify(service).modifyDbSnapshot("mysnap", "14", "new-options", null);
    }

    @Test
    void stopStartAndRebootActions_dispatchAndRenderTransitionalStatuses() {
        DbInstance stopping = makeInstance("standalone");
        stopping.setStatus(DbInstanceStatus.STOPPING);
        when(service.stopDbInstance(eq("standalone"), eq("before-stop"), isNull())).thenReturn(stopping);
        MultivaluedMap<String, String> stop = params();
        stop.add("DBInstanceIdentifier", "standalone");
        stop.add("DBSnapshotIdentifier", "before-stop");
        String stopBody = (String) handler.handle("StopDBInstance", stop).getEntity();
        assertTrue(stopBody.contains("<StopDBInstanceResult>"));
        assertTrue(stopBody.contains("<DBInstanceStatus>stopping</DBInstanceStatus>"));

        DbInstance starting = makeInstance("standalone");
        starting.setStatus(DbInstanceStatus.STARTING);
        when(service.startDbInstance(eq("standalone"), isNull())).thenReturn(starting);
        MultivaluedMap<String, String> start = params();
        start.add("DBInstanceIdentifier", "standalone");
        String startBody = (String) handler.handle("StartDBInstance", start).getEntity();
        assertTrue(startBody.contains("<StartDBInstanceResult>"));
        assertTrue(startBody.contains("<DBInstanceStatus>starting</DBInstanceStatus>"));

        DbCluster cluster = new DbCluster();
        cluster.setDbClusterIdentifier("aurora");
        cluster.setStatus(DbInstanceStatus.STOPPED);
        when(service.stopDbCluster(eq("aurora"), isNull())).thenReturn(cluster);
        MultivaluedMap<String, String> stopCluster = params();
        stopCluster.add("DBClusterIdentifier", "aurora");
        String clusterBody = (String) handler.handle("StopDBCluster", stopCluster).getEntity();
        assertTrue(clusterBody.contains("<StopDBClusterResult>"));
        assertTrue(clusterBody.contains("<Status>stopped</Status>"));

        assertEquals(400, handler.handle("StopDBInstance", params()).getStatus());
        assertEquals(400, handler.handle("StartDBInstance", params()).getStatus());
        assertEquals(400, handler.handle("StartDBCluster", params()).getStatus());
        assertEquals(400, handler.handle("RebootDBCluster", params()).getStatus());
        verify(service, never()).startDbCluster(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"yes", "", "not-a-boolean"})
    void copyClusterSnapshotRejectsMalformedCopyTagsBeforeServiceCall(String value) {
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterSnapshotIdentifier("target");
        when(service.copyDbClusterSnapshot(anyString(), anyString(), anyBoolean(), anyMap(), isNull()))
                .thenReturn(snapshot);
        MultivaluedMap<String, String> p = params();
        p.putSingle("SourceDBClusterSnapshotIdentifier", "source");
        p.putSingle("TargetDBClusterSnapshotIdentifier", "target");
        p.putSingle("CopyTags", value);

        Response response = handler.handle("CopyDBClusterSnapshot", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
        assertTrue(((String) response.getEntity()).contains("CopyTags must be true or false."));
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void copyClusterSnapshotPreservesCopyTagsValuesAndDefault(String value) {
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterSnapshotIdentifier("target");
        boolean copyTags = Boolean.parseBoolean(value);
        when(service.copyDbClusterSnapshot(eq("source"), eq("target"), eq(copyTags),
                eq(Map.of("owner", "team")), isNull())).thenReturn(snapshot);
        MultivaluedMap<String, String> p = params();
        p.putSingle("SourceDBClusterSnapshotIdentifier", "source");
        p.putSingle("TargetDBClusterSnapshotIdentifier", "target");
        p.putSingle("Tags.Tag.1.Key", "owner");
        p.putSingle("Tags.Tag.1.Value", "team");
        if (value != null) {
            p.putSingle("CopyTags", value);
        }

        Response response = handler.handle("CopyDBClusterSnapshot", p);

        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<DBClusterSnapshotIdentifier>target"));
        verify(service).copyDbClusterSnapshot("source", "target", copyTags, Map.of("owner", "team"), null);
    }

    @Test
    void clusterSnapshotActions_dispatchAndRenderTheClusterSnapshot() {
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterSnapshotIdentifier("csnap");
        snapshot.setDbClusterIdentifier("aurora");
        snapshot.setEngineIdentifier("aurora-postgresql");
        snapshot.setStatus("available");
        snapshot.setPercentProgress(100);
        snapshot.setDbClusterSnapshotArn("arn:aws:rds:us-east-1:000000000000:cluster-snapshot:csnap");
        snapshot.setAvailabilityZones(List.of("us-east-1a"));
        snapshot.setRestoreAccountIds(List.of("all"));
        when(service.createDbClusterSnapshot(eq("csnap"), eq("aurora"), eq(Map.of()), isNull())).thenReturn(snapshot);
        MultivaluedMap<String, String> create = params();
        create.add("DBClusterSnapshotIdentifier", "csnap");
        create.add("DBClusterIdentifier", "aurora");
        Response created = handler.handle("CreateDBClusterSnapshot", create);
        assertEquals(200, created.getStatus());
        String body = (String) created.getEntity();
        assertTrue(body.contains("<CreateDBClusterSnapshotResult>"));
        assertTrue(body.contains("<DBClusterSnapshot>"));
        assertTrue(body.contains("<AvailabilityZone>us-east-1a</AvailabilityZone>"));
        assertTrue(body.contains("<SnapshotType>manual</SnapshotType>"));
        assertTrue(body.contains("<PercentProgress>100</PercentProgress>"));
        assertTrue(body.contains("<DBClusterSnapshotArn>arn:aws:rds:us-east-1:000000000000:cluster-snapshot:csnap</DBClusterSnapshotArn>"));

        when(service.describeDbClusterSnapshots(isNull(), eq("aurora"), isNull(), isNull())).thenReturn(List.of(snapshot));
        MultivaluedMap<String, String> describe = params();
        describe.add("DBClusterIdentifier", "aurora");
        String listBody = (String) handler.handle("DescribeDBClusterSnapshots", describe).getEntity();
        assertTrue(listBody.contains("<DBClusterSnapshots><DBClusterSnapshot>"));

        when(service.describeDbClusterSnapshotAttributes(eq("csnap"), isNull())).thenReturn(snapshot);
        MultivaluedMap<String, String> attrs = params();
        attrs.add("DBClusterSnapshotIdentifier", "csnap");
        String attrBody = (String) handler.handle("DescribeDBClusterSnapshotAttributes", attrs).getEntity();
        assertTrue(attrBody.contains("<DBClusterSnapshotAttributesResult>"));
        assertTrue(attrBody.contains("<AttributeName>restore</AttributeName>"));
        assertTrue(attrBody.contains("<AttributeValue>all</AttributeValue>"));

        assertEquals(400, handler.handle("CreateDBClusterSnapshot", params()).getStatus());
        assertEquals(400, handler.handle("DeleteDBClusterSnapshot", params()).getStatus());
        MultivaluedMap<String, String> restore = params();
        restore.add("DBClusterIdentifier", "restored");
        restore.add("SnapshotIdentifier", "csnap");
        Response missingEngine = handler.handle("RestoreDBClusterFromSnapshot", restore);
        assertEquals(400, missingEngine.getStatus());
        assertTrue(((String) missingEngine.getEntity()).contains("Engine is required."));
    }

    @Test
    void describeDbSnapshotAttributes_returnsRestoreAttribute() {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotIdentifier("mysnap");
        snapshot.setRestoreAccountIds(List.of("111111111111"));
        when(service.describeDbSnapshotAttributes(eq("mysnap"), isNull())).thenReturn(snapshot);

        MultivaluedMap<String, String> p = params();
        p.add("DBSnapshotIdentifier", "mysnap");
        Response response = handler.handle("DescribeDBSnapshotAttributes", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<AttributeName>restore</AttributeName>"));
        assertTrue(body.contains("<AttributeValue>111111111111</AttributeValue>"));
    }

    @Test
    void modifyDbSnapshotAttribute_passesValuesToAddAndRemove() {
        DbSnapshot snapshot = new DbSnapshot();
        snapshot.setDbSnapshotIdentifier("mysnap");
        snapshot.setRestoreAccountIds(List.of("222222222222"));
        when(service.modifyDbSnapshotAttribute(eq("mysnap"), eq("restore"),
                eq(List.of("222222222222")), eq(List.of("111111111111")), isNull())).thenReturn(snapshot);

        MultivaluedMap<String, String> p = params();
        p.add("DBSnapshotIdentifier", "mysnap");
        p.add("AttributeName", "restore");
        p.add("ValuesToAdd.AttributeValue.1", "222222222222");
        p.add("ValuesToRemove.AttributeValue.1", "111111111111");
        Response response = handler.handle("ModifyDBSnapshotAttribute", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<AttributeValue>222222222222</AttributeValue>"));
        verify(service).modifyDbSnapshotAttribute(eq("mysnap"), eq("restore"),
                eq(List.of("222222222222")), eq(List.of("111111111111")), isNull());
    }

    @ParameterizedTest
    @CsvSource({
            "RestoreDBInstanceFromDBSnapshot, MultiAZ",
            "RestoreDBInstanceFromDBSnapshot, EnableIAMDatabaseAuthentication",
            "RestoreDBClusterFromSnapshot, EnableIAMDatabaseAuthentication",
            "RestoreDBClusterToPointInTime, EnableIAMDatabaseAuthentication"
    })
    void restoreBooleanFlagsRejectMalformedValuesBeforeServiceCalls(String action, String parameter) {
        when(service.restoreDbInstanceFromDbSnapshot(any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), any(), any(), any(), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(makeInstance("restored"));
        when(service.restoreDbClusterFromSnapshot(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), anyBoolean(), any(), any())).thenReturn(makeCluster("restored"));
        when(service.restoreDbClusterToPointInTime(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), anyBoolean(), any(), any())).thenReturn(makeCluster("restored"));
        for (String invalid : List.of("yes", "", "not-a-boolean")) {
            MultivaluedMap<String, String> p = params();
            p.putSingle("DBInstanceIdentifier", "restored");
            p.putSingle("DBSnapshotIdentifier", "source");
            p.putSingle("DBClusterIdentifier", "restored");
            p.putSingle("SnapshotIdentifier", "source");
            p.putSingle("SourceDBClusterIdentifier", "source");
            p.putSingle("Engine", "aurora-postgresql");
            p.putSingle("UseLatestRestorableTime", "true");
            p.putSingle(parameter, invalid);

            Response response = handler.handle(action, p);

            assertEquals(400, response.getStatus());
            assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
            assertTrue(((String) response.getEntity()).contains(parameter + " must be true or false."));
            verifyNoInteractions(service);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void restoreInstanceSnapshotPreservesMultiAzValuesAndDefault(String value) {
        boolean enabled = Boolean.parseBoolean(value);
        when(service.restoreDbInstanceFromDbSnapshot(eq("restored"), eq("source"), isNull(), isNull(),
                eq(enabled), isNull(), eq(List.of()), eq(Map.of()), isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull())).thenReturn(makeInstance("restored"));
        when(service.restoreDbInstanceFromDbSnapshot(eq("restored"), eq("source"), isNull(), isNull(),
                eq(enabled), isNull(), eq(List.of()), eq(Map.of()), isNull(), eq(5433), isNull(), isNull(), isNull(),
                isNull(), isNull())).thenReturn(makeInstance("restored"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "restored");
        p.putSingle("DBSnapshotIdentifier", "source");
        if (value != null) {
            p.putSingle("MultiAZ", value);
        }

        assertEquals(200, handler.handle("RestoreDBInstanceFromDBSnapshot", p).getStatus());
        verify(service).restoreDbInstanceFromDbSnapshot("restored", "source", null, null,
                enabled, null, List.of(), Map.of(), null, null, null, null, null, null, null);
        p.putSingle("Port", "5433");
        assertEquals(200, handler.handle("RestoreDBInstanceFromDBSnapshot", p).getStatus());
        verify(service).restoreDbInstanceFromDbSnapshot("restored", "source", null, null,
                enabled, null, List.of(), Map.of(), null, 5433, null, null, null, null, null);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void restoreInstanceSnapshotForwardsIamFlagWithAndWithoutPort(String value) {
        Boolean enabled = value == null ? null : Boolean.parseBoolean(value);
        when(service.restoreDbInstanceFromDbSnapshot(any(), any(), any(), any(), anyBoolean(),
                any(), any(), any(), any(), any(), eq(enabled), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(makeInstance("restored"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBInstanceIdentifier", "restored");
        p.putSingle("DBSnapshotIdentifier", "source");
        if (value != null) {
            p.putSingle("EnableIAMDatabaseAuthentication", value);
        }
        assertEquals(200, handler.handle("RestoreDBInstanceFromDBSnapshot", p).getStatus());
        verify(service).restoreDbInstanceFromDbSnapshot("restored", "source", null, null,
                false, null, List.of(), Map.of(), null, null, enabled, null, null, null, null);
        p.putSingle("Port", "5433");
        assertEquals(200, handler.handle("RestoreDBInstanceFromDBSnapshot", p).getStatus());
        verify(service).restoreDbInstanceFromDbSnapshot("restored", "source", null, null,
                false, null, List.of(), Map.of(), null, 5433, enabled, null, null, null, null);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false", "TrUe", "FaLsE"})
    void restoreClusterActionsPreserveIamValuesAndOmission(String value) {
        Boolean enabled = value == null ? null : Boolean.parseBoolean(value);
        when(service.restoreDbClusterFromSnapshot(eq("restored"), eq("snapshot"), eq("aurora-postgresql"),
                isNull(), isNull(), isNull(), isNull(), isNull(), eq(List.of()), eq(enabled), isNull(),
                eq(false), eq(Map.of()), isNull())).thenReturn(makeCluster("restored"));
        when(service.restoreDbClusterToPointInTime(eq("restored"), eq("source"), isNull(), isNull(),
                isNull(), eq(true), isNull(), isNull(), isNull(), eq(enabled), isNull(),
                eq(false), eq(Map.of()), isNull())).thenReturn(makeCluster("restored"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("DBClusterIdentifier", "restored");
        p.putSingle("SnapshotIdentifier", "snapshot");
        p.putSingle("Engine", "aurora-postgresql");
        if (value != null) {
            p.putSingle("EnableIAMDatabaseAuthentication", value);
        }

        assertEquals(200, handler.handle("RestoreDBClusterFromSnapshot", p).getStatus());
        verify(service).restoreDbClusterFromSnapshot("restored", "snapshot", "aurora-postgresql",
                null, null, null, null, null, List.of(), enabled, null, false, Map.of(), null);
        p.putSingle("SourceDBClusterIdentifier", "source");
        p.putSingle("UseLatestRestorableTime", "true");
        assertEquals(200, handler.handle("RestoreDBClusterToPointInTime", p).getStatus());
        verify(service).restoreDbClusterToPointInTime("restored", "source", null, null, null, true,
                null, null, null, enabled, null, false, Map.of(), null);
    }

    @Test
    void restoreDbInstanceFromDbSnapshot_success() {
        DbInstance instance = makeInstance("mydb");
        when(service.restoreDbInstanceFromDbSnapshot(eq("mydb"), eq("mysnap"), eq("db.t3.large"), eq("us-east-1a"),
                eq(true), eq("my-subnets"), eq(List.of("sg-123")), eq(Map.of("Env", "Prod")), isNull(), isNull(),
                isNull(), isNull(), isNull(), eq(3000), eq("mariadb"))).thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("DBSnapshotIdentifier", "mysnap");
        p.add("DBInstanceClass", "db.t3.large");
        p.add("AvailabilityZone", "us-east-1a");
        p.add("MultiAZ", "true");
        p.add("DBSubnetGroupName", "my-subnets");
        p.add("VpcSecurityGroupIds.VpcSecurityGroupId.1", "sg-123");
        p.add("Tags.Tag.1.Key", "Env");
        p.add("Tags.Tag.1.Value", "Prod");
        p.add("Iops", "3000");
        p.add("Engine", "mariadb");

        Response response = handler.handle("RestoreDBInstanceFromDBSnapshot", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<RestoreDBInstanceFromDBSnapshotResult>"));
        assertTrue(body.contains("<DBInstanceIdentifier>mydb</DBInstanceIdentifier>"));
    }

    /**
     * Exactly one member names what a restore reads: DBSnapshotIdentifier "Can't be specified when
     * DBClusterSnapshotIdentifier is specified. Must be specified when DBClusterSnapshotIdentifier isn't specified."
     * A Multi-AZ DB cluster snapshot named by DBClusterSnapshotIdentifier is restored from.
     */
    @Test
    void restoreDbInstanceFromDbSnapshotReadsTheOneSnapshotTheRequestNames() {
        when(service.restoreDbInstanceFromDbClusterSnapshot(eq("from-cluster"), eq("multi-snap"), isNull(), isNull(),
                eq(false), isNull(), eq(List.of()), eq(Map.of()), isNull(), isNull(), isNull(), isNull(), isNull(),
                eq(2000), isNull())).thenReturn(makeInstance("from-cluster"));
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "from-cluster");
        p.add("DBClusterSnapshotIdentifier", "multi-snap");
        p.add("Iops", "2000");
        assertEquals(200, handler.handle("RestoreDBInstanceFromDBSnapshot", p).getStatus());

        p.add("DBSnapshotIdentifier", "mysnap");
        Response both = handler.handle("RestoreDBInstanceFromDBSnapshot", p);
        assertEquals(400, both.getStatus());
        assertTrue(((String) both.getEntity()).contains("<Code>InvalidParameterCombination</Code>"));
        MultivaluedMap<String, String> neither = params();
        neither.add("DBInstanceIdentifier", "from-nothing");
        Response none = handler.handle("RestoreDBInstanceFromDBSnapshot", neither);
        assertEquals(400, none.getStatus());
        assertTrue(((String) none.getEntity()).contains("<Code>InvalidParameterCombination</Code>"));
        verify(service, never()).restoreDbInstanceFromDbSnapshot(any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void restoreDbInstanceToPointInTimeForwardsTheEngineItNames() {
        ArgumentCaptor<PointInTimeRestoreRequest> pitr = ArgumentCaptor.forClass(PointInTimeRestoreRequest.class);
        when(service.restoreDbInstanceToPointInTime(pitr.capture(), any())).thenReturn(makeInstance("pitr"));
        MultivaluedMap<String, String> p = params();
        p.putSingle("TargetDBInstanceIdentifier", "pitr");
        p.putSingle("SourceDBInstanceIdentifier", "source");
        p.putSingle("UseLatestRestorableTime", "true");
        assertEquals(200, handler.handle("RestoreDBInstanceToPointInTime", p).getStatus());
        assertNull(pitr.getValue().engine());
        p.putSingle("Engine", "postgres");
        assertEquals(200, handler.handle("RestoreDBInstanceToPointInTime", p).getStatus());
        assertEquals("postgres", pitr.getValue().engine());
    }

    // ─────────────── NotFound faults for missing identifiers (AWS parity) ───────────────

    @Test
    void describeDbInstances_missingIdentifierFaultsWithDbInstanceNotFound() {
        when(service.listDbInstances("missing")).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "missing");
        Response response = handler.handle("DescribeDBInstances", p);

        assertEquals(404, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>DBInstanceNotFound</Code>"),
                "Expected DBInstanceNotFound error code, got: " + body);
        assertTrue(body.contains("DBInstance missing not found."),
                "Expected AWS-style message, got: " + body);
    }

    @Test
    void describeDbInstances_filtersFormReturnsEmptyListForMissing() {
        when(service.listDbInstances("missing")).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "db-instance-id");
        p.add("Filters.Filter.1.Values.Value.1", "missing");
        Response response = handler.handle("DescribeDBInstances", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBInstances>"),
                "Filters form must return an empty list, not fault: " + body);
        assertFalse(body.contains("DBInstanceNotFound"));
    }

    @Test
    void describeDbClusters_missingIdentifierFaultsWithDbClusterNotFoundFault() {
        when(service.listDbClusters("missing")).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "missing");
        Response response = handler.handle("DescribeDBClusters", p);

        assertEquals(404, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>DBClusterNotFoundFault</Code>"),
                "Expected DBClusterNotFoundFault error code, got: " + body);
        assertTrue(body.contains("DBCluster missing not found."),
                "Expected AWS-style message, got: " + body);
    }

    @Test
    void describeDbClusters_filtersFormReturnsEmptyListForMissing() {
        when(service.listDbClusters("missing")).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "db-cluster-id");
        p.add("Filters.Filter.1.Values.Value.1", "missing");
        Response response = handler.handle("DescribeDBClusters", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DBClusters>"),
                "Filters form must return an empty list, not fault: " + body);
        assertFalse(body.contains("DBClusterNotFoundFault"));
    }

    // ──────────────────────────── Option groups ────────────────────────────

    @Test
    void createOptionGroup_returnsOptionGroupShape() {
        when(service.createOptionGroup("og1", "mysql", "8.0", "my og", Map.of(), null))
                .thenReturn(makeOptionGroup("og1"));

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        p.add("EngineName", "mysql");
        p.add("MajorEngineVersion", "8.0");
        p.add("OptionGroupDescription", "my og");
        Response response = handler.handle("CreateOptionGroup", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<CreateOptionGroupResult>"), body);
        assertTrue(body.contains("<OptionGroup>"), body);
        assertTrue(body.contains("<OptionGroupName>og1</OptionGroupName>"), body);
        assertTrue(body.contains("<EngineName>mysql</EngineName>"), body);
        assertTrue(body.contains("<MajorEngineVersion>8.0</MajorEngineVersion>"), body);
        assertTrue(body.contains("<OptionGroupDescription>my og</OptionGroupDescription>"), body);
        assertTrue(body.contains(
                "<OptionGroupArn>arn:aws:rds:us-east-1:123456789012:og:og1</OptionGroupArn>"), body);
        assertTrue(body.contains(
                "<AllowsVpcAndNonVpcInstanceMemberships>true</AllowsVpcAndNonVpcInstanceMemberships>"), body);
        assertTrue(body.contains("<Options></Options>"), body);
    }

    @Test
    void createOptionGroup_passesTags() {
        when(service.createOptionGroup(eq("og1"), eq("mysql"), eq("8.0"), eq("my og"),
                eq(Map.of("env", "dev")), isNull()))
                .thenReturn(makeOptionGroup("og1"));

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        p.add("EngineName", "mysql");
        p.add("MajorEngineVersion", "8.0");
        p.add("OptionGroupDescription", "my og");
        p.add("Tags.Tag.1.Key", "env");
        p.add("Tags.Tag.1.Value", "dev");
        Response response = handler.handle("CreateOptionGroup", p);

        assertEquals(200, response.getStatus());
        verify(service).createOptionGroup("og1", "mysql", "8.0", "my og", Map.of("env", "dev"), null);
    }

    @Test
    void createOptionGroup_requiresMandatoryParameters() {
        assertEquals(400, handler.handle("CreateOptionGroup", params()).getStatus());

        MultivaluedMap<String, String> noEngine = params();
        noEngine.add("OptionGroupName", "og1");
        assertEquals(400, handler.handle("CreateOptionGroup", noEngine).getStatus());

        MultivaluedMap<String, String> noVersion = params();
        noVersion.add("OptionGroupName", "og1");
        noVersion.add("EngineName", "mysql");
        assertEquals(400, handler.handle("CreateOptionGroup", noVersion).getStatus());

        MultivaluedMap<String, String> noDescription = params();
        noDescription.add("OptionGroupName", "og1");
        noDescription.add("EngineName", "mysql");
        noDescription.add("MajorEngineVersion", "8.0");
        assertEquals(400, handler.handle("CreateOptionGroup", noDescription).getStatus());

        verify(service, never()).createOptionGroup(any(), any(), any(), any(), any(), any());
    }

    @Test
    void describeOptionGroups_usesOptionGroupsListWrapper() {
        when(service.listOptionGroups(null, null, null, null))
                .thenReturn(List.of(makeOptionGroup("og1")));

        Response response = handler.handle("DescribeOptionGroups", params());

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<OptionGroupsList>"), body);
        assertTrue(body.contains("<OptionGroupsList><OptionGroup>"), body);
        assertTrue(body.contains("</OptionGroup></OptionGroupsList>"), body);
        assertFalse(body.contains("<Marker"), body);
        assertFalse(body.contains("<member>"), body);
    }

    @Test
    void describeOptionGroups_passesFilters() {
        when(service.listOptionGroups("og1", "mysql", "8.0", null)).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        p.add("EngineName", "mysql");
        p.add("MajorEngineVersion", "8.0");
        handler.handle("DescribeOptionGroups", p);

        verify(service).listOptionGroups("og1", "mysql", "8.0", null);
    }

    @Test
    void describeOptionGroups_propagatesNotFoundFault() {
        when(service.listOptionGroups("missing", null, null, null))
                .thenThrow(new AwsException("OptionGroupNotFoundFault",
                        "Option group missing not found.", 404));

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "missing");
        Response response = handler.handle("DescribeOptionGroups", p);

        assertEquals(404, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("OptionGroupNotFoundFault"));
    }

    @Test
    void describeOptionGroups_rendersOptionsWithSettingsAndSecurityGroups() {
        OptionGroup group = makeOptionGroup("og1");
        OptionGroupOption option = new OptionGroupOption("MEMCACHED");
        option.setOptionDescription("Innodb Memcached for MySQL");
        option.setPort(11211);
        option.setOptionSettings(new LinkedHashMap<>(
                Map.of("BACKLOG_QUEUE_LIMIT", "1024")));
        option.setVpcSecurityGroupMemberships(List.of("sg-123"));
        option.setDbSecurityGroupMemberships(List.of("default"));
        group.setOptions(new ArrayList<>(List.of(option)));
        when(service.listOptionGroups(null, null, null, null)).thenReturn(List.of(group));

        Response response = handler.handle("DescribeOptionGroups", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<Options><Option>"), body);
        assertTrue(body.contains("<OptionName>MEMCACHED</OptionName>"), body);
        assertTrue(body.contains(
                "<OptionDescription>Innodb Memcached for MySQL</OptionDescription>"), body);
        assertTrue(body.contains("<Port>11211</Port>"), body);
        assertTrue(body.contains("<Persistent>false</Persistent>"), body);
        assertTrue(body.contains("<Permanent>false</Permanent>"), body);
        assertTrue(body.contains("<OptionSettings><OptionSetting>"
                + "<Name>BACKLOG_QUEUE_LIMIT</Name><Value>1024</Value>"), body);
        assertTrue(body.contains("<VpcSecurityGroupMemberships><VpcSecurityGroupMembership>"
                + "<VpcSecurityGroupId>sg-123</VpcSecurityGroupId>"
                + "<Status>active</Status>"), body);
        assertTrue(body.contains("<DBSecurityGroupMemberships><DBSecurityGroup>"
                + "<DBSecurityGroupName>default</DBSecurityGroupName>"
                + "<Status>authorized</Status>"), body);
    }

    @Test
    void modifyOptionGroup_parsesOptionConfigurations() {
        when(service.modifyOptionGroup(eq("og1"), anyList(), anyList(), isNull()))
                .thenReturn(makeOptionGroup("og1"));

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        p.add("ApplyImmediately", "true");
        p.add("OptionsToInclude.OptionConfiguration.1.OptionName", "MEMCACHED");
        p.add("OptionsToInclude.OptionConfiguration.1.Port", "11211");
        p.add("OptionsToInclude.OptionConfiguration.1.OptionVersion", "1.0");
        p.add("OptionsToInclude.OptionConfiguration.1.OptionSettings.OptionSetting.1.Name",
                "BACKLOG_QUEUE_LIMIT");
        p.add("OptionsToInclude.OptionConfiguration.1.OptionSettings.OptionSetting.1.Value", "1024");
        p.add("OptionsToInclude.OptionConfiguration.1.VpcSecurityGroupMemberships"
                + ".VpcSecurityGroupId.1", "sg-123");
        p.add("OptionsToInclude.OptionConfiguration.1.DBSecurityGroupMemberships"
                + ".DBSecurityGroupName.1", "default");
        Response response = handler.handle("ModifyOptionGroup", p);

        assertEquals(200, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<ModifyOptionGroupResult>"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<OptionGroupOption>> include = ArgumentCaptor.forClass(List.class);
        verify(service).modifyOptionGroup(eq("og1"), include.capture(), anyList(), isNull());
        assertEquals(1, include.getValue().size());
        OptionGroupOption parsed = include.getValue().getFirst();
        assertEquals("MEMCACHED", parsed.getOptionName());
        assertEquals(11211, parsed.getPort());
        assertEquals("1.0", parsed.getOptionVersion());
        assertEquals(Map.of("BACKLOG_QUEUE_LIMIT", "1024"), parsed.getOptionSettings());
        assertEquals(List.of("sg-123"), parsed.getVpcSecurityGroupMemberships());
        assertEquals(List.of("default"), parsed.getDbSecurityGroupMemberships());
    }

    @Test
    void modifyOptionGroup_acceptsLegacyMemberEncodingForOptionsToInclude() {
        when(service.modifyOptionGroup(eq("og1"), anyList(), anyList(), isNull()))
                .thenReturn(makeOptionGroup("og1"));

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        p.add("OptionsToInclude.member.1.OptionName", "MEMCACHED");
        handler.handle("ModifyOptionGroup", p);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<OptionGroupOption>> include = ArgumentCaptor.forClass(List.class);
        verify(service).modifyOptionGroup(eq("og1"), include.capture(), anyList(), isNull());
        assertEquals(1, include.getValue().size());
        assertEquals("MEMCACHED", include.getValue().getFirst().getOptionName());
    }

    /**
     * Options and their settings are read as every Query list is, past a gap in the numbering too, which is what IAM
     * reads the roles an option setting passes from.
     */
    @Test
    void modifyOptionGroup_readsOptionsAndSettingsPastAGap() {
        when(service.modifyOptionGroup(eq("og1"), anyList(), anyList(), isNull()))
                .thenReturn(makeOptionGroup("og1"));

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        p.add("OptionsToInclude.OptionConfiguration.1.OptionName", "SQLSERVER_AUDIT");
        String settings = "OptionsToInclude.OptionConfiguration.1.OptionSettings.OptionSetting.";
        p.add(settings + "1.Name", "ENABLE_COMPRESSION");
        p.add(settings + "1.Value", "true");
        p.add(settings + "3.Name", "IAM_ROLE_ARN");
        p.add(settings + "3.Value", "arn:aws:iam::000000000000:role/audit");
        p.add("OptionsToInclude.OptionConfiguration.3.OptionName", "MEMCACHED");
        handler.handle("ModifyOptionGroup", p);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<OptionGroupOption>> include = ArgumentCaptor.forClass(List.class);
        verify(service).modifyOptionGroup(eq("og1"), include.capture(), anyList(), isNull());
        assertEquals(List.of("SQLSERVER_AUDIT", "MEMCACHED"),
                include.getValue().stream().map(OptionGroupOption::getOptionName).toList());
        assertEquals(Map.of("ENABLE_COMPRESSION", "true", "IAM_ROLE_ARN", "arn:aws:iam::000000000000:role/audit"),
                include.getValue().getFirst().getOptionSettings());
    }

    @Test
    void modifyOptionGroup_parsesOptionsToRemove() {
        when(service.modifyOptionGroup(eq("og1"), anyList(), anyList(), isNull()))
                .thenReturn(makeOptionGroup("og1"));

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        p.add("OptionsToRemove.member.1", "MEMCACHED");
        p.add("OptionsToRemove.member.2", "MARIADB_AUDIT_PLUGIN");
        handler.handle("ModifyOptionGroup", p);

        verify(service).modifyOptionGroup(eq("og1"), anyList(),
                eq(List.of("MEMCACHED", "MARIADB_AUDIT_PLUGIN")), isNull());
    }

    @Test
    void modifyOptionGroup_rejectsNonNumericPort() {
        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        p.add("OptionsToInclude.OptionConfiguration.1.OptionName", "MEMCACHED");
        p.add("OptionsToInclude.OptionConfiguration.1.Port", "not-a-number");
        Response response = handler.handle("ModifyOptionGroup", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("InvalidParameterValue"));
        verify(service, never()).modifyOptionGroup(any(), anyList(), anyList(), any());
    }

    @Test
    void modifyOptionGroup_requiresOptionGroupName() {
        Response response = handler.handle("ModifyOptionGroup", params());

        assertEquals(400, response.getStatus());
        verify(service, never()).modifyOptionGroup(any(), anyList(), anyList(), any());
    }

    @Test
    void deleteOptionGroup_returnsResultlessEnvelope() {
        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        Response response = handler.handle("DeleteOptionGroup", p);

        assertEquals(200, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<DeleteOptionGroupResponse"), body);
        assertFalse(body.contains("<DeleteOptionGroupResult>"), body);
        verify(service).deleteOptionGroup("og1", null);
    }

    @Test
    void deleteOptionGroup_requiresOptionGroupName() {
        Response response = handler.handle("DeleteOptionGroup", params());

        assertEquals(400, response.getStatus());
        verify(service, never()).deleteOptionGroup(any(), any());
    }

    @Test
    void deleteOptionGroup_propagatesInvalidStateFault() {
        doThrow(new AwsException("InvalidOptionGroupStateFault",
                "The option group og1 is in use.", 400))
                .when(service).deleteOptionGroup("og1", null);

        MultivaluedMap<String, String> p = params();
        p.add("OptionGroupName", "og1");
        Response response = handler.handle("DeleteOptionGroup", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("InvalidOptionGroupStateFault"));
    }

    @Test
    void describeDbInstances_includesAttachedOptionGroupMembership() {
        DbInstance instance = makeInstance("mydb");
        instance.setOptionGroupName("og1");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<OptionGroupMemberships><OptionGroupMembership>"
                + "<OptionGroupName>og1</OptionGroupName><Status>in-sync</Status>"), body);
    }

    @Test
    void describeDbInstances_reportsDefaultOptionGroupWhenUnattached() {
        DbInstance instance = makeInstance("mydb");
        instance.setEngineVersion("16.3");
        when(service.listDbInstances(null, null)).thenReturn(List.of(instance));

        Response response = handler.handle("DescribeDBInstances", params());

        String body = (String) response.getEntity();
        assertTrue(body.contains(
                "<OptionGroupName>default:postgres-16</OptionGroupName>"), body);
    }

    @Test
    void createDbInstance_passesOptionGroupName() {
        DbInstance instance = makeInstance("mydb");
        when(service.beginCreateDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), any(), any(), anyBoolean(), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "mysql");
        p.add("OptionGroupName", "og1");
        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(200, response.getStatus());
        verify(service).beginCreateDbInstance(eq("mydb"), eq("mysql"), any(), any(), any(), any(),
                any(), anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(),
                anyBoolean(), any(), any(), anyList(), eq("og1"), any(), anyBoolean(), any(DbInstanceSettings.class), isNull(), isNull(), isNull());
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private static OptionGroup makeOptionGroup(String name) {
        OptionGroup group = new OptionGroup(name, "mysql", "8.0", "my og");
        group.setOptionGroupArn("arn:aws:rds:us-east-1:123456789012:og:" + name);
        return group;
    }

    @Test
    void startExportTask_passesTheRequestAndAnswersWithTheTask() {
        ExportTask task = exportTask("appdb-export", ExportTask.STATUS_STARTING);
        when(exportTaskService.startExportTask(eq("appdb-export"), eq(task.getSourceArn()), eq("exports"),
                eq("items/rds"), eq("arn:aws:iam::000000000000:role/export"), eq("alias/export"),
                eq(List.of("appdb.public.items", "appdb.audit")), eq("us-east-1"))).thenReturn(task);
        MultivaluedMap<String, String> params = params();
        params.add("ExportTaskIdentifier", "appdb-export");
        params.add("SourceArn", task.getSourceArn());
        params.add("S3BucketName", "exports");
        params.add("S3Prefix", "items/rds");
        params.add("IamRoleArn", "arn:aws:iam::000000000000:role/export");
        params.add("KmsKeyId", "alias/export");
        params.add("ExportOnly.member.2", "appdb.audit");
        params.add("ExportOnly.member.1", "appdb.public.items");

        String body = (String) handler.handle("StartExportTask", params, "us-east-1").getEntity();

        assertTrue(body.contains("<StartExportTaskResult><ExportTaskIdentifier>appdb-export</ExportTaskIdentifier>"), body);
        assertTrue(body.contains("<ExportOnly><member>appdb.public.items</member></ExportOnly>"), body);
        assertTrue(body.contains("<SourceType>SNAPSHOT</SourceType>"), body);
        assertTrue(body.contains("<SnapshotTime>2026-10-13T08:00:00Z</SnapshotTime>"), body);
        assertTrue(body.contains("<Status>STARTING</Status>"), body);
        assertTrue(body.contains("<PercentProgress>0</PercentProgress>"), body);
        assertTrue(body.contains("<TotalExtractedDataInGB>0</TotalExtractedDataInGB>"), body);
        assertFalse(body.contains("<TaskEndTime>"), body);
    }

    @Test
    void startExportTask_requiresTheRoleAndTheKey() {
        MultivaluedMap<String, String> params = params();
        params.add("ExportTaskIdentifier", "appdb-export");
        params.add("SourceArn", "arn:aws:rds:us-east-1:000000000000:snapshot:snap");
        params.add("S3BucketName", "exports");

        String body = (String) handler.handle("StartExportTask", params, "us-east-1").getEntity();

        assertTrue(body.contains("IamRoleArn"), body);
        verifyNoInteractions(exportTaskService);
    }

    @Test
    void describeExportTasks_listsEachTaskAndPassesFilters() {
        when(exportTaskService.describeExportTasks(eq(null), eq(null), eq("SNAPSHOT"), any(), eq("us-east-1")))
                .thenReturn(List.of(exportTask("one", ExportTask.STATUS_COMPLETE),
                        exportTask("two", ExportTask.STATUS_IN_PROGRESS)));
        MultivaluedMap<String, String> params = params();
        params.add("SourceType", "SNAPSHOT");
        params.add("Filters.Filter.1.Name", "status");
        params.add("Filters.Filter.1.Values.Value.1", "complete");

        String body = (String) handler.handle("DescribeExportTasks", params, "us-east-1").getEntity();

        assertTrue(body.contains("<ExportTasks><ExportTask><ExportTaskIdentifier>one</ExportTaskIdentifier>"), body);
        assertTrue(body.contains("<ExportTask><ExportTaskIdentifier>two</ExportTaskIdentifier>"), body);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, List<String>>> filters = ArgumentCaptor.forClass(Map.class);
        verify(exportTaskService).describeExportTasks(eq(null), eq(null), eq("SNAPSHOT"), filters.capture(),
                eq("us-east-1"));
        assertEquals(Map.of("status", List.of("complete")), filters.getValue());
    }

    @Test
    void cancelExportTask_answersCanceling() {
        when(exportTaskService.cancelExportTask("appdb-export", "us-east-1"))
                .thenReturn(exportTask("appdb-export", ExportTask.STATUS_CANCELING));
        MultivaluedMap<String, String> params = params();
        params.add("ExportTaskIdentifier", "appdb-export");

        String body = (String) handler.handle("CancelExportTask", params, "us-east-1").getEntity();

        assertTrue(body.contains("<CancelExportTaskResult>"), body);
        assertTrue(body.contains("<Status>CANCELING</Status>"), body);
    }

    @Test
    void exportTaskErrorsKeepTheirRdsCode() {
        when(exportTaskService.cancelExportTask("missing", "us-east-1")).thenThrow(new AwsException(
                "ExportTaskNotFound", "The export task with the ID missing doesn't exist.", 404));
        MultivaluedMap<String, String> params = params();
        params.add("ExportTaskIdentifier", "missing");

        Response response = handler.handle("CancelExportTask", params, "us-east-1");

        assertEquals(404, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>ExportTaskNotFound</Code>"));
    }

    private static ExportTask exportTask(String id, String status) {
        ExportTask task = new ExportTask();
        task.setExportTaskIdentifier(id);
        task.setSourceArn("arn:aws:rds:us-east-1:000000000000:snapshot:appdb-snap");
        task.setSourceType(ExportTask.SOURCE_TYPE_SNAPSHOT);
        task.setExportOnly(List.of("appdb.public.items"));
        task.setSnapshotTime(Instant.parse("2026-10-13T08:00:00Z"));
        task.setTaskStartTime(Instant.parse("2026-10-13T09:00:00Z"));
        task.setS3Bucket("exports");
        task.setStatus(status);
        return task;
    }

    private static MultivaluedMap<String, String> params() {
        return new MultivaluedHashMap<>();
    }

    private static DbInstance makeInstance(String id) {
        DbInstance i = new DbInstance();
        i.setDbInstanceIdentifier(id);
        i.setStatus(DbInstanceStatus.AVAILABLE);
        i.setEngine(DatabaseEngine.POSTGRES);
        i.setEngineVersion("15");
        i.setMasterUsername("admin");
        i.setDbInstanceClass("db.t3.micro");
        i.setAllocatedStorage(20);
        return i;
    }

    private static DbSubnetGroup defaultSubnetGroup() {
        DbSubnetGroup group = new DbSubnetGroup();
        group.setDbSubnetGroupName("default");
        group.setDbSubnetGroupArn("arn:aws:rds:us-east-1:123456789012:subgrp:default");
        group.setVpcId("vpc-default");
        group.setSubnetGroupStatus("Complete");
        group.setSubnetIds(List.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000")));
        group.setSubnetAvailabilityZones(Map.of(Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"), "us-east-1a", Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000"), "us-east-1b"));
        return group;
    }

    private static DbSubnetGroup customSubnetGroup() {
        DbSubnetGroup group = new DbSubnetGroup();
        group.setDbSubnetGroupName("custom-group");
        group.setDbSubnetGroupArn("arn:aws:rds:us-east-1:123456789012:subgrp:custom-group");
        group.setVpcId("vpc-12345678");
        group.setSubnetGroupStatus("Complete");
        group.setSubnetIds(List.of("subnet-a", "subnet-b"));
        group.setSubnetAvailabilityZones(Map.of("subnet-a", "us-east-1a", "subnet-b", "us-east-1b"));
        return group;
    }

    private static DbCluster makeCluster(String id) {
        DbCluster c = new DbCluster();
        c.setDbClusterIdentifier(id);
        c.setStatus(DbInstanceStatus.AVAILABLE);
        c.setEngine(DatabaseEngine.POSTGRES);
        c.setEngineVersion("15");
        c.setMasterUsername("admin");
        return c;
    }

    @Test
    void createDbSubnetGroup_passesCreateTagsToService() {
        DbSubnetGroup group = new DbSubnetGroup();
        group.setDbSubnetGroupName("tagged");
        group.setDbSubnetGroupArn("arn:aws:rds:us-east-1:123456789012:subgrp:tagged");
        when(service.createDbSubnetGroup(eq("tagged"), eq("d"), eq(List.of("subnet-aaa", "subnet-bbb")), isNull(),
                eq(Map.of("Name", "tagged", "env", "tst")))).thenReturn(group);

        MultivaluedMap<String, String> p = params();
        p.add("DBSubnetGroupName", "tagged");
        p.add("DBSubnetGroupDescription", "d");
        p.add("SubnetIds.SubnetIdentifier.1", "subnet-aaa");
        p.add("SubnetIds.SubnetIdentifier.2", "subnet-bbb");
        p.add("Tags.Tag.1.Key", "Name");
        p.add("Tags.Tag.1.Value", "tagged");
        p.add("Tags.Tag.2.Key", "env");
        p.add("Tags.Tag.2.Value", "tst");

        assertEquals(200, handler.handle("CreateDBSubnetGroup", p).getStatus());
        verify(service).createDbSubnetGroup("tagged", "d", List.of("subnet-aaa", "subnet-bbb"), null,
                Map.of("Name", "tagged", "env", "tst"));
    }

    // ──────────────────────────── RDS-family listing ────────────────────────────

    @Test
    void describeDbClusters_listFormIncludesDocumentDbClusters() {
        DbCluster aurora = makeCluster("aurora");
        when(service.listDbClusters(null, null)).thenReturn(List.of(aurora));
        when(docDbHandler.clusterRowsXml(null)).thenReturn(List.of(
                "<DBClusterIdentifier>docs</DBClusterIdentifier><Engine>docdb</Engine>"));

        String body = (String) handler.handle("DescribeDBClusters", params()).getEntity();

        assertTrue(body.contains("<DBClusterIdentifier>aurora</DBClusterIdentifier>"), body);
        assertTrue(body.contains("<DBClusterIdentifier>docs</DBClusterIdentifier>"), body);
    }

    @Test
    void describeDbClusters_identifierFormNeverConsultsDocumentDb() {
        when(service.listDbClusters("aurora", null)).thenReturn(List.of(makeCluster("aurora")));

        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "aurora");
        assertEquals(200, handler.handle("DescribeDBClusters", p).getStatus());

        verify(docDbHandler, never()).clusterRowsXml(any());
    }

    @Test
    void describeDbClusters_engineFilterSelectsAcrossBothStores() {
        DbCluster aurora = makeCluster("aurora");
        aurora.setEngineIdentifier("aurora-postgresql");
        when(service.listDbClusters(null, null)).thenReturn(List.of(aurora));
        when(docDbHandler.clusterRowsXml(null)).thenReturn(List.of(
                "<DBClusterIdentifier>docs</DBClusterIdentifier><Engine>docdb</Engine>"));

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "docdb");
        String body = (String) handler.handle("DescribeDBClusters", p).getEntity();
        assertFalse(body.contains("<DBClusterIdentifier>aurora</DBClusterIdentifier>"), body);
        assertTrue(body.contains("<DBClusterIdentifier>docs</DBClusterIdentifier>"), body);

        p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "Aurora-PostgreSQL");
        body = (String) handler.handle("DescribeDBClusters", p).getEntity();
        assertTrue(body.contains("<DBClusterIdentifier>aurora</DBClusterIdentifier>"), body);
        assertFalse(body.contains("<DBClusterIdentifier>docs</DBClusterIdentifier>"), body);
        verify(docDbHandler, times(1)).clusterRowsXml(any());
    }

    @Test
    void describeDbClusters_idFilterReachesDocumentDbToo() {
        when(service.listDbClusters("docs", null)).thenReturn(List.of());
        when(docDbHandler.clusterRowsXml("docs")).thenReturn(List.of(
                "<DBClusterIdentifier>docs</DBClusterIdentifier><Engine>docdb</Engine>"));

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "db-cluster-id");
        p.add("Filters.Filter.1.Values.Value.1", "docs");
        String body = (String) handler.handle("DescribeDBClusters", p).getEntity();

        assertTrue(body.contains("<DBClusterIdentifier>docs</DBClusterIdentifier>"), body);
    }

    @Test
    void describeDbInstances_listFormIncludesDocumentDbInstancesAndHonoursEngineFilter() {
        DbInstance postgres = makeInstance("pg");
        postgres.setEngine(DatabaseEngine.POSTGRES);
        when(service.listDbInstances(null, null)).thenReturn(List.of(postgres));
        when(docDbHandler.instanceRowsXml(null)).thenReturn(List.of(
                "<DBInstanceIdentifier>docs-1</DBInstanceIdentifier><Engine>docdb</Engine>"));

        String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();
        assertTrue(body.contains("<DBInstanceIdentifier>pg</DBInstanceIdentifier>"), body);
        assertTrue(body.contains("<DBInstanceIdentifier>docs-1</DBInstanceIdentifier>"), body);

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "postgres");
        body = (String) handler.handle("DescribeDBInstances", p).getEntity();
        assertTrue(body.contains("<DBInstanceIdentifier>pg</DBInstanceIdentifier>"), body);
        assertFalse(body.contains("<DBInstanceIdentifier>docs-1</DBInstanceIdentifier>"), body);

        p = params();
        p.add("DBInstanceIdentifier", "pg");
        when(service.listDbInstances("pg", null)).thenReturn(List.of(postgres));
        handler.handle("DescribeDBInstances", p);
        verify(docDbHandler, times(1)).instanceRowsXml(any());
    }

    @Test
    void describeDbClusters_engineFilterIsValidatedAgainstTheFamilysEngineNames() {
        when(service.listDbClusters(null, null)).thenReturn(List.of(makeCluster("aurora")));
        when(docDbHandler.clusterRowsXml(null)).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "nothing");
        Response response = handler.handle("DescribeDBClusters", p);
        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>InvalidParameterValue</Code>"), body);
        assertTrue(body.contains("Unrecognized engine name: nothing"), body);

        // an engine Floci cannot create is still a name AWS knows: an empty list, not a fault
        p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "oracle-ee");
        response = handler.handle("DescribeDBClusters", p);
        assertEquals(200, response.getStatus());
        assertFalse(((String) response.getEntity()).contains("<DBClusterIdentifier>"), (String) response.getEntity());

        p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "bogus");
        response = handler.handle("DescribeDBInstances", p);
        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("Unrecognized engine name: bogus"));
    }

    @Test
    void describeDbInstances_auroraMemberIsFilteredAndReportedByItsAuroraEngineName() {
        DbInstance member = makeInstance("member");
        member.setEngine(DatabaseEngine.POSTGRES);
        member.setEngineIdentifier("aurora-postgresql");
        DbInstance legacy = makeInstance("legacy");
        legacy.setEngine(DatabaseEngine.POSTGRES);
        when(service.listDbInstances(null, null)).thenReturn(List.of(member, legacy));
        when(docDbHandler.instanceRowsXml(null)).thenReturn(List.of());

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "aurora-postgresql");
        String body = (String) handler.handle("DescribeDBInstances", p).getEntity();
        assertTrue(body.contains("<DBInstanceIdentifier>member</DBInstanceIdentifier>"), body);
        assertTrue(body.contains("<Engine>aurora-postgresql</Engine>"), body);
        assertFalse(body.contains("<DBInstanceIdentifier>legacy</DBInstanceIdentifier>"), body);

        p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "postgres");
        body = (String) handler.handle("DescribeDBInstances", p).getEntity();
        assertFalse(body.contains("<DBInstanceIdentifier>member</DBInstanceIdentifier>"), body);
        assertTrue(body.contains("<DBInstanceIdentifier>legacy</DBInstanceIdentifier>"), body);
        assertTrue(body.contains("<Engine>postgres</Engine>"), body);
    }

    @Test
    void describeDbClusters_listFormIncludesNeptuneClustersAndTheEngineFilterSelectsThem() {
        when(service.listDbClusters(null, null)).thenReturn(List.of(makeCluster("aurora")));
        when(docDbHandler.clusterRowsXml(null)).thenReturn(List.of(
                "<DBClusterIdentifier>docs</DBClusterIdentifier><Engine>docdb</Engine>"));
        when(neptuneHandler.clusterRowsXml(null, null)).thenReturn(List.of(
                "<DBClusterIdentifier>graph</DBClusterIdentifier><Engine>neptune</Engine>"));

        String body = (String) handler.handle("DescribeDBClusters", params()).getEntity();
        assertTrue(body.contains("<DBClusterIdentifier>aurora</DBClusterIdentifier>"), body);
        assertTrue(body.contains("<DBClusterIdentifier>docs</DBClusterIdentifier>"), body);
        assertTrue(body.contains("<DBClusterIdentifier>graph</DBClusterIdentifier>"), body);

        MultivaluedMap<String, String> p = params();
        p.add("Filters.Filter.1.Name", "engine");
        p.add("Filters.Filter.1.Values.Value.1", "neptune");
        body = (String) handler.handle("DescribeDBClusters", p).getEntity();
        assertFalse(body.contains("<DBClusterIdentifier>aurora</DBClusterIdentifier>"), body);
        assertFalse(body.contains("<DBClusterIdentifier>docs</DBClusterIdentifier>"), body);
        assertTrue(body.contains("<DBClusterIdentifier>graph</DBClusterIdentifier>"), body);
        verify(docDbHandler, times(1)).clusterRowsXml(any());

        p = params();
        p.add("DBClusterIdentifier", "aurora");
        handler.handle("DescribeDBClusters", p);
        verify(neptuneHandler, times(2)).clusterRowsXml(any(), any());
    }

    @Test
    void describeDbInstances_listFormIncludesNeptuneInstances() {
        when(service.listDbInstances(null, null)).thenReturn(List.of());
        when(docDbHandler.instanceRowsXml(null)).thenReturn(List.of());
        when(neptuneHandler.instanceRowsXml(null, null)).thenReturn(List.of(
                "<DBInstanceIdentifier>graph-1</DBInstanceIdentifier><Engine>neptune</Engine>"));

        String body = (String) handler.handle("DescribeDBInstances", params()).getEntity();
        assertTrue(body.contains("<DBInstanceIdentifier>graph-1</DBInstanceIdentifier>"), body);
    }

    @Test
    void createDbInstance_passesStorageAndBackupSettingsToService() {
        DbInstance instance = makeInstance("mydb");
        when(service.beginCreateDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), any(), any(), anyBoolean(), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("StorageEncrypted", "true");
        p.add("KmsKeyId", "arn:aws:kms:us-east-1:123456789012:key/k1");
        p.add("BackupRetentionPeriod", "7");
        p.add("PreferredBackupWindow", "23:30-00:00");
        p.add("PreferredMaintenanceWindow", "sun:03:08-sun:03:38");
        p.add("CopyTagsToSnapshot", "true");

        assertEquals(200, handler.handle("CreateDBInstance", p).getStatus());

        ArgumentCaptor<DbInstanceSettings> captor = ArgumentCaptor.forClass(DbInstanceSettings.class);
        verify(service).beginCreateDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), any(), any(), anyBoolean(), captor.capture(), isNull(), isNull(), isNull());
        DbInstanceSettings settings = captor.getValue();
        assertEquals(Boolean.TRUE, settings.storageEncrypted());
        assertEquals("arn:aws:kms:us-east-1:123456789012:key/k1", settings.kmsKeyId());
        assertEquals(7, settings.backupRetentionPeriod());
        assertEquals("23:30-00:00", settings.preferredBackupWindow());
        assertEquals("sun:03:08-sun:03:38", settings.preferredMaintenanceWindow());
        assertEquals(Boolean.TRUE, settings.copyTagsToSnapshot());
    }

    @Test
    void createDbInstance_omittedSettingsReachServiceAsNull() {
        DbInstance instance = makeInstance("mydb");
        when(service.beginCreateDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), any(), any(), anyBoolean(), any(DbInstanceSettings.class), isNull(), isNull(), isNull()))
                .thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        handler.handle("CreateDBInstance", p);

        ArgumentCaptor<DbInstanceSettings> captor = ArgumentCaptor.forClass(DbInstanceSettings.class);
        verify(service).beginCreateDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), any(), any(), anyBoolean(), captor.capture(), isNull(), isNull(), isNull());
        assertEquals(DbInstanceSettings.defaults(), captor.getValue());
    }

    @Test
    void createDbInstance_nonNumericBackupRetentionIsAQueryError() {
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("BackupRetentionPeriod", "seven");

        Response response = handler.handle("CreateDBInstance", p);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>InvalidParameterValue</Code>"), body);
        verify(service, never()).beginCreateDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), any(), any(), anyBoolean(), any(DbInstanceSettings.class), isNull(), isNull(), isNull());
    }

    @Test
    void describeDbInstances_emitsStoredStorageAndBackupSettings() {
        DbInstance instance = makeInstance("mydb");
        instance.setStorageEncrypted(true);
        instance.setKmsKeyId("arn:aws:kms:us-east-1:123456789012:key/k1");
        instance.setBackupRetentionPeriod(7);
        instance.setPreferredBackupWindow("23:30-00:00");
        instance.setPreferredMaintenanceWindow("sun:03:08-sun:03:38");
        instance.setCopyTagsToSnapshot(true);
        instance.setDeletionProtection(true);
        when(service.listDbInstances("mydb", null)).thenReturn(List.of(instance));

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        String body = (String) handler.handle("DescribeDBInstances", p).getEntity();

        assertTrue(body.contains("<StorageEncrypted>true</StorageEncrypted>"), body);
        assertTrue(body.contains("<KmsKeyId>arn:aws:kms:us-east-1:123456789012:key/k1</KmsKeyId>"), body);
        assertTrue(body.contains("<BackupRetentionPeriod>7</BackupRetentionPeriod>"), body);
        assertTrue(body.contains("<PreferredBackupWindow>23:30-00:00</PreferredBackupWindow>"), body);
        assertTrue(body.contains("<PreferredMaintenanceWindow>sun:03:08-sun:03:38</PreferredMaintenanceWindow>"), body);
        assertTrue(body.contains("<CopyTagsToSnapshot>true</CopyTagsToSnapshot>"), body);
        assertTrue(body.contains("<DeletionProtection>true</DeletionProtection>"), body);
    }

    @Test
    void describeDbInstances_recordWithoutSettingsReadsAsAwsDefaults() {
        // a record persisted before these fields existed deserializes with them unset
        DbInstance instance = makeInstance("mydb");
        when(service.listDbInstances("mydb", null)).thenReturn(List.of(instance));

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        String body = (String) handler.handle("DescribeDBInstances", p).getEntity();

        assertTrue(body.contains("<StorageEncrypted>false</StorageEncrypted>"), body);
        assertFalse(body.contains("<KmsKeyId>"), body);
        assertTrue(body.contains("<BackupRetentionPeriod>1</BackupRetentionPeriod>"), body);
        assertTrue(body.contains("<PreferredBackupWindow>04:00-06:00</PreferredBackupWindow>"), body);
        assertTrue(body.contains("<PreferredMaintenanceWindow>mon:00:00-mon:03:00</PreferredMaintenanceWindow>"), body);
        assertTrue(body.contains("<CopyTagsToSnapshot>false</CopyTagsToSnapshot>"), body);
        assertTrue(body.contains("<DeletionProtection>false</DeletionProtection>"), body);
    }

    @Test
    void modifyDbInstance_passesBackupSettingsToService() {
        DbInstance instance = makeInstance("mydb");
        when(service.modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), anyList(), isNull(),
                isNull(), isNull(), any(DbInstanceSettings.class), isNull(),
                any(DbInstanceScalingChanges.class), isNull(), isNull())).thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("BackupRetentionPeriod", "3");
        p.add("PreferredBackupWindow", "01:00-01:30");
        p.add("CopyTagsToSnapshot", "true");
        // not part of the ModifyDBInstance shape: encryption is fixed at create
        p.add("StorageEncrypted", "true");
        p.add("KmsKeyId", "arn:aws:kms:us-east-1:123456789012:key/other");
        assertEquals(200, handler.handle("ModifyDBInstance", p).getStatus());

        ArgumentCaptor<DbInstanceSettings> captor = ArgumentCaptor.forClass(DbInstanceSettings.class);
        verify(service).modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), anyList(), isNull(),
                isNull(), isNull(), captor.capture(), isNull(), any(DbInstanceScalingChanges.class), isNull(), isNull());
        assertEquals(new DbInstanceSettings(null, null, 3, "01:00-01:30", null, true), captor.getValue());
    }

    @Test
    void modifyDbInstance_passesScalingChangesToService() {
        DbInstance instance = makeInstance("mydb");
        when(service.modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), anyList(), isNull(),
                isNull(), isNull(), any(DbInstanceSettings.class), isNull(),
                any(DbInstanceScalingChanges.class), isNull(), isNull())).thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("DBInstanceClass", "db.t3.large");
        p.add("AllocatedStorage", "100");
        p.add("EngineVersion", "14.7");
        p.add("AllowMajorVersionUpgrade", "true");
        assertEquals(200, handler.handle("ModifyDBInstance", p).getStatus());

        ArgumentCaptor<DbInstanceScalingChanges> captor =
                ArgumentCaptor.forClass(DbInstanceScalingChanges.class);
        verify(service).modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), anyList(), isNull(),
                isNull(), isNull(), any(DbInstanceSettings.class), isNull(), captor.capture(), isNull(), isNull());
        assertEquals(new DbInstanceScalingChanges("db.t3.large", 100, "14.7", true), captor.getValue());
    }

    @Test
    void modifyDbInstance_leavesScalingChangesUnsetWhenTheRequestOmitsThem() {
        DbInstance instance = makeInstance("mydb");
        when(service.modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), anyList(), isNull(),
                isNull(), isNull(), any(DbInstanceSettings.class), isNull(),
                any(DbInstanceScalingChanges.class), isNull(), isNull())).thenReturn(instance);

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("BackupRetentionPeriod", "3");
        assertEquals(200, handler.handle("ModifyDBInstance", p).getStatus());

        ArgumentCaptor<DbInstanceScalingChanges> captor =
                ArgumentCaptor.forClass(DbInstanceScalingChanges.class);
        verify(service).modifyDbInstance(eq("mydb"), isNull(), isNull(), isNull(), anyList(), isNull(),
                isNull(), isNull(), any(DbInstanceSettings.class), isNull(), captor.capture(), isNull(), isNull());
        assertEquals(DbInstanceScalingChanges.unchanged(), captor.getValue());
    }

    @Test
    void modifyDbInstance_rejectsMalformedAllocatedStorage() {
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("AllocatedStorage", "not-a-number");

        Response response = handler.handle("ModifyDBInstance", p);
        String body = (String) response.getEntity();

        assertEquals(400, response.getStatus());
        assertTrue(body.contains("<Code>InvalidParameterValue</Code>"), body);
        verify(service, never()).modifyDbInstance(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
    }

    @Test
    void unhandledExceptionRendersXmlInternalFailure() {
        when(service.beginCreateDbInstance(any(), any(), any(), any(), any(), any(),
                any(), anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(),
                anyBoolean(), any(), any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("Docker daemon connection failed"));

        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("Engine", "postgres");
        p.add("DBInstanceClass", "db.t3.micro");

        Response response = handler.handle("CreateDBInstance", p);
        assertEquals(500, response.getStatus());
        assertEquals("application/xml", response.getMediaType().toString());

        String body = (String) response.getEntity();
        assertTrue(body.contains("<ErrorResponse xmlns=\"http://rds.amazonaws.com/doc/2014-10-31/\">"), body);
        assertTrue(body.contains("<Type>Receiver</Type>"), body);
        assertTrue(body.contains("<Code>InternalFailure</Code>"), body);
        assertTrue(body.contains("<Message>Unexpected error: Docker daemon connection failed</Message>"), body);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ManageMasterUserPassword=true,MasterUserPassword=Secret123!|InvalidParameterValue|"
                    + "MasterUserPassword and ManageMasterUserPassword are mutually exclusive. "
                    + "Specify only one of these parameters.",
            "MasterUserSecretKmsKeyId=kms-key-1|InvalidParameterCombination|"
                    + "You can't specify MasterUserSecretKmsKeyId without also specifying "
                    + "ManageMasterUserPassword as true."})
    void modifyDbInstanceRefusesInvalidManagedPasswordCombinations(String members, String code, String message) {
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        when(service.getDbInstance(eq("mydb"), any())).thenReturn(makeInstance("mydb"));
        for (String member : members.split(",")) {
            p.add(member.substring(0, member.indexOf('=')), member.substring(member.indexOf('=') + 1));
        }
        Response response = handler.handle("ModifyDBInstance", p);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>" + code + "</Code>"), body);
        assertTrue(body.contains("<Message>" + message.replace("'", "&apos;") + "</Message>"), body);
    }

    @Test
    void modifyDbClusterAnswersTheManagedPasswordConflictBeforeAMissingCluster() {
        when(service.getDbCluster(eq("missing"), any()))
                .thenThrow(new AwsException("DBClusterNotFoundFault", "DBCluster missing not found.", 404));
        MultivaluedMap<String, String> p = params();
        p.add("DBClusterIdentifier", "missing");
        p.add("ManageMasterUserPassword", "true");
        p.add("MasterUserPassword", "Secret123!");

        Response response = handler.handle("ModifyDBCluster", p);

        assertEquals(400, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>InvalidParameterValue</Code>"));
    }

    @Test
    void modifyDbInstanceAcceptsSecretKeyOnAnAlreadyManagedInstance() {
        DbInstance instance = makeInstance("mydb");
        instance.setMasterUserSecretArn("arn:aws:secretsmanager:us-east-1:000000000000:secret:rds!db-123456");
        when(service.getDbInstance(eq("mydb"), any())).thenReturn(instance);
        when(service.modifyDbInstance(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any())).thenReturn(instance);
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("MasterUserSecretKmsKeyId", "kms-key-1");

        assertEquals(200, handler.handle("ModifyDBInstance", p).getStatus());
    }

    @Test
    void modifyDbInstanceAnswersNotFoundBeforeTheSecretKeyRule() {
        when(service.getDbInstance(eq("missing"), any()))
                .thenThrow(new AwsException("DBInstanceNotFound", "DB instance missing not found.", 404));
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "missing");
        p.add("MasterUserSecretKmsKeyId", "kms-key-1");

        Response response = handler.handle("ModifyDBInstance", p);

        assertEquals(404, response.getStatus());
        assertTrue(((String) response.getEntity()).contains("<Code>DBInstanceNotFound</Code>"));
    }

    private Response modifyInstanceManage(boolean managed, String password) {
        DbInstance instance = makeInstance("mydb");
        if (managed) {
            instance.setMasterUserSecretArn("arn:aws:secretsmanager:us-east-1:000000000000:secret:rds!db-123456");
        }
        when(service.getDbInstance(eq("mydb"), any())).thenReturn(instance);
        when(service.modifyDbInstance(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any())).thenReturn(instance);
        MultivaluedMap<String, String> p = params();
        p.add("DBInstanceIdentifier", "mydb");
        p.add("ManageMasterUserPassword", "false");
        if (password != null) {
            p.add("MasterUserPassword", password);
        }
        return handler.handle("ModifyDBInstance", p);
    }

    @Test
    void modifyDbInstanceRefusesUnmanagingWithoutAPassword() {
        Response response = modifyInstanceManage(true, null);

        assertEquals(400, response.getStatus());
        String body = (String) response.getEntity();
        assertTrue(body.contains("<Code>InvalidParameterCombination</Code>"), body);
        assertTrue(body.contains("<Message>You must specify MasterUserPassword when you stop managing the "
                + "master user password with Amazon Web Services Secrets Manager.</Message>"), body);
    }

    @Test
    void modifyDbInstanceRefusesUnmanagingWithABlankPasswordAsInvalidValue() {
        // A supplied blank value is a password-policy failure, not a missing parameter, and it must be
        // refused before the managed secret is released with no replacement.
        for (String blank : new String[] {"", "   ", "abc"}) {
            Response response = modifyInstanceManage(true, blank);

            assertEquals(400, response.getStatus());
            String body = (String) response.getEntity();
            assertTrue(body.contains("<Code>InvalidParameterValue</Code>"), body);
            assertTrue(body.contains("The parameter MasterUserPassword is not a valid password"), body);
        }
    }

    @Test
    void modifyDbInstanceAcceptsUnmanagingWithAPassword() {
        assertEquals(200, modifyInstanceManage(true, "Other123!").getStatus());
    }

    @Test
    void modifyDbInstanceAcceptsFalseWithoutAPasswordOnAnUnmanagedInstance() {
        assertEquals(200, modifyInstanceManage(false, null).getStatus());
    }

    @Test
    void createIntegration_rejectsIncompleteEncryptionContextEntry() {
        MultivaluedMap<String, String> missingValue = params();
        missingValue.add("IntegrationName", "orders-zero-etl");
        missingValue.add("SourceArn", "arn:aws:rds:us-east-1:000000000000:cluster:orders-src");
        missingValue.add("TargetArn", "arn:aws:redshift-serverless:us-east-1:000000000000:namespace/ns-1");
        missingValue.add("KMSKeyId", "alias/orders");
        missingValue.add("AdditionalEncryptionContext.entry.1.key", "purpose");

        Response missingValueResponse = handler.handle("CreateIntegration", missingValue);
        assertEquals(400, missingValueResponse.getStatus());
        assertTrue(((String) missingValueResponse.getEntity()).contains("<Code>InvalidParameterValue</Code>"));

        MultivaluedMap<String, String> missingKey = params();
        missingKey.add("IntegrationName", "orders-zero-etl");
        missingKey.add("SourceArn", "arn:aws:rds:us-east-1:000000000000:cluster:orders-src");
        missingKey.add("TargetArn", "arn:aws:redshift-serverless:us-east-1:000000000000:namespace/ns-1");
        missingKey.add("KMSKeyId", "alias/orders");
        missingKey.add("AdditionalEncryptionContext.entry.1.value", "analytics");

        Response missingKeyResponse = handler.handle("CreateIntegration", missingKey);
        assertEquals(400, missingKeyResponse.getStatus());
        assertTrue(((String) missingKeyResponse.getEntity()).contains("<Code>InvalidParameterValue</Code>"));

        verifyNoInteractions(integrationService);
    }
}
