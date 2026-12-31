package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CustomerGateway;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.GatewayType;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagDescription;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Customer gateways, driven by the AWS SDK. Each test uses its own account. */
@QuarkusTest
class Ec2CustomerGatewayIntegrationTest {

    @Test
    void aGatewayIsCreatedDescribedAndDeleted() {
        try (Ec2Client ec2 = ec2("111100000501")) {
            CustomerGateway created = ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1)
                    .ipAddress("198.51.100.7").bgpAsn(65010).deviceName("edge-1")
                    .tagSpecifications(t -> t.resourceType(ResourceType.CUSTOMER_GATEWAY)
                            .tags(Tag.builder().key("Name").value("branch-office").build())))
                    .customerGateway();
            String id = created.customerGatewayId();
            assertTrue(id.startsWith("cgw-"), id);
            assertEquals("available", created.state());
            assertEquals("ipsec.1", created.type());
            assertEquals("198.51.100.7", created.ipAddress());
            assertEquals("65010", created.bgpAsn());
            assertNull(created.bgpAsnExtended());
            assertEquals("edge-1", created.deviceName());
            assertEquals(List.of("Name=branch-office"), tags(created));

            CustomerGateway described = ec2.describeCustomerGateways(r -> r.customerGatewayIds(id))
                    .customerGateways().get(0);
            assertEquals(created, described);

            List<TagDescription> tagged = ec2.describeTags(r -> r.filters(
                    Filter.builder().name("resource-id").values(id).build())).tags();
            assertEquals(ResourceType.CUSTOMER_GATEWAY, tagged.get(0).resourceType());

            ec2.deleteCustomerGateway(r -> r.customerGatewayId(id));
            CustomerGateway deleted = ec2.describeCustomerGateways(r -> r.customerGatewayIds(id))
                    .customerGateways().get(0);
            assertEquals("deleted", deleted.state());
            assertEquals("ipsec.1", deleted.type());
            assertEquals("198.51.100.7", deleted.ipAddress());
            assertEquals("65010", deleted.bgpAsn());
            assertEquals(List.of(), deleted.tags());
            assertEquals(List.of(id), ids(ec2, Filter.builder().name("state").values("deleted").build()));
            assertEquals(List.of(), ids(ec2, Filter.builder().name("state").values("available").build()));

