package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The transit gateway describes' MaxResults and filter-name refusals, as an SDK client sees them. */
@QuarkusTest
class Ec2TransitGatewayDescribeSdkIntegrationTest {

    private interface Describe {
        void call(Ec2Client client, Integer maxResults, Filter filter);
    }

    private static final Map<String, Describe> DESCRIBES = Map.of(
            "DescribeTransitGateways", (c, m, f) -> c.describeTransitGateways(
                    r -> r.maxResults(m).filters(f == null ? List.of() : List.of(f))),
            "DescribeTransitGatewayAttachments", (c, m, f) -> c.describeTransitGatewayAttachments(
                    r -> r.maxResults(m).filters(f == null ? List.of() : List.of(f))),
            "DescribeTransitGatewayVpcAttachments", (c, m, f) -> c.describeTransitGatewayVpcAttachments(
                    r -> r.maxResults(m).filters(f == null ? List.of() : List.of(f))),
            "DescribeTransitGatewayConnects", (c, m, f) -> c.describeTransitGatewayConnects(
                    r -> r.maxResults(m).filters(f == null ? List.of() : List.of(f))),
            "DescribeTransitGatewayPeeringAttachments", (c, m, f) -> c.describeTransitGatewayPeeringAttachments(
                    r -> r.maxResults(m).filters(f == null ? List.of() : List.of(f))),
            "DescribeTransitGatewayRouteTables", (c, m, f) -> c.describeTransitGatewayRouteTables(
                    r -> r.maxResults(m).filters(f == null ? List.of() : List.of(f))));

    private static void refused(String action, Describe describe, Integer maxResults, Filter filter,
                                String code, String message) {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Ec2Exception thrown = assertThrows(Ec2Exception.class,
                    () -> describe.call(client, maxResults, filter), action);
            assertEquals(400, thrown.statusCode(), action);
            assertEquals(code, thrown.awsErrorDetails().errorCode(), action);
            assertEquals(message, thrown.awsErrorDetails().errorMessage(), action);
        }
    }

    @Test
    void maxResultsOutsideFiveToThousandIsRefusedOnEveryDescribe() {
        DESCRIBES.entrySet().forEach(e -> {
            refused(e.getKey(), e.getValue(), 100000, null, "InvalidParameterValue",
                    "Value (100000) for parameter MaxResults is invalid. ");
            refused(e.getKey(), e.getValue(), 4, null, "InvalidMaxResults",
                    "Value ( 4 ) for parameter maxResults is invalid. Expecting a value greater than or equal to 5.");
            refused(e.getKey(), e.getValue(), 0, null, "InvalidParameter",
                    "value 0 for MaxResults is less than required minimum 5");
        });
    }

    @Test
    void unknownFilterNameIsRefusedOnEveryDescribe() {
        Filter unknown = Filter.builder().name("not-a-real-filter").values("x").build();
        DESCRIBES.forEach((action, describe) -> refused(action, describe, null, unknown,
                "InvalidParameterValue", "Value (not-a-real-filter) for parameter Filter is invalid. "));
    }

    @Test
    void boundsAndModeledFiltersAreAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter state = Filter.builder().name("state").values("available").build();
            DESCRIBES.values().forEach(describe -> {
                describe.call(client, 5, null);
                describe.call(client, 1000, null);
            });
            client.describeTransitGateways(r -> r.filters(state));
        }
    }

    @Test
    void thePolicyTableAssociationFilterIsAcceptedAndMatchesNothing() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            assertEquals(List.of(), client.describeTransitGatewayAttachments(r -> r.filters(
                    f -> f.name("association.transit-gateway-policy-table-id").values("ptb-1")))
                    .transitGatewayAttachments());
        }
    }
}
