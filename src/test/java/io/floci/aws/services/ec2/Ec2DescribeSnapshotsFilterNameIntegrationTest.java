package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeSnapshotsResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** DescribeSnapshots refuses filter names AWS does not accept, as DescribeInstances does. */
@QuarkusTest
class Ec2DescribeSnapshotsFilterNameIntegrationTest {

    private static final String UNKNOWN = "floci-test-unknown-snapshot-filter";

    @Test
    void unknownFilterNameIsRejected() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter unknown = Filter.builder().name(UNKNOWN).values("match").build();

            Ec2Exception thrown = assertThrows(Ec2Exception.class,
                    () -> client.describeSnapshots(request -> request.filters(unknown)));

            assertEquals(400, thrown.statusCode());
            assertEquals("InvalidParameterValue", thrown.awsErrorDetails().errorCode());
            assertEquals("The filter '" + UNKNOWN + "' is invalid",
                    thrown.awsErrorDetails().errorMessage());
        }
    }

    /**
     * Documented filter names the snapshot matcher does not evaluate must stay accepted: rejecting
     * one would be stricter than the emulator's own matching.
     */
    @Test
    void documentedNamesTheEmulatorDoesNotEvaluateAreStillAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter encrypted = Filter.builder().name("encrypted").values("true").build();
            Filter ownerAlias = Filter.builder().name("owner-alias").values("amazon").build();
            Filter startTime = Filter.builder().name("start-time").values("2024-01-01T00:00:00Z").build();
            Filter storageTier = Filter.builder().name("storage-tier").values("standard").build();
            Filter transferType = Filter.builder().name("transfer-type").values("standard").build();

            DescribeSnapshotsResponse response = client.describeSnapshots(
                    request -> request.filters(encrypted, ownerAlias, startTime, storageTier, transferType));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }

    @Test
    void tagFiltersAreStillAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter tag = Filter.builder().name("tag:Name").values("none").build();
            Filter tagKey = Filter.builder().name("tag-key").values("Name").build();
            Filter tagValue = Filter.builder().name("tag-value").values("none").build();

            DescribeSnapshotsResponse response = client.describeSnapshots(
                    request -> request.filters(tag, tagKey, tagValue));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }
}
