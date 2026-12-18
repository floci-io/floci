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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsPerformanceInsightsIntegrationTest {

    private static final String ACCOUNT = "135792468027";
    private static final String REGION = "us-east-1";

    private final String suffix = UUID.randomUUID().toString();
    private final String instanceId = "insights-standalone-" + suffix;
    private final String otherInstanceId = "insights-unrelated-" + suffix;
    private final String clusterId = "insights-aurora-" + suffix;
    private final String writerId = "insights-writer-" + suffix;
    private final String readerId = "insights-reader-" + suffix;

    @Inject
    RdsService service;

    @AfterEach
    void cleanUp() {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT)) {
            for (String id : List.of(instanceId, otherInstanceId, readerId, writerId)) {
                try {
                    rds.deleteDBInstance(b -> b.dbInstanceIdentifier(id).skipFinalSnapshot(true));
                } catch (DbInstanceNotFoundException ignored) {
                    // This test may have deleted or never created this instance.
                }
            }
            try {
                rds.deleteDBCluster(b -> b.dbClusterIdentifier(clusterId).skipFinalSnapshot(true));
            } catch (DbClusterNotFoundException ignored) {
                // Standalone tests do not create the cluster.
            }
        }
    }

    @Test
    void standaloneModifyControlsCollectionAndDropsSamplesFromDisabledTargets() {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT)) {
            DBInstance instance = rds.createDBInstance(b -> b.dbInstanceIdentifier(instanceId).engine("postgres")
                    .dbInstanceClass("db.t3.micro").allocatedStorage(20)
                    .masterUsername("testadmin").masterUserPassword("TestPassword123")).dbInstance();
            assertTrue(targets().isEmpty());

            assertAwsError("InvalidParameterCombination", 400, () -> rds.modifyDBInstance(b -> b
                    .dbInstanceIdentifier(instanceId).databaseInsightsMode("advanced").enablePerformanceInsights(true)
                    .performanceInsightsRetentionPeriod(93)));
            assertTrue(targets().isEmpty());

            rds.modifyDBInstance(b -> b.dbInstanceIdentifier(instanceId).databaseInsightsMode("advanced")
                    .enablePerformanceInsights(true).performanceInsightsRetentionPeriod(465).applyImmediately(true));
            DBInstance enabled = describe(rds, instanceId);
            assertEquals("advanced", enabled.databaseInsightsModeAsString());
            assertEquals(465, enabled.performanceInsightsRetentionPeriod());
            assertTrue(enabled.performanceInsightsEnabled());
            PostgresTelemetryTarget target = targets().getFirst();
            assertEquals(instance.dbiResourceId(), target.resourceId());
            assertEquals(new PerformanceInsightsSettings(true, 465, "advanced"), target.settings());

            List<PostgresTelemetryTarget> published = new ArrayList<>();
            service.publishPostgresTelemetrySample(target, published::add);
            assertEquals(List.of(target), published);

            rds.modifyDBInstance(b -> b.dbInstanceIdentifier(instanceId).databaseInsightsMode("standard")
                    .enablePerformanceInsights(false).applyImmediately(true));
            assertFalse(describe(rds, instanceId).performanceInsightsEnabled());
            assertNull(describe(rds, instanceId).performanceInsightsRetentionPeriod());
            assertTrue(targets().isEmpty());
            service.publishPostgresTelemetrySample(target, published::add);
            assertEquals(List.of(target), published);

            rds.modifyDBInstance(b -> b.dbInstanceIdentifier(instanceId).databaseInsightsMode("advanced")
                    .enablePerformanceInsights(true).performanceInsightsRetentionPeriod(465).applyImmediately(true));
            PostgresTelemetryTarget reenabled = targets().getFirst();
            assertEquals(target.settings(), reenabled.settings());
            service.publishPostgresTelemetrySample(target, published::add);
            service.publishPostgresTelemetrySample(reenabled, published::add);
            assertEquals(List.of(target, reenabled), published);
        }
    }

    @Test
    void disablingWaitsForPublicationWithoutBlockingAnUnrelatedInstance() throws Exception {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT);
             ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String id : List.of(instanceId, otherInstanceId)) {
                rds.createDBInstance(b -> b.dbInstanceIdentifier(id).engine("postgres")
                        .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("testadmin")
                        .masterUserPassword("TestPassword123").enablePerformanceInsights(true));
            }
            PostgresTelemetryTarget target = targets().stream()
                    .filter(candidate -> candidate.instanceId().equals(instanceId)).findFirst().orElseThrow();
            CountDownLatch publishing = new CountDownLatch(1);
            CountDownLatch finishPublication = new CountDownLatch(1);
            List<PostgresTelemetryTarget> published = new ArrayList<>();
            Future<?> publication = workers.submit(() -> service.publishPostgresTelemetrySample(target, current -> {
                publishing.countDown();
                await(finishPublication);
                published.add(current);
            }));
            Future<?> disabling;
            try {
                await(publishing);
                CountDownLatch disableStarted = new CountDownLatch(1);
                disabling = workers.submit(() -> {
                    disableStarted.countDown();
                    rds.modifyDBInstance(b -> b.dbInstanceIdentifier(instanceId)
                            .enablePerformanceInsights(false).applyImmediately(true));
                });
                await(disableStarted);
                assertThrows(TimeoutException.class, () -> disabling.get(250, TimeUnit.MILLISECONDS));
                workers.submit(() -> rds.modifyDBInstance(b -> b.dbInstanceIdentifier(otherInstanceId)
                        .enablePerformanceInsights(false).applyImmediately(true))).get(5, TimeUnit.SECONDS);
                assertEquals(List.of(target), workers.submit(this::targets).get(5, TimeUnit.SECONDS));
            } finally {
                finishPublication.countDown();
            }
            publication.get(5, TimeUnit.SECONDS);
            disabling.get(5, TimeUnit.SECONDS);
            service.publishPostgresTelemetrySample(target, published::add);
            assertEquals(List.of(target), published);
            assertTrue(targets().isEmpty());
        }
    }

    @Test
    void clusterSettingsApplyToExistingAndNewMembersAndSurviveWriterChanges() {
        try (RdsClient rds = rdsClient(REGION, ACCOUNT)) {
            rds.createDBCluster(b -> b.dbClusterIdentifier(clusterId).engine("aurora-postgresql")
                    .masterUsername("testadmin").masterUserPassword("TestPassword123"));
            assertAwsError("InvalidParameterCombination", 400, () -> rds.createDBInstance(b -> b
                    .dbInstanceIdentifier(readerId).dbClusterIdentifier(clusterId).engine("aurora-postgresql")
                    .dbInstanceClass("db.r6g.large").databaseInsightsMode("advanced")
                    .enablePerformanceInsights(false).performanceInsightsRetentionPeriod(7)));
            DBInstance writer = createMember(rds, writerId, true);
            PostgresTelemetryTarget initial = targets().getFirst();
            assertEquals(writer.dbiResourceId(), initial.resourceId());

            rds.modifyDBCluster(b -> b.dbClusterIdentifier(clusterId).databaseInsightsMode("standard")
                    .enablePerformanceInsights(false).applyImmediately(true));
            assertTrue(targets().isEmpty());
            assertFalse(describe(rds, writerId).performanceInsightsEnabled());

            rds.modifyDBCluster(b -> b.dbClusterIdentifier(clusterId).databaseInsightsMode("standard")
                    .enablePerformanceInsights(true).performanceInsightsRetentionPeriod(7).applyImmediately(true));
            List<PostgresTelemetryTarget> published = new ArrayList<>();
            service.publishPostgresTelemetrySample(initial, published::add);
            assertTrue(published.isEmpty());

            rds.modifyDBCluster(b -> b.dbClusterIdentifier(clusterId).databaseInsightsMode("advanced")
                    .enablePerformanceInsights(true).performanceInsightsRetentionPeriod(465).applyImmediately(true));
            PostgresTelemetryTarget original = targets().getFirst();
            DBInstance reader = createMember(rds, readerId, false);
            assertNotEquals(writer.dbiResourceId(), reader.dbiResourceId());
            assertEquals(List.of(original), targets());
            assertAwsError("InvalidParameterCombination", 400, () -> rds.modifyDBInstance(b -> b
                    .dbInstanceIdentifier(writerId).databaseInsightsMode("advanced")
                    .enablePerformanceInsights(false).performanceInsightsRetentionPeriod(7).applyImmediately(true)));
            for (String id : List.of(writerId, readerId)) {
                DBInstance member = describe(rds, id);
                assertEquals("advanced", member.databaseInsightsModeAsString());
                assertTrue(member.performanceInsightsEnabled());
                assertEquals(465, member.performanceInsightsRetentionPeriod());
            }

            rds.failoverDBCluster(b -> b.dbClusterIdentifier(clusterId).targetDBInstanceIdentifier(readerId));
            assertEquals(List.of(reader.dbiResourceId()), targets().stream().map(PostgresTelemetryTarget::resourceId).toList());
            service.publishPostgresTelemetrySample(original, published::add);
            assertTrue(published.isEmpty());

            rds.deleteDBInstance(b -> b.dbInstanceIdentifier(readerId).skipFinalSnapshot(true));
            assertEquals(List.of(writer.dbiResourceId()), targets().stream().map(PostgresTelemetryTarget::resourceId).toList());
        }
    }

    private List<PostgresTelemetryTarget> targets() {
        return service.postgresTelemetryTargets().stream()
                .filter(target -> ACCOUNT.equals(target.account()) && target.instanceId().endsWith(suffix)).toList();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for the concurrent RDS operation", e);
        }
    }

    private DBInstance createMember(RdsClient rds, String id, boolean enabled) {
        return rds.createDBInstance(b -> b.dbInstanceIdentifier(id).dbClusterIdentifier(clusterId)
                .engine("aurora-postgresql").dbInstanceClass("db.r6g.large")
                .enablePerformanceInsights(enabled)).dbInstance();
    }

    private static DBInstance describe(RdsClient rds, String id) {
        return rds.describeDBInstances(b -> b.dbInstanceIdentifier(id)).dbInstances().getFirst();
    }
}
