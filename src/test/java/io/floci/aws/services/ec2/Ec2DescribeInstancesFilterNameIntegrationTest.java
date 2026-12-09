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
            assertTrue(thrown.getMessage().contains("The filter '" + UNKNOWN + "' is invalid"),
                    thrown.getMessage());
        }
    }

    @Test
    void filterNameErrorPrecedesTheMaxResultsMinimum() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Ec2Exception thrown = assertThrows(Ec2Exception.class,
                    () -> client.describeInstances(request -> request.filters(unknownFilter()).maxResults(4)));

            assertEquals("InvalidParameterValue", thrown.awsErrorDetails().errorCode());
            assertTrue(thrown.getMessage().contains("The filter '" + UNKNOWN + "' is invalid"),
                    thrown.getMessage());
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
}
