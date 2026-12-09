package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DescribeInstances refuses filter names AWS does not accept, before it looks at MaxResults. */
@QuarkusTest
class Ec2DescribeInstancesFilterNameIntegrationTest {

    private static final String UNKNOWN = "floci-test-unknown-filter";

    private static Filter unknownFilter() {
        return Filter.builder().name(UNKNOWN).values("match").build();
    }

    @Test
    void unknownFilterNameIsRejected() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Ec2Exception thrown = assertThrows(Ec2Exception.class,
                    () -> client.describeInstances(request -> request.filters(unknownFilter())));

            assertEquals(400, thrown.statusCode());
            assertEquals("InvalidParameterValue", thrown.awsErrorDetails().errorCode());
            assertEquals("The filter '" + UNKNOWN + "' is invalid", thrown.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void filterNameErrorPrecedesTheMaxResultsMinimum() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Ec2Exception thrown = assertThrows(Ec2Exception.class,
                    () -> client.describeInstances(request -> request.filters(unknownFilter()).maxResults(4)));

            assertEquals("InvalidParameterValue", thrown.awsErrorDetails().errorCode());
            assertEquals("The filter '" + UNKNOWN + "' is invalid", thrown.awsErrorDetails().errorMessage());
            assertFalse(thrown.getMessage().contains("maxResults"), thrown.getMessage());
        }
    }

    @Test
    void documentedNamesTheEmulatorDoesNotEvaluateAreStillAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter architecture = Filter.builder().name("architecture").values("x86_64").build();
            Filter keyName = Filter.builder().name("key-name").values("none").build();

            DescribeInstancesResponse response = client.describeInstances(
                    request -> request.filters(architecture, keyName));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }

    @Test
    void aliasesTagsAndTagValuesAreStillAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter availabilityZone = Filter.builder().name("availabilityZone").values("us-east-1a").build();
            Filter tag = Filter.builder().name("tag:Name").values("none").build();
            Filter tagValue = Filter.builder().name("tag-value").values("none").build();

            DescribeInstancesResponse response = client.describeInstances(
                    request -> request.filters(availabilityZone, tag, tagValue));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }

    /**
     * The reservation specification filters are documented for DescribeInstances even though this
     * emulator does not evaluate them, so the allowlist has to carry all three: a client filtering
     * by reservation preference, target reservation or target resource-group ARN must not be told
     * its filter name is invalid.
     */
    @Test
    void capacityReservationSpecificationFiltersAreAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter preference = Filter.builder()
                    .name("capacity-reservation-specification.capacity-reservation-preference")
                    .values("open").build();
            Filter targetId = Filter.builder()
                    .name("capacity-reservation-specification.capacity-reservation-target.capacity-reservation-id")
                    .values("cr-00000000000000000").build();
            Filter targetGroup = Filter.builder()
                    .name("capacity-reservation-specification.capacity-reservation-target"
                            + ".capacity-reservation-resource-group-arn")
                    .values("arn:aws:resource-groups:us-east-1:000000000000:group/fixture").build();

            DescribeInstancesResponse response = client.describeInstances(
                    request -> request.filters(preference, targetId, targetGroup));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }
}
