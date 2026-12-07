package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CreateFlowLogs refuses a request naming a resource that doesn't exist, whole: no flow log is created for the
 * resources that do exist either, dry run or not. Codes and messages as AWS answers them (measured in us-east-1).
 */
@QuarkusTest
class Ec2CreateFlowLogsResourcesIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726500000000L);
    private static final String DESTINATION = "arn:aws:s3:::flow-log-resources-bucket";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    @Test
    void aBatchNamingAnUnknownVpcIsRefusedAndCreatesNothing() {
        String vpc = ec2("CreateVpc", "CidrBlock", "10.95.0.0/16").getString("CreateVpcResponse.vpc.vpcId");

        for (String dryRun : List.of("false", "true")) {
            createFlowLogs("VPC", vpc, "vpc-0000000000000dead").formParam("DryRun", dryRun).post("/").then()
                    .statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidVpcId.NotFound"))
                    .body("Response.Errors.Error.Message", equalTo("Unknown resource vpc-0000000000000dead"));
        }

        assertEquals(List.of(), ec2("DescribeFlowLogs").getList("DescribeFlowLogsResponse.flowLogSet.item.flowLogId"));
    }

    @Test
    void aBatchOfKnownVpcsIsCreated() {
        String first = ec2("CreateVpc", "CidrBlock", "10.96.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String second = ec2("CreateVpc", "CidrBlock", "10.97.0.0/16").getString("CreateVpcResponse.vpc.vpcId");

        createFlowLogs("VPC", first, second).post("/").then().statusCode(200);

        assertEquals(2, ec2("DescribeFlowLogs").getList("DescribeFlowLogsResponse.flowLogSet.item.flowLogId").size());
    }

    @Test
    void aResourceOfEachTypeThatExistsIsAccepted() {
        String vpc = ec2("CreateVpc", "CidrBlock", "10.98.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String subnet = ec2("CreateSubnet", "VpcId", vpc, "CidrBlock", "10.98.1.0/24", "AvailabilityZone",
                "us-east-1a").getString("CreateSubnetResponse.subnet.subnetId");
        String networkInterface = ec2("CreateNetworkInterface", "SubnetId", subnet)
                .getString("CreateNetworkInterfaceResponse.networkInterface.networkInterfaceId");
        String endpointInterface = ec2("CreateVpcEndpoint", "VpcId", vpc, "VpcEndpointType", "Interface",
                "ServiceName", "com.amazonaws.us-east-1.ec2", "SubnetId.1", subnet)
                .getString("CreateVpcEndpointResponse.vpcEndpoint.networkInterfaceIdSet.item");
        String gateway = ec2("CreateTransitGateway")
                .getString("CreateTransitGatewayResponse.transitGateway.transitGatewayId");
        String attachment = ec2("CreateTransitGatewayVpcAttachment", "TransitGatewayId", gateway, "VpcId", vpc,
                "SubnetIds.1", subnet)
                .getString("CreateTransitGatewayVpcAttachmentResponse.transitGatewayVpcAttachment"
                        + ".transitGatewayAttachmentId");

        createFlowLogs("Subnet", subnet).post("/").then().statusCode(200);
        createFlowLogs("NetworkInterface", networkInterface, endpointInterface).post("/").then().statusCode(200);
        createFlowLogs("TransitGateway", gateway).post("/").then().statusCode(200);
        createFlowLogs("TransitGatewayAttachment", attachment).post("/").then().statusCode(200);

        assertEquals(5, ec2("DescribeFlowLogs").getList("DescribeFlowLogsResponse.flowLogSet.item.flowLogId").size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Subnet|subnet-0000000000000dead|InvalidSubnetId.NotFound|Unknown resource subnet-0000000000000dead",
            "NetworkInterface|eni-0000000000000dead|InvalidNetworkInterfaceId.NotFound"
                    + "|Unknown resource eni-0000000000000dead",
            "TransitGateway|tgw-0000000000000dead|InvalidTransitGatewayID.NotFound"
                    + "|Transit Gateway tgw-0000000000000dead was deleted or does not exist.",
            "TransitGatewayAttachment|tgw-attach-0000000000000dead|InvalidTransitGatewayAttachmentID.NotFound"
                    + "|Transit Gateway Attachment tgw-attach-0000000000000dead was deleted or does not exist."
    })
    void anUnknownResourceOfEachTypeIsRefused(String type, String id, String code, String message) {
        createFlowLogs(type, id).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(code))
                .body("Response.Errors.Error.Message", equalTo(message));
    }

    private RequestSpecification createFlowLogs(String type, String... ids) {
        RequestSpecification request = QueryRequests.request(account, "ec2", "CreateFlowLogs")
                .formParam("ResourceType", type).formParam("TrafficType", "ALL")
                .formParam("LogDestinationType", "s3").formParam("LogDestination", DESTINATION);
        for (int i = 0; i < ids.length; i++) {
            request = request.formParam("ResourceId." + (i + 1), ids[i]);
        }
        return request;
    }

    private XmlPath ec2(String action, String... params) {
        return QueryRequests.request(account, "ec2", action, params).post("/").then().statusCode(200)
                .extract().xmlPath();
    }
}
