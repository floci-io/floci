package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.CloudWatchException;
import software.amazon.awssdk.services.cloudwatch.model.GetOTelEnrichmentResponse;
import software.amazon.awssdk.services.cloudwatch.model.OTelEnrichmentMetricSelector;
import software.amazon.awssdk.services.cloudwatch.model.OTelEnrichmentStatus;
import software.amazon.awssdk.services.cloudwatch.model.ResourceNotFoundException;
import software.amazon.awssdk.services.observabilityadmin.ObservabilityAdminClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CloudWatch OTel enrichment")
class CloudWatchOTelEnrichmentTest {

    // An account of its own: test classes run concurrently, and another one toggles resource tags for telemetry in
    // the default account.
    private static final StaticCredentialsProvider ACCOUNT =
            StaticCredentialsProvider.create(AwsBasicCredentials.create("747474747474", "test"));

    @Test
    @DisplayName("starts tag enrichment once resource tags for telemetry run, updates and stops it")
    void enrichmentLifecycle() {
        try (CloudWatchClient cloudWatch = CloudWatchClient.builder().endpointOverride(TestFixtures.endpoint())
                     .region(TestFixtures.region()).credentialsProvider(ACCOUNT).build();
             ObservabilityAdminClient admin = ObservabilityAdminClient.builder()
                     .endpointOverride(TestFixtures.endpoint())
                     .region(TestFixtures.region()).credentialsProvider(ACCOUNT).build()) {
            assertThat(cloudWatch.getOTelEnrichment(request -> { }).status()).isEqualTo(OTelEnrichmentStatus.STOPPED);
            assertThatThrownBy(() -> cloudWatch.startOTelEnrichment(request -> { }))
                    .isInstanceOf(CloudWatchException.class)
                    .satisfies(e -> assertThat(((CloudWatchException) e).statusCode()).isEqualTo(400));

            admin.startTelemetryEnrichment(request -> { });
            try {
                cloudWatch.startOTelEnrichment(request -> request.includeFilters(OTelEnrichmentMetricSelector.builder()
                        .namespace("AWS/EC2").metricNames("CPUUtilization").build()));
                GetOTelEnrichmentResponse running = cloudWatch.getOTelEnrichment(request -> { });
                assertThat(running.status()).isEqualTo(OTelEnrichmentStatus.RUNNING);
                assertThat(running.includeFilters()).singleElement()
                        .satisfies(filter -> assertThat(filter.namespace()).isEqualTo("AWS/EC2"));

                cloudWatch.updateOTelEnrichment(request -> request.includeFilters(OTelEnrichmentMetricSelector.builder()
                        .namespace("AWS/Lambda").build()));
                assertThat(cloudWatch.getOTelEnrichment(request -> { }).includeFilters()).singleElement()
                        .satisfies(filter -> assertThat(filter.namespace()).isEqualTo("AWS/Lambda"));
            } finally {
                cloudWatch.stopOTelEnrichment(request -> { });
                admin.stopTelemetryEnrichment(request -> { });
            }

            assertThat(cloudWatch.getOTelEnrichment(request -> { }).status()).isEqualTo(OTelEnrichmentStatus.STOPPED);
            assertThatThrownBy(() -> cloudWatch.updateOTelEnrichment(request -> { }))
                    .isInstanceOf(ResourceNotFoundException.class)
                    .hasMessageContaining("OTel enrichment is not enabled for this account");
        }
    }
}
