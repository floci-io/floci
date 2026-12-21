package io.floci.aws.services.transfer;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroupIdentifier;
import software.amazon.awssdk.services.ec2.model.VpcEndpoint;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.emptyIterable;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A server with {@code EndpointType=VPC} is reached through a VPC endpoint EC2 can describe (#10915). */
@QuarkusTest
class TransferVpcEndpointIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";

    private Ec2Client ec2;
    private String vpcId;
    private String subnetId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createNetwork() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1);
        vpcId = ec2.createVpc(request -> request.cidrBlock("10.91.0.0/16")).vpc().vpcId();
        subnetId = ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock("10.91.1.0/24")).subnet().subnetId();
    }

    @AfterEach
    void closeClient() {
        ec2.close();
    }

    @Test
    void vpcServerExposesAnEndpointEc2Describes() {
        String serverId = transfer("CreateServer", """
                {"EndpointType": "VPC", "EndpointDetails": {"VpcId": "%s", "SubnetIds": ["%s"]}}
                """.formatted(vpcId, subnetId)).extract().path("ServerId");

        String endpointId = vpcEndpointIdOf(serverId);
        assertThat(endpointId, matchesPattern("vpce-[0-9a-f]{17}"));

        VpcEndpoint endpoint = ec2.describeVpcEndpoints(request -> request.vpcEndpointIds(endpointId))
                .vpcEndpoints().getFirst();
        assertEquals(vpcId, endpoint.vpcId());
        assertEquals("Interface", endpoint.vpcEndpointTypeAsString());
        assertEquals(List.of(subnetId), endpoint.subnetIds());
        assertEquals(List.of(Ec2Requests.defaultSecurityGroupId(ec2, vpcId)),
                endpoint.groups().stream().map(SecurityGroupIdentifier::groupId).toList());

        transfer("UpdateServer", """
                {"ServerId": "%s", "EndpointDetails": {"VpcId": "%s", "SubnetIds": ["%s"]}}
                """.formatted(serverId, vpcId, subnetId));
        assertEquals(endpointId, vpcEndpointIdOf(serverId));

        transfer("DeleteServer", "{\"ServerId\": \"" + serverId + "\"}");
        assertThat(ec2.describeVpcEndpoints(request -> request.filters(
                filter -> filter.name("vpc-endpoint-id").values(endpointId))).vpcEndpoints(), emptyIterable());
    }

    @Test
    void requestedSecurityGroupsAttachToTheEndpoint() {
        String groupId = ec2.createSecurityGroup(request -> request.vpcId(vpcId)
                .groupName("transfer-sftp").description("transfer-sftp")).groupId();
        String serverId = transfer("CreateServer", """
                {"EndpointType": "VPC",
                 "EndpointDetails": {"VpcId": "%s", "SubnetIds": ["%s"], "SecurityGroupIds": ["%s"]}}
                """.formatted(vpcId, subnetId, groupId)).extract().path("ServerId");

        String endpointId = vpcEndpointIdOf(serverId);
        VpcEndpoint endpoint = ec2.describeVpcEndpoints(request -> request.vpcEndpointIds(endpointId))
                .vpcEndpoints().getFirst();
        assertEquals(List.of(groupId), endpoint.groups().stream().map(SecurityGroupIdentifier::groupId).toList());

        String defaultGroupId = Ec2Requests.defaultSecurityGroupId(ec2, vpcId);
        ec2.modifyVpcEndpoint(request -> request.vpcEndpointId(endpointId)
                .addSecurityGroupIds(defaultGroupId).removeSecurityGroupIds(groupId));
        ec2.deleteSecurityGroup(request -> request.groupId(groupId));
        transfer("UpdateServer", "{\"ServerId\": \"" + serverId + "\", \"LoggingRole\": \"\"}");

        assertEquals(endpointId, vpcEndpointIdOf(serverId));
        assertEquals(List.of(defaultGroupId),
                endpoint(endpointId).groups().stream().map(SecurityGroupIdentifier::groupId).toList());
    }

    @Test
    void leavingVpcDeletesTheEndpoint() {
        String serverId = transfer("CreateServer", """
                {"EndpointType": "VPC", "EndpointDetails": {"VpcId": "%s", "SubnetIds": ["%s"]}}
                """.formatted(vpcId, subnetId)).extract().path("ServerId");
        String endpointId = vpcEndpointIdOf(serverId);

        transfer("UpdateServer", "{\"ServerId\": \"" + serverId + "\", \"EndpointType\": \"PUBLIC\"}");

        transfer("DescribeServer", "{\"ServerId\": \"" + serverId + "\"}")
                .body("Server.EndpointDetails.VpcEndpointId", nullValue());
        assertThat(ec2.describeVpcEndpoints(request -> request.filters(
                filter -> filter.name("vpc-endpoint-id").values(endpointId))).vpcEndpoints(), emptyIterable());
    }

    @Test
    void updatesKeepTheEndpointInStepWithTheServer() {
        String serverId = createVpcServer();
        String endpointId = vpcEndpointIdOf(serverId);

        transfer("UpdateServer", """
                {"ServerId": "%s", "EndpointDetails": {"AddressAllocationIds": ["eipalloc-0123456789abcdef0"]}}
                """.formatted(serverId));
        assertEquals(endpointId, vpcEndpointIdOf(serverId));

        String otherSubnetId = ec2.createSubnet(request -> request.vpcId(vpcId).cidrBlock("10.91.2.0/24"))
                .subnet().subnetId();
        transfer("UpdateServer", """
                {"ServerId": "%s", "EndpointDetails": {"SubnetIds": ["%s"]}}
                """.formatted(serverId, otherSubnetId));
        assertEquals(endpointId, vpcEndpointIdOf(serverId));
        assertEquals(List.of(otherSubnetId), endpoint(endpointId).subnetIds());
        ec2.deleteSubnet(request -> request.subnetId(subnetId));
    }

    @Test
    void anEndpointDeletedThroughEc2IsRecreatedOnUpdate() {
        String serverId = createVpcServer();
        String endpointId = vpcEndpointIdOf(serverId);
        ec2.deleteVpcEndpoints(request -> request.vpcEndpointIds(endpointId));

        transfer("UpdateServer", "{\"ServerId\": \"" + serverId + "\", \"LoggingRole\": \"\"}");

        String recreated = vpcEndpointIdOf(serverId);
        assertThat(recreated, matchesPattern("vpce-[0-9a-f]{17}"));
        assertEquals(vpcId, endpoint(recreated).vpcId());
    }

    @Test
    void noEndpointWithoutSubnetsOrWithAGroupOfAnotherVpc() {
        String otherVpcId = ec2.createVpc(request -> request.cidrBlock("10.92.0.0/16")).vpc().vpcId();
        String foreignGroupId = Ec2Requests.defaultSecurityGroupId(ec2, otherVpcId);

        String withoutSubnets = transfer("CreateServer", """
                {"EndpointType": "VPC", "EndpointDetails": {"VpcId": "%s"}}
                """.formatted(vpcId)).extract().path("ServerId");
        String foreignGroup = transfer("CreateServer", """
                {"EndpointType": "VPC",
                 "EndpointDetails": {"VpcId": "%s", "SubnetIds": ["%s"], "SecurityGroupIds": ["%s"]}}
                """.formatted(vpcId, subnetId, foreignGroupId)).extract().path("ServerId");

        assertNull(vpcEndpointIdOf(withoutSubnets));
        assertNull(vpcEndpointIdOf(foreignGroup));
    }

    private String createVpcServer() {
        return transfer("CreateServer", """
                {"EndpointType": "VPC", "EndpointDetails": {"VpcId": "%s", "SubnetIds": ["%s"]}}
                """.formatted(vpcId, subnetId)).extract().path("ServerId");
    }

    private VpcEndpoint endpoint(String endpointId) {
        return ec2.describeVpcEndpoints(request -> request.vpcEndpointIds(endpointId)).vpcEndpoints().getFirst();
    }

    private String vpcEndpointIdOf(String serverId) {
        return transfer("DescribeServer", "{\"ServerId\": \"" + serverId + "\"}")
                .body("Server.EndpointDetails.VpcId", equalTo(vpcId))
                .extract().path("Server.EndpointDetails.VpcEndpointId");
    }

    private ValidatableResponse transfer(String operation, String body) {
        return given()
                .header("X-Amz-Target", "TransferService." + operation)
                .contentType(CONTENT_TYPE)
                .body(body)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }
}
