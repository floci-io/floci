package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;

import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A NextToken Floci never issued is rejected, each operation in the wording AWS gives it, but only when the account
 * holds an Auto Scaling group in the region: AWS validates the token no earlier.
 */
@QuarkusTest
class AutoScalingInvalidNextTokenIntegrationTest {

    private static final String TOKEN = "not-a-real-pagination-token-xyz";

    @Test
    void describeScalingActivitiesRejectsAnUnknownToken() {
        withGroup("515151515151", client -> {
            assertNotNull(client.describeScalingActivities(r -> r.maxRecords(1)).activities());
            AutoScalingException e = assertThrows(AutoScalingException.class,
                    () -> client.describeScalingActivities(r -> r.nextToken(TOKEN)));
            assertEquals("InvalidNextToken", e.awsErrorDetails().errorCode());
            assertEquals("The token '" + TOKEN + "' was invalid", e.awsErrorDetails().errorMessage());
        });
    }

    @Test
    void describeAutoScalingInstancesRejectsAnUnknownToken() {
        withGroup("515151515152", client -> {
            assertNotNull(client.describeAutoScalingInstances().autoScalingInstances());
            AutoScalingException e = assertThrows(AutoScalingException.class,
                    () -> client.describeAutoScalingInstances(r -> r.nextToken(TOKEN)));
            assertEquals("InvalidNextToken", e.awsErrorDetails().errorCode());
            assertEquals("The token '" + TOKEN + "' is invalid", e.awsErrorDetails().errorMessage());
        });
    }

    @Test
    void aTokenWithAnXmlForbiddenCharacterStillGetsAParseableError() {
        withGroup("515151515155", client -> {
            AutoScalingException e = assertThrows(AutoScalingException.class,
                    () -> client.describeScalingActivities(r -> r.nextToken("bad\u0001token")));
            assertEquals("InvalidNextToken", e.awsErrorDetails().errorCode());
            assertEquals("The token 'bad\uFFFDtoken' was invalid", e.awsErrorDetails().errorMessage());
        });
    }

    @Test
    void aBlankTokenIsTakenAsAbsent() {
        withGroup("515151515153", client -> {
            assertNotNull(client.describeScalingActivities(r -> r.nextToken(" ")).activities());
            assertNotNull(client.describeAutoScalingInstances(r -> r.nextToken(" ")).autoScalingInstances());
        });
    }

    @Test
    void theTokenIsIgnoredWhenTheAccountHoldsNoGroup() {
        try (AutoScalingClient client = AwsTestClients.create(
                AutoScalingClient.builder(), "515151515154", Region.AP_SOUTH_1)) {
            assertNotNull(client.describeScalingActivities(r -> r.nextToken(TOKEN)).activities());
            assertNotNull(client.describeAutoScalingInstances(r -> r.nextToken(TOKEN)).autoScalingInstances());
        }
    }

    private static void withGroup(String account, Consumer<AutoScalingClient> body) {
        String name = "next-token-" + UUID.randomUUID();
        try (AutoScalingClient client = AwsTestClients.create(
                AutoScalingClient.builder(), account, Region.US_EAST_1)) {
            client.createLaunchConfiguration(r -> r.launchConfigurationName(name)
                    .imageId("ami-12345678").instanceType("t3.micro"));
            try {
                client.createAutoScalingGroup(r -> r.autoScalingGroupName(name).launchConfigurationName(name)
                        .minSize(0).maxSize(1).desiredCapacity(0).availabilityZones("us-east-1a"));
                try {
                    body.accept(client);
                } finally {
                    client.deleteAutoScalingGroup(r -> r.autoScalingGroupName(name).forceDelete(true));
                }
            } finally {
                client.deleteLaunchConfiguration(r -> r.launchConfigurationName(name));
            }
        }
    }
}
