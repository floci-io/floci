package io.floci.aws.services.rds;

import io.floci.aws.services.rds.RdsService.PerformanceInsightsSettings;
import io.floci.aws.services.rds.RdsService.PostgresTelemetryTarget;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.DbClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsPerformanceInsightsIntegrationTest {

    private static final String ACCOUNT = "135792468027";
    private static final String REGION = "us-east-1";
    private static final String INSTANCE = "insights-standalone";
    private static final String CLUSTER = "insights-aurora";
    private static final String WRITER = "insights-aurora-writer";
    private static final String READER = "insights-aurora-reader";

    @Inject
    RdsService service;

    @AfterEach
    void cleanUp() {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT)) {
            for (String id : List.of(INSTANCE, READER, WRITER)) {
                try {
                    rds.deleteDBInstance(b -> b.dbInstanceIdentifier(id).skipFinalSnapshot(true));
                } catch (DbInstanceNotFoundException ignored) {
                    // This test may have deleted or never created this instance.
                }
            }
            try {
                rds.deleteDBCluster(b -> b.dbClusterIdentifier(CLUSTER).skipFinalSnapshot(true));
            } catch (DbClusterNotFoundException ignored) {
                // Standalone tests do not create the cluster.
            }
        }
    }

    @Test
    void standaloneModifyControlsCollectionAndDropsSamplesFromDisabledTargets() {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT)) {
            DBInstance instance = rds.createDBInstance(b -> b.dbInstanceIdentifier(INSTANCE).engine("postgres")
                    .dbInstanceClass("db.t3.micro").allocatedStorage(20)
                    .masterUsername("testadmin").masterUserPassword("TestPassword123")).dbInstance();
            assertTrue(targets().isEmpty());

            assertAwsError("InvalidParameterCombination", 400, () -> rds.modifyDBInstance(b -> b
                    .dbInstanceIdentifier(INSTANCE).databaseInsightsMode("advanced").enablePerformanceInsights(true)
                    .performanceInsightsRetentionPeriod(93)));
            assertTrue(targets().isEmpty());

            rds.modifyDBInstance(b -> b.dbInstanceIdentifier(INSTANCE).databaseInsightsMode("advanced")
                    .enablePerformanceInsights(true).performanceInsightsRetentionPeriod(465).applyImmediately(true));
            DBInstance enabled = describe(rds, INSTANCE);
            assertEquals("advanced", enabled.databaseInsightsModeAsString());
            assertEquals(465, enabled.performanceInsightsRetentionPeriod());
            assertTrue(enabled.performanceInsightsEnabled());
            PostgresTelemetryTarget target = targets().getFirst();
            assertEquals(instance.dbiResourceId(), target.resourceId());
            assertEquals(new PerformanceInsightsSettings(true, 465, "advanced"), target.settings());

            List<PostgresTelemetryTarget> published = new ArrayList<>();
            service.publishPostgresTelemetrySample(target, published::add);
            assertEquals(List.of(target), published);

            rds.modifyDBInstance(b -> b.dbInstanceIdentifier(INSTANCE).databaseInsightsMode("standard")
                    .enablePerformanceInsights(false).applyImmediately(true));
            assertFalse(describe(rds, INSTANCE).performanceInsightsEnabled());
            assertNull(describe(rds, INSTANCE).performanceInsightsRetentionPeriod());
            assertTrue(targets().isEmpty());
            service.publishPostgresTelemetrySample(target, published::add);
            assertEquals(List.of(target), published);
        }
    }

    @Test
    void clusterSettingsApplyToExistingAndNewMembersAndSurviveWriterChanges() {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT)) {
            rds.createDBCluster(b -> b.dbClusterIdentifier(CLUSTER).engine("aurora-postgresql")
                    .masterUsername("testadmin").masterUserPassword("TestPassword123"));
            DBInstance writer = createMember(rds, WRITER, true);
            assertEquals(writer.dbiResourceId(), targets().getFirst().resourceId());

            rds.modifyDBCluster(b -> b.dbClusterIdentifier(CLUSTER).databaseInsightsMode("standard")
                    .enablePerformanceInsights(false).applyImmediately(true));
            assertTrue(targets().isEmpty());
            assertFalse(describe(rds, WRITER).performanceInsightsEnabled());

            rds.modifyDBCluster(b -> b.dbClusterIdentifier(CLUSTER).databaseInsightsMode("advanced")
                    .enablePerformanceInsights(true).performanceInsightsRetentionPeriod(465).applyImmediately(true));
            PostgresTelemetryTarget original = targets().getFirst();
            DBInstance reader = createMember(rds, READER, false);
            assertNotEquals(writer.dbiResourceId(), reader.dbiResourceId());
            assertEquals(List.of(original), targets());
            for (String id : List.of(WRITER, READER)) {
                DBInstance member = describe(rds, id);
                assertEquals("advanced", member.databaseInsightsModeAsString());
                assertTrue(member.performanceInsightsEnabled());
                assertEquals(465, member.performanceInsightsRetentionPeriod());
            }

            rds.failoverDBCluster(b -> b.dbClusterIdentifier(CLUSTER).targetDBInstanceIdentifier(READER));
            assertEquals(List.of(reader.dbiResourceId()), targets().stream().map(PostgresTelemetryTarget::resourceId).toList());
            List<PostgresTelemetryTarget> published = new ArrayList<>();
            service.publishPostgresTelemetrySample(original, published::add);
            assertTrue(published.isEmpty());

            rds.deleteDBInstance(b -> b.dbInstanceIdentifier(READER).skipFinalSnapshot(true));
            assertEquals(List.of(writer.dbiResourceId()), targets().stream().map(PostgresTelemetryTarget::resourceId).toList());
        }
    }

    private List<PostgresTelemetryTarget> targets() {
        return service.postgresTelemetryTargets().stream().filter(target -> ACCOUNT.equals(target.account())).toList();
    }

    private static DBInstance createMember(RdsClient rds, String id, boolean enabled) {
        return rds.createDBInstance(b -> b.dbInstanceIdentifier(id).dbClusterIdentifier(CLUSTER)
                .engine("aurora-postgresql").dbInstanceClass("db.r6g.large")
                .enablePerformanceInsights(enabled)).dbInstance();
    }

    private static DBInstance describe(RdsClient rds, String id) {
        return rds.describeDBInstances(b -> b.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }
}
