package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A NextToken Floci never issued is rejected, each operation in the wording AWS gives it. */
@QuarkusTest
class AutoScalingInvalidNextTokenIntegrationTest {

    private static final String TOKEN = "not-a-real-pagination-token-xyz";

    @Test
    void describeScalingActivitiesRejectsAnUnknownToken() {
        try (AutoScalingClient client = AwsTestClients.create(
                AutoScalingClient.builder(), "515151515151", Region.US_EAST_1)) {
            assertNotNull(client.describeScalingActivities(r -> r.maxRecords(1)).activities());
            AutoScalingException e = assertThrows(AutoScalingException.class,
                    () -> client.describeScalingActivities(r -> r.nextToken(TOKEN)));
            assertEquals("InvalidNextToken", e.awsErrorDetails().errorCode());
            assertEquals("The token '" + TOKEN + "' was invalid", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void describeAutoScalingInstancesRejectsAnUnknownToken() {
        try (AutoScalingClient client = AwsTestClients.create(
                AutoScalingClient.builder(), "515151515151", Region.US_EAST_1)) {
            assertNotNull(client.describeAutoScalingInstances().autoScalingInstances());
            AutoScalingException e = assertThrows(AutoScalingException.class,
                    () -> client.describeAutoScalingInstances(r -> r.nextToken(TOKEN)));
            assertEquals("InvalidNextToken", e.awsErrorDetails().errorCode());
            assertEquals("The token '" + TOKEN + "' is invalid", e.awsErrorDetails().errorMessage());
        }
    }
}
