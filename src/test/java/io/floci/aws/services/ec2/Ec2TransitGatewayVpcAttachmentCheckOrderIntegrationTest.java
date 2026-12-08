package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.Matchers.equalTo;

/**
 * CreateTransitGatewayVpcAttachment checks a request in the order AWS does (measured in us-east-1, the real call and
 * its dry run alike): every missing parameter first, then whether each subnet exists (a malformed id is one that
 * doesn't), before the transit gateway and the VPC, so a request naming an unknown subnet gets the subnet's error
 * even with an unknown or malformed gateway.
 */
@QuarkusTest
class Ec2TransitGatewayVpcAttachmentCheckOrderIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726700000000L);
    private static final String UNKNOWN_GATEWAY = "tgw-0000000000000dead";
    private static final String UNKNOWN_VPC = "vpc-0000000000000dead";
    private static final String UNKNOWN_SUBNET = "subnet-0000000000000dead";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    @ParameterizedTest
    @ValueSource(strings = {"false", "true"})
    void anUnknownSubnetIsReportedBeforeTheGatewayAndTheVpc(String dryRun) {
        for (String gateway : new String[]{UNKNOWN_GATEWAY, "tgw-xyz"}) {
            attach(gateway, UNKNOWN_VPC, UNKNOWN_SUBNET).formParam("DryRun", dryRun).post("/").then()
                    .statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidSubnetID.NotFound"))
                    .body("Response.Errors.Error.Message",
                            equalTo("The subnet ID '" + UNKNOWN_SUBNET + "' does not exist"));
        }
        String vpc = QueryRequests.request(account, "ec2", "CreateVpc").formParam("CidrBlock", "10.96.0.0/16").post("/")
                .then().statusCode(200).extract().path("CreateVpcResponse.vpc.vpcId");
        attach(UNKNOWN_GATEWAY, vpc, UNKNOWN_SUBNET).formParam("DryRun", dryRun).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidSubnetID.NotFound"))
                .body("Response.Errors.Error.Message",
                        equalTo("The subnet ID '" + UNKNOWN_SUBNET + "' does not exist"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "true"})
    void aRealSubnetLeavesTheUnknownGatewayToBeReported(String dryRun) {
        String vpc = QueryRequests.request(account, "ec2", "CreateVpc").formParam("CidrBlock", "10.97.0.0/16").post("/")
                .then().statusCode(200).extract().path("CreateVpcResponse.vpc.vpcId");
        String subnet = QueryRequests.request(account, "ec2", "CreateSubnet")
                .formParam("VpcId", vpc).formParam("CidrBlock", "10.97.1.0/24").post("/")
                .then().statusCode(200).extract().path("CreateSubnetResponse.subnet.subnetId");

        for (String requestVpc : new String[]{vpc, UNKNOWN_VPC}) {
            attach(UNKNOWN_GATEWAY, requestVpc, subnet).formParam("DryRun", dryRun).post("/").then()
                    .statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidTransitGatewayID.NotFound"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "true"})
    void aMissingParameterIsReportedFirst(String dryRun) {
        missing(dryRun, "The request must include the SubnetIds parameter."
                        + " Add the required parameter and retry the request.",
                "TransitGatewayId", UNKNOWN_GATEWAY, "VpcId", UNKNOWN_VPC);
        missing(dryRun, "The request must include the TransitGatewayId parameter."
                        + " Add the required parameter and retry the request.",
                "VpcId", UNKNOWN_VPC, "SubnetIds.1", UNKNOWN_SUBNET);
        missing(dryRun, "The request must include the VpcId parameter."
                        + " Add the required parameter and retry the request.",
                "TransitGatewayId", UNKNOWN_GATEWAY, "SubnetIds.1", UNKNOWN_SUBNET);
        missing(dryRun, "The request must include the following parameters: TransitGatewayId, VpcId."
                        + " Add the required parameters and retry the request.",
                "SubnetIds.1", UNKNOWN_SUBNET);
        missing(dryRun, "The request must include the following parameters: SubnetIds, TransitGatewayId, VpcId."
                + " Add the required parameters and retry the request.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "true"})
    void aMalformedSubnetIsOneThatDoesNotExistAndAMalformedGatewayFollows(String dryRun) {
        attach("tgw-xyz", UNKNOWN_VPC, "subnet-xyz").formParam("DryRun", dryRun).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidSubnetID.NotFound"));
        String vpc = QueryRequests.request(account, "ec2", "CreateVpc").formParam("CidrBlock", "10.98.0.0/16")
                .post("/").then().statusCode(200).extract().path("CreateVpcResponse.vpc.vpcId");
        String subnet = QueryRequests.request(account, "ec2", "CreateSubnet")
                .formParam("VpcId", vpc).formParam("CidrBlock", "10.98.1.0/24").post("/")
                .then().statusCode(200).extract().path("CreateSubnetResponse.subnet.subnetId");
        attach("tgw-xyz", UNKNOWN_VPC, subnet).formParam("DryRun", dryRun).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidTransitGatewayID.Malformed"));
    }

    private void missing(String dryRun, String message, String... params) {
        RequestSpecification request = QueryRequests.request(account, "ec2", "CreateTransitGatewayVpcAttachment")
                .formParam("DryRun", dryRun);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        request.post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("MissingParameter"))
                .body("Response.Errors.Error.Message", equalTo(message));
    }

    private RequestSpecification attach(String gateway, String vpc, String subnet) {
        return QueryRequests.request(account, "ec2", "CreateTransitGatewayVpcAttachment")
                .formParam("TransitGatewayId", gateway).formParam("VpcId", vpc).formParam("SubnetIds.1", subnet);
    }
}
