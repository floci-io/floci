package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeVolumesResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** DescribeVolumes refuses filter names AWS does not accept, as DescribeInstances does. */
@QuarkusTest
class Ec2DescribeVolumesFilterNameIntegrationTest {

    private static final String UNKNOWN = "floci-test-unknown-volume-filter";

    @Test
    void unknownFilterNameIsRejected() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter unknown = Filter.builder().name(UNKNOWN).values("match").build();

            Ec2Exception thrown = assertThrows(Ec2Exception.class,
                    () -> client.describeVolumes(request -> request.filters(unknown)));

            assertEquals(400, thrown.statusCode());
            assertEquals("InvalidParameterValue", thrown.awsErrorDetails().errorCode());
            assertEquals("The filter '" + UNKNOWN + "' is invalid",
                    thrown.awsErrorDetails().errorMessage());
        }
    }

    /**
     * The attachment and operator filters are documented for DescribeVolumes although this emulator
     * does not evaluate them, so they have to stay accepted rather than being told they are invalid.
     */
    @Test
    void documentedNamesTheEmulatorDoesNotEvaluateAreStillAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter device = Filter.builder().name("attachment.device").values("/dev/sda1").build();
            Filter managed = Filter.builder().name("operator.managed").values("false").build();
            Filter zoneId = Filter.builder().name("availability-zone-id").values("use1-az1").build();

            DescribeVolumesResponse response = client.describeVolumes(
                    request -> request.filters(device, managed, zoneId));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }

    @Test
    void tagFiltersAreStillAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter tag = Filter.builder().name("tag:Name").values("none").build();
            Filter tagKey = Filter.builder().name("tag-key").values("Name").build();
            Filter tagValue = Filter.builder().name("tag-value").values("none").build();

            DescribeVolumesResponse response = client.describeVolumes(
                    request -> request.filters(tag, tagKey, tagValue));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }
}
