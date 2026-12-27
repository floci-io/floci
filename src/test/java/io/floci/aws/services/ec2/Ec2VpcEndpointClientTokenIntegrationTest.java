package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateVpcEndpointResponse;
import software.amazon.awssdk.services.ec2.model.VpcEndpoint;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** CreateVpcEndpoint's ClientToken through the Java SDK, which sends one only when the caller sets it. */
@QuarkusTest
class Ec2VpcEndpointClientTokenIntegrationTest {

    private static final String S3 = "com.amazonaws.us-east-1.s3";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aRetryReturnsTheFirstEndpointAndAnotherRequestIsAMismatch() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1, endpoint)) {
            String vpc = ec2.createVpc(r -> r.cidrBlock("10.208.0.0/16")).vpc().vpcId();
            String token = UUID.randomUUID().toString();
            try {
                CreateVpcEndpointResponse first = ec2.createVpcEndpoint(r -> r.vpcId(vpc).serviceName(S3)
                        .clientToken(token));
                CreateVpcEndpointResponse retry = ec2.createVpcEndpoint(r -> r.vpcId(vpc).serviceName(S3)
                        .clientToken(token));

                assertEquals(token, first.clientToken());
                assertEquals(token, retry.clientToken());
                assertEquals(first.vpcEndpoint().vpcEndpointId(), retry.vpcEndpoint().vpcEndpointId());
                assertAwsError("IdempotentParameterMismatch", 400, () -> ec2.createVpcEndpoint(r -> r.vpcId(vpc)
                        .serviceName("com.amazonaws.us-east-1.dynamodb").clientToken(token)));
                assertEquals(List.of(first.vpcEndpoint().vpcEndpointId()), endpointIds(ec2, vpc));
            } finally {
                List<String> created = endpointIds(ec2, vpc);
                if (!created.isEmpty()) {
                    ec2.deleteVpcEndpoints(r -> r.vpcEndpointIds(created));
                }
                ec2.deleteVpc(r -> r.vpcId(vpc));
            }
        }
    }

    private static List<String> endpointIds(Ec2Client ec2, String vpc) {
        return ec2.describeVpcEndpoints().vpcEndpoints().stream()
                .filter(e -> vpc.equals(e.vpcId()))
                .map(VpcEndpoint::vpcEndpointId)
                .toList();
    }
}
