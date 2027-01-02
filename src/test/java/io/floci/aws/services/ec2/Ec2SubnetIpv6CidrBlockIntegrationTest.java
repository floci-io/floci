package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Subnet;

import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;

import static io.floci.aws.testing.Ec2Ipv6Fixtures.subnetPrefix;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Subnet IPv6 associations retain canonical CIDRs across creation and describe calls. */
@QuarkusTest
class Ec2SubnetIpv6CidrBlockIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({
            "::/64, false",
            ":0000:0000:0000:0000/64, false",
            ":0000:0000:0000:0000/64, true",
            ":0:0:0:abcd/64, false"
    })
    void createSubnetReturnsAndKeepsCanonicalIpv6Cidr(String suffix, boolean uppercase)
            throws UnknownHostException {
        Response vpc = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.94.0.0/16")
            .formParam("AmazonProvidedIpv6CidrBlock", "true")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().response();
        String vpcId = vpc.path("CreateVpcResponse.vpc.vpcId");
        String vpcCidr = vpc.path("CreateVpcResponse.vpc.ipv6CidrBlockAssociationSet.item.ipv6CidrBlock");
        String prefix = subnetPrefix(vpcCidr);
        String expectedCidr = prefix + "::/64";
        String requestedCidr = uppercase ? (prefix + suffix).toUpperCase(Locale.ROOT) : prefix + suffix;

        String subnetId = given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", vpcId)
            .formParam("CidrBlock", "10.94.1.0/24")
            .formParam("Ipv6CidrBlock", requestedCidr)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateSubnetResponse.subnet.ipv6CidrBlockAssociationSet.item.ipv6CidrBlock",
                    equalTo(expectedCidr))
            .body("CreateSubnetResponse.subnet.ipv6CidrBlockAssociationSet.item.ipv6CidrBlockState.state",
                    equalTo("associated"))
            .extract().path("CreateSubnetResponse.subnet.subnetId");

        given()
            .formParam("Action", "DescribeSubnets")
            .formParam("SubnetId.1", subnetId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSubnetsResponse.subnetSet.item.ipv6CidrBlockAssociationSet.item.ipv6CidrBlock",
                    equalTo(expectedCidr));
    }

    @Test
    void createSubnetWithoutAnIpv6CidrBlockHasNoIpv6Association() {
        String vpcId = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.95.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", vpcId)
            .formParam("CidrBlock", "10.95.1.0/24")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<ipv6CidrBlock>")));
    }

    @Test
    void createSubnetRejectsAnIpv6CidrBlockWhenTheVpcHasNone() {
        String vpcId = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.96.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", vpcId)
            .formParam("CidrBlock", "10.96.1.0/24")
            .formParam("Ipv6CidrBlock", "2600:1f18:2::/64")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidSubnet.Range"))
            .body("Response.Errors.Error.Message", equalTo("The IPv6 CIDR '2600:1f18:2::/64' is invalid."));
    }

    /** The answers AWS's emulator evaluation suite records. */
    @Test
    void aBlockOutsideTheVpcAndTheFlagWithoutABlockAreRefused() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(ec2::close);
        String vpcId = ec2.createVpc(request -> request.cidrBlock("10.97.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(vpcId)));
        Ec2Exception outside = assertThrows(Ec2Exception.class, () -> ec2.createSubnet(request -> request
                .vpcId(vpcId).cidrBlock("10.97.1.0/24").ipv6CidrBlock("2001:db8::/64")));
        assertEquals(400, outside.statusCode());
        assertEquals("InvalidSubnet.Range", outside.awsErrorDetails().errorCode());
        assertEquals("The IPv6 CIDR '2001:db8::/64' is invalid.", outside.awsErrorDetails().errorMessage());

        String subnetId = ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock("10.97.1.0/24"))
                .subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(subnetId)));
        Ec2Exception noBlock = assertThrows(Ec2Exception.class, () -> ec2.modifySubnetAttribute(request -> request
                .subnetId(subnetId).assignIpv6AddressOnCreation(flag -> flag.value(true))));
        assertEquals(400, noBlock.statusCode());
        assertEquals("InvalidParameterValue", noBlock.awsErrorDetails().errorCode());
        assertEquals("Invalid value 'true' for assign-ipv6-address-on-creation. Cannot set "
                + "assign-ipv6-address-on-creation to true unless the subnet (" + subnetId + ") has an IPv6 CIDR "
                + "block associated with it.", noBlock.awsErrorDetails().errorMessage());
        List<Subnet> subnets = ec2.describeSubnets(request -> request.filters(filter -> filter.name("vpc-id")
                .values(vpcId))).subnets();
        assertEquals(1, subnets.size());
        assertFalse(subnets.getFirst().assignIpv6AddressOnCreation());
    }
}