            ec2.deleteCustomerGateway(r -> r.customerGatewayId(id));
            assertEquals("deleted", ec2.describeCustomerGateways(r -> r.customerGatewayIds(id))
                    .customerGateways().get(0).state());
        }
    }

    @Test
    void anExtendedAsnIsReturnedAloneAndAnIdenticalRequestReturnsTheSameGateway() {
        try (Ec2Client ec2 = ec2("111100000502")) {
            CustomerGateway created = ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1)
                    .ipAddress("198.51.100.8").bgpAsnExtended(4_200_000_000L)).customerGateway();
            assertNull(created.bgpAsn());
            assertEquals("4200000000", created.bgpAsnExtended());

            CustomerGateway again = ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1)
                    .ipAddress("198.51.100.8").bgpAsnExtended(4_200_000_000L)).customerGateway();
            assertEquals(created.customerGatewayId(), again.customerGatewayId());
            assertEquals(1, ec2.describeCustomerGateways(r -> { }).customerGateways().size());
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void theDeprecatedPublicIpParameterSetsTheAddress() {
        try (Ec2Client ec2 = ec2("111100000503")) {
            CustomerGateway created = ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1)
                    .publicIp("198.51.100.9").bgpAsn(65020)).customerGateway();

            assertEquals("198.51.100.9", created.ipAddress());
        }
    }

    @Test
    void filtersSelectGateways() {
        try (Ec2Client ec2 = ec2("111100000504")) {
            String first = ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1).ipAddress("198.51.100.10")
                    .bgpAsn(65030).tagSpecifications(t -> t.resourceType(ResourceType.CUSTOMER_GATEWAY)
                            .tags(Tag.builder().key("site").value("north").build())))
                    .customerGateway().customerGatewayId();
            String second = ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1).ipAddress("198.51.100.11")
                    .bgpAsnExtended(4_100_000_000L)).customerGateway().customerGatewayId();

            assertEquals(List.of(first), ids(ec2, Filter.builder().name("bgp-asn").values("65030").build()));
            assertEquals(List.of(second), ids(ec2, Filter.builder().name("bgp-asn").values("4100000000").build()));
            assertEquals(List.of(second), ids(ec2, Filter.builder().name("ip-address").values("198.51.100.11").build()));
            assertEquals(List.of(first), ids(ec2, Filter.builder().name("tag:site").values("north").build()));
            assertEquals(List.of(first), ids(ec2, Filter.builder().name("tag-key").values("site").build()));
            assertEquals(List.of(first), ids(ec2, Filter.builder().name("customer-gateway-id").values(first).build()));
            assertEquals(2, ids(ec2, Filter.builder().name("state").values("available").build()).size());
            assertEquals(2, ids(ec2, Filter.builder().name("type").values("ipsec.1").build()).size());

            Ec2Exception unknown = assertThrows(Ec2Exception.class,
                    () -> ids(ec2, Filter.builder().name("vpn-id").values("x").build()));
            assertEquals("InvalidParameterValue", unknown.awsErrorDetails().errorCode());
        }
    }

    @Test
    void invalidRequestsAreRefused() {
        try (Ec2Client ec2 = ec2("111100000505")) {
            Ec2Exception both = assertThrows(Ec2Exception.class, () -> ec2.createCustomerGateway(r -> r
                    .type(GatewayType.IPSEC_1).ipAddress("198.51.100.12").bgpAsn(65040)
                    .bgpAsnExtended(4_200_000_000L)));
            assertEquals("InvalidParameterCombination", both.awsErrorDetails().errorCode());

            Ec2Exception address = assertThrows(Ec2Exception.class, () -> ec2.createCustomerGateway(r -> r
                    .type(GatewayType.IPSEC_1).ipAddress("not-an-address").bgpAsn(65040)));
            assertEquals("InvalidParameterValue", address.awsErrorDetails().errorCode());

            Ec2Exception blankCertificate = assertThrows(Ec2Exception.class, () -> ec2.createCustomerGateway(r -> r
                    .type(GatewayType.IPSEC_1).certificateArn(" ").bgpAsn(65040)));
            assertEquals("MissingParameter", blankCertificate.awsErrorDetails().errorCode());

            Ec2Exception zeroAsn = assertThrows(Ec2Exception.class, () -> ec2.createCustomerGateway(r -> r
                    .type(GatewayType.IPSEC_1).ipAddress("198.51.100.12").bgpAsn(0)));
            assertEquals("InvalidParameterValue", zeroAsn.awsErrorDetails().errorCode());
            assertEquals("Value (0) for parameter bgpAsn is invalid. Invalid Format.",
                    zeroAsn.awsErrorDetails().errorMessage());

            Ec2Exception unknownId = assertThrows(Ec2Exception.class,
                    () -> ec2.deleteCustomerGateway(r -> r.customerGatewayId("cgw-0000000000000000f")));
            assertEquals("InvalidCustomerGatewayID.NotFound", unknownId.awsErrorDetails().errorCode());

            Ec2Exception dryRun = assertThrows(Ec2Exception.class, () -> ec2.createCustomerGateway(r -> r
                    .type(GatewayType.IPSEC_1).ipAddress("198.51.100.12").bgpAsn(65040).dryRun(true)));
            assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
            assertEquals(List.of(), ec2.describeCustomerGateways(r -> { }).customerGateways());
        }
    }

    @Test
    void createTagsFindsTheGatewayFirst() {
        try (Ec2Client ec2 = ec2("111100000506"); Ec2Client other = ec2("111100000507")) {
            String id = ec2.createCustomerGateway(r -> r.type(GatewayType.IPSEC_1).ipAddress("198.51.100.13")
                    .bgpAsn(65050)).customerGateway().customerGatewayId();
            Tag tag = Tag.builder().key("team").value("net").build();

            ec2.createTags(r -> r.resources(id).tags(tag));
            assertEquals(List.of("team=net"), tags(ec2.describeCustomerGateways(r -> r.customerGatewayIds(id))
                    .customerGateways().get(0)));

            Ec2Exception elsewhere = assertThrows(Ec2Exception.class,
                    () -> other.createTags(r -> r.resources(id).tags(tag)));
            assertEquals("InvalidCustomerGatewayID.NotFound", elsewhere.awsErrorDetails().errorCode());

            ec2.deleteCustomerGateway(r -> r.customerGatewayId(id));
            Ec2Exception gone = assertThrows(Ec2Exception.class,
                    () -> ec2.createTags(r -> r.resources(id).tags(tag)));
            assertEquals("InvalidCustomerGatewayID.NotFound", gone.awsErrorDetails().errorCode());
            assertEquals(List.of(), ec2.describeTags(r -> r.filters(
                    Filter.builder().name("resource-id").values(id).build())).tags());
        }
    }

    @Test
    void aTagSpecificationForAnotherResourceTypeIsRefused() {
        try (Ec2Client ec2 = ec2("111100000508")) {
            Ec2Exception wrongType = assertThrows(Ec2Exception.class, () -> ec2.createCustomerGateway(r -> r
                    .type(GatewayType.IPSEC_1).ipAddress("198.51.100.14").bgpAsn(65060)
                    .tagSpecifications(t -> t.resourceType(ResourceType.INSTANCE)
                            .tags(Tag.builder().key("Name").value("edge").build()))));
            assertEquals("InvalidParameterValue", wrongType.awsErrorDetails().errorCode());
            assertEquals(List.of(), ec2.describeCustomerGateways(r -> { }).customerGateways());
        }
    }

    @Test
    void describeAnswersCertificatePinningAndCreateDoesNot() {
        String auth = EnforcementFixtures.auth("111100000509", "ec2");
        String id = given().header("Authorization", auth)
                .formParam("Action", "CreateCustomerGateway").formParam("Version", "2016-11-15")
                .formParam("Type", "ipsec.1").formParam("PublicIp", "198.51.100.15").formParam("BgpAsn", "65070")
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(not(containsString("certificatePinning")))
                .extract().path("CreateCustomerGatewayResponse.customerGateway.customerGatewayId");

        given().header("Authorization", auth)
                .formParam("Action", "DescribeCustomerGateways").formParam("Version", "2016-11-15")
                .formParam("CustomerGatewayId.1", id)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("DescribeCustomerGatewaysResponse.customerGatewaySet.item.certificatePinning", equalTo("false"));
    }

    private static List<String> ids(Ec2Client ec2, Filter filter) {
        return ec2.describeCustomerGateways(r -> r.filters(filter)).customerGateways().stream()
                .map(CustomerGateway::customerGatewayId)
                .toList();
    }

    private static List<String> tags(CustomerGateway gateway) {
        return gateway.tags().stream().map(tag -> tag.key() + "=" + tag.value()).toList();
    }

    private static Ec2Client ec2(String account) {
        return AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
    }
}
