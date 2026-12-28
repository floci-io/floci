package com.floci.test;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.pi.PiClient;
import software.amazon.awssdk.services.pi.model.DescribeDimensionKeysResponse;
import software.amazon.awssdk.services.pi.model.GetResourceMetricsResponse;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DbInstanceNotFoundException;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RDS Performance Insights")
class PiTest {

    @Test
    void readsMetricsDimensionsAndMetadataThroughTheSdk() {
        Assumptions.assumeFalse(TestFixtures.isRealAws(), "Uses a disposable emulator DB instance");
        String instanceId = TestFixtures.uniqueName("pi-sdk");
        try (RdsClient rds = TestFixtures.rdsClient(); PiClient pi = TestFixtures.piClient()) {
            try {
                String resourceId = rds.createDBInstance(b -> b.dbInstanceIdentifier(instanceId).engine("postgres")
                        .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("testadmin")
                        .masterUserPassword("TestPassword123").enablePerformanceInsights(true))
                        .dbInstance().dbiResourceId();
                assertThat(pi.getResourceMetadata(b -> b.serviceType("RDS").identifier(resourceId)).identifier())
                        .isEqualTo(resourceId);

                assertThat(pi.listAvailableResourceMetrics(b -> b.serviceType("RDS").identifier(resourceId)
                        .metricTypes("db")).metrics()).extracting(metric -> metric.metric())
                        .containsExactly("db.load", "db.sampledload");
                assertThat(pi.listAvailableResourceDimensions(b -> b.serviceType("RDS").identifier(resourceId)
                        .metrics("db.load")).metricDimensions()).singleElement()
                        .satisfies(metric -> assertThat(metric.groups()).anySatisfy(
                                group -> assertThat(group.group()).isEqualTo("db.sql")));

                Instant end = Instant.ofEpochSecond(Instant.now().getEpochSecond()).minusSeconds(60);
                Instant start = end.minusSeconds(10);
                GetResourceMetricsResponse metrics = pi.getResourceMetrics(b -> b.serviceType("RDS")
                        .identifier(resourceId).startTime(start).endTime(end).periodInSeconds(1)
                        .metricQueries(query -> query.metric("db.load.avg")));
                assertThat(metrics.alignedStartTime()).isEqualTo(start);
                assertThat(metrics.alignedEndTime()).isEqualTo(end);
                assertThat(metrics.metricList()).singleElement().satisfies(series -> {
                    assertThat(series.key().metric()).isEqualTo("db.load.avg");
                    assertThat(series.dataPoints()).isEmpty();
                });

                DescribeDimensionKeysResponse dimensions = pi.describeDimensionKeys(b -> b.serviceType("RDS")
                        .identifier(resourceId).startTime(start).endTime(end).periodInSeconds(1)
                        .metric("db.load.avg").groupBy(group -> group.group("db.sql")));
                assertThat(dimensions.alignedStartTime()).isEqualTo(start);
                assertThat(dimensions.keys()).isEmpty();
                assertThat(pi.getDimensionKeyDetails(b -> b.serviceType("RDS").identifier(resourceId).group("db.sql")
                        .groupIdentifier("missing-sql-id")).dimensions()).singleElement().satisfies(detail -> {
                    assertThat(detail.dimension()).isEqualTo("db.sql.statement");
                    assertThat(detail.statusAsString()).isEqualTo("UNAVAILABLE");
                });
            } finally {
                try {
                    rds.deleteDBInstance(b -> b.dbInstanceIdentifier(instanceId).skipFinalSnapshot(true));
                } catch (DbInstanceNotFoundException ignored) {
                    // Setup may have failed before the instance was created.
                }
            }
        }
    }
}
