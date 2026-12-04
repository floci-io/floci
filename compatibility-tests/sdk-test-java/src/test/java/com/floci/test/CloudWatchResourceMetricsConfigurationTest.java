package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.CloudWatchException;
import software.amazon.awssdk.services.cloudwatch.model.ConflictException;
import software.amazon.awssdk.services.cloudwatch.model.ResourceMetricSelection;
import software.amazon.awssdk.services.cloudwatch.model.ResourceMetricsConfiguration;
import software.amazon.awssdk.services.cloudwatch.model.ResourceNotFoundException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CloudWatch resource metrics configuration")
class CloudWatchResourceMetricsConfigurationTest {

    // An account of its own, so no other test class touches the same configurations.
    private static final String ACCOUNT_ID = "797979797979";
    private static final StaticCredentialsProvider ACCOUNT =
            StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCOUNT_ID, "test"));

    @Test
    @DisplayName("creates, reads, replaces and deletes the configuration of a replication group")
    void configurationLifecycle() {
        try (CloudWatchClient cloudWatch = client()) {
            String arn = "arn:aws:elasticache:" + TestFixtures.region() + ":" + ACCOUNT_ID
                    + ":replicationgroup:compat-lifecycle";
            ResourceMetricSelection memory = ResourceMetricSelection.builder()
                    .includeMetrics("valkey.memory.used").build();

            ResourceMetricsConfiguration created = cloudWatch.createResourceMetricsConfiguration(request -> request
                    .resourceArn(arn).metricSelections(memory)).resourceMetricsConfiguration();
            try {
                assertThat(created.resourceArn()).isEqualTo(arn);
                assertThat(created.metricSelections()).singleElement()
                        .satisfies(selection -> assertThat(selection.includeMetrics())
                                .containsExactly("valkey.memory.used"));
                assertThat(created.createdAt()).isNotNull();
                assertThatThrownBy(() -> cloudWatch.createResourceMetricsConfiguration(request -> request
                        .resourceArn(arn))).isInstanceOf(ConflictException.class);

                ResourceMetricsConfiguration replaced = cloudWatch.updateResourceMetricsConfiguration(request ->
                        request.resourceArn(arn)).resourceMetricsConfiguration();
                assertThat(replaced.hasMetricSelections()).isFalse();
                assertThat(replaced.createdAt()).isEqualTo(created.createdAt());
                assertThat(cloudWatch.getResourceMetricsConfiguration(request -> request.resourceArn(arn))
                        .resourceMetricsConfiguration().hasMetricSelections()).isFalse();
            } finally {
                cloudWatch.deleteResourceMetricsConfiguration(request -> request.resourceArn(arn));
            }

            assertThatThrownBy(() -> cloudWatch.getResourceMetricsConfiguration(request -> request.resourceArn(arn)))
                    .isInstanceOf(ResourceNotFoundException.class)
                    .hasMessageContaining("The named resource does not exist.");
        }
    }

    @Test
    @DisplayName("refuses a resource type without detailed monitoring as a ValidationError")
    void unsupportedResourceType() {
        try (CloudWatchClient cloudWatch = client()) {
            String table = "arn:aws:dynamodb:" + TestFixtures.region() + ":" + ACCOUNT_ID + ":table/compat";

            assertThatThrownBy(() -> cloudWatch.getResourceMetricsConfiguration(request -> request.resourceArn(table)))
                    .isInstanceOf(CloudWatchException.class)
                    .hasMessageContaining("Unsupported resource type")
                    .satisfies(e -> {
                        CloudWatchException refused = (CloudWatchException) e;
                        assertThat(refused.statusCode()).isEqualTo(400);
                        assertThat(refused.awsErrorDetails().errorCode()).isEqualTo("ValidationError");
                    });
        }
    }

    private static CloudWatchClient client() {
        return CloudWatchClient.builder().endpointOverride(TestFixtures.endpoint())
                .region(TestFixtures.region()).credentialsProvider(ACCOUNT).build();
    }
}
