package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DeleteVpcEndpoints answers per endpoint, as AWS answers it (measured in us-east-1): an endpoint that doesn't exist
 * goes under {@code unsuccessful} with {@code InvalidVpcEndpoint.NotFound}, and the others named are deleted.
 */
@QuarkusTest
class Ec2DeleteVpcEndpointsIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726400000000L);
    private static final String MISSING = "vpce-0123456789abcdef0";
    private static final String UNSUCCESSFUL = "DeleteVpcEndpointsResponse.unsuccessful.item";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    @Test
    void anUnknownEndpointIsReportedAndTheOthersAreDeleted() {
        String vpc = ec2("CreateVpc", "CidrBlock", "10.90.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String first = createEndpoint(vpc);
        String second = createEndpoint(vpc);

        XmlPath answer = ec2("DeleteVpcEndpoints", "VpcEndpointId.1", first, "VpcEndpointId.2", MISSING,
                "VpcEndpointId.3", second);

        assertEquals(1, answer.getList(UNSUCCESSFUL).size());
        assertEquals(MISSING, answer.getString(UNSUCCESSFUL + ".resourceId"));
        assertEquals("InvalidVpcEndpoint.NotFound", answer.getString(UNSUCCESSFUL + ".error.code"));
        assertEquals("user " + account + " does not own a resource " + MISSING,
                answer.getString(UNSUCCESSFUL + ".error.message"));
        assertEquals(List.of(), endpointsOf(vpc));
    }

    @Test
    void anUnknownIdXmlCannotCarryStillGivesAReadableAnswerAndTheOthersAreDeleted() {
        String vpc = ec2("CreateVpc", "CidrBlock", "10.91.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String endpoint = createEndpoint(vpc);

        XmlPath answer = ec2("DeleteVpcEndpoints", "VpcEndpointId.1", "vpce-\u0001bad", "VpcEndpointId.2", endpoint);

        assertEquals("vpce-\uFFFDbad", answer.getString(UNSUCCESSFUL + ".resourceId"));
        assertEquals("user " + account + " does not own a resource vpce-\uFFFDbad",
                answer.getString(UNSUCCESSFUL + ".error.message"));
        assertEquals(List.of(), endpointsOf(vpc));
    }

    @Test
    void anEndpointNamedTwiceIsDeletedOnceAndNotReported() {
        String vpc = ec2("CreateVpc", "CidrBlock", "10.91.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String endpoint = createEndpoint(vpc);

        XmlPath answer = ec2("DeleteVpcEndpoints", "VpcEndpointId.1", endpoint, "VpcEndpointId.2", endpoint);

        assertEquals(0, answer.getList(UNSUCCESSFUL).size());
        assertEquals(List.of(), endpointsOf(vpc));
    }

    /** Measured on AWS: a malformed ID is reported the same way. */
    @Test
    void eachUnknownEndpointIsReported() {
        XmlPath answer = ec2("DeleteVpcEndpoints", "VpcEndpointId.1", MISSING, "VpcEndpointId.2", "vpce-xyz");

        assertEquals(List.of(MISSING, "vpce-xyz"), answer.getList(UNSUCCESSFUL + ".resourceId"));
        assertEquals(List.of("InvalidVpcEndpoint.NotFound", "InvalidVpcEndpoint.NotFound"),
                answer.getList(UNSUCCESSFUL + ".error.code"));
        assertEquals(List.of("user " + account + " does not own a resource " + MISSING,
                        "user " + account + " does not own a resource vpce-xyz"),
                answer.getList(UNSUCCESSFUL + ".error.message"));
    }

    @Test
    void aDryRunIsAnsweredWithDryRunOperationAndDeletesNothing() {
        String vpc = ec2("CreateVpc", "CidrBlock", "10.92.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String endpoint = createEndpoint(vpc);

        QueryRequests.request(account, "ec2", "DeleteVpcEndpoints")
                .formParam("VpcEndpointId.1", endpoint).formParam("VpcEndpointId.2", MISSING)
                .formParam("DryRun", "true")
                .post("/").then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));

        assertEquals(List.of(endpoint), endpointsOf(vpc));
    }

    private List<String> endpointsOf(String vpc) {
        return ec2("DescribeVpcEndpoints", "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc)
                .getList("DescribeVpcEndpointsResponse.vpcEndpointSet.item.vpcEndpointId");
    }

    private String createEndpoint(String vpc) {
        return ec2("CreateVpcEndpoint", "VpcId", vpc, "ServiceName", "com.amazonaws.us-east-1.s3")
                .getString("CreateVpcEndpointResponse.vpcEndpoint.vpcEndpointId");
    }

    private XmlPath ec2(String action, String... params) {
        return QueryRequests.request(account, "ec2", action, params).post("/").then().statusCode(200)
                .extract().xmlPath();
    }
}
