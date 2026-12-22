package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * AWS canonicalizes a network ACL entry's IPv4 CIDR on input:
 * https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateNetworkAclEntry.html: "We
 * modify the specified CIDR block to its canonical form; for example, if you specify
 * 100.68.0.18/18, we modify it to 100.68.0.0/18." ReplaceNetworkAclEntry stores the same field
 * through the same path. Every assertion reads the value back through DescribeNetworkAcls rather
 * than trusting the mutating call's response.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Ec2NetworkAclCidrCanonicalizationIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";

    private static String aclId;

    private static RequestSpecification ec2() {
        return given().header("Authorization", AUTH_HEADER);
    }

    private static void entry(String action, int ruleNumber, boolean egress, String cidrBlock) {
        ec2()
            .formParam("Action", action)
            .formParam("NetworkAclId", aclId)
            .formParam("RuleNumber", String.valueOf(ruleNumber))
            .formParam("Protocol", "-1")
            .formParam("RuleAction", "allow")
            .formParam("Egress", String.valueOf(egress))
            .formParam("CidrBlock", cidrBlock)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static String storedCidr(int ruleNumber, boolean egress) {
        return ec2()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("NetworkAclId.1", aclId)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("DescribeNetworkAclsResponse.networkAclSet.item.entrySet.item.find { "
                    + "it.ruleNumber == '" + ruleNumber + "' && it.egress == '" + egress + "' }.cidrBlock");
    }

    @Test
    @Order(1)
    void createANetworkAcl() {
        String vpcId = ec2()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "198.51.100.0/24")
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        aclId = ec2()
            .formParam("Action", "CreateNetworkAcl")
            .formParam("VpcId", vpcId)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateNetworkAclResponse.networkAcl.networkAclId");
    }

    @Test
    @Order(2)
    void createNetworkAclEntryCanonicalizesTheCidr() {
        entry("CreateNetworkAclEntry", 100, false, "100.68.0.18/18");
        assertThat(storedCidr(100, false), equalTo("100.68.0.0/18"));
    }

    @Test
    @Order(3)
    void replaceNetworkAclEntryCanonicalizesTheCidr() {
        entry("ReplaceNetworkAclEntry", 100, false, "192.168.7.200/24");
        assertThat(storedCidr(100, false), equalTo("192.168.7.0/24"));
    }

    @Test
    @Order(4)
    void alreadyCanonicalCidrsAreUnchanged() {
        entry("CreateNetworkAclEntry", 110, true, "10.20.0.0/16");
        entry("CreateNetworkAclEntry", 120, true, "0.0.0.0/0");
        assertThat(storedCidr(110, true), equalTo("10.20.0.0/16"));
        assertThat(storedCidr(120, true), equalTo("0.0.0.0/0"));
    }
}
