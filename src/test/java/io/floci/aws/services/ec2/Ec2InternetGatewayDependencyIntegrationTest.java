package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.Ec2Requests.ec2;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Attach, detach and delete of an internet gateway refuse what AWS refuses, with AWS's codes and
 * messages, and a refused call changes nothing (read back through DescribeInternetGateways).
 */
@QuarkusTest
class Ec2InternetGatewayDependencyIntegrationTest {

    private final List<String> vpcs = new ArrayList<>();
    private final List<String> gateways = new ArrayList<>();

    /** Shared emulator: leave no VPCs or gateways behind, detaching before deleting. */
    @AfterEach
    void cleanUp() {
        for (String gw : gateways) {
            for (String vpc : vpcs) {
                quietly("DetachInternetGateway", gw, vpc);
            }
            quietly("DeleteInternetGateway", gw, null);
        }
        for (String vpc : vpcs) {
            ec2("DeleteVpc", "000000000000", "us-east-1").formParam("VpcId", vpc).when().post("/");
        }
    }

    private static void quietly(String action, String igwId, String vpcId) {
        RequestSpecification r = ec2(action, "000000000000", "us-east-1").formParam("InternetGatewayId", igwId);
        if (vpcId != null) {
            r = r.formParam("VpcId", vpcId);
        }
        r.when().post("/");
    }

    private static String create(String action, String cidr, String idPath) {
        RequestSpecification r = ec2(action, "000000000000", "us-east-1");
        if (cidr != null) {
            r = r.formParam("CidrBlock", cidr);
        }
        return r.when().post("/").then().statusCode(200).extract().xmlPath().getString(idPath);
    }

    private String vpc(String cidr) {
        String id = create("CreateVpc", cidr, "CreateVpcResponse.vpc.vpcId");
        vpcs.add(id);
        return id;
    }

    private String igw() {
        String id = create("CreateInternetGateway", null,
                "CreateInternetGatewayResponse.internetGateway.internetGatewayId");
        gateways.add(id);
        return id;
    }

    private static void call(String action, String igwId, String vpcId, int status, String code, String message) {
        call(action, igwId, vpcId, false, status, code, message);
    }

    private static void call(String action, String igwId, String vpcId, boolean dryRun, int status, String code,
                             String message) {
        RequestSpecification r = ec2(action, "000000000000", "us-east-1").formParam("InternetGatewayId", igwId);
        if (vpcId != null) {
            r = r.formParam("VpcId", vpcId);
        }
        if (dryRun) {
            r = r.formParam("DryRun", "true");
        }
        ValidatableResponse resp = r.when().post("/").then().statusCode(status);
        if (code != null) {
            resp.body("Response.Errors.Error.Code", equalTo(code))
                .body("Response.Errors.Error.Message", equalTo(message));
        }
    }

    private static String attachedVpc(String igwId) {
        return ec2("DescribeInternetGateways", "000000000000", "us-east-1").formParam("InternetGatewayId.1", igwId)
                .when().post("/").then().statusCode(200).extract().xmlPath()
                .getString("DescribeInternetGatewaysResponse.internetGatewaySet.item.attachmentSet.item.vpcId");
    }

    @Test
    void attachRefusesAnAttachedGatewayAndAVpcThatAlreadyHasOne() {
        String vpc1 = vpc("198.51.100.0/24");
        String vpc2 = vpc("198.51.101.0/24");
        String first = igw();
        String second = igw();
        call("AttachInternetGateway", first, vpc1, 200, null, null);

        call("AttachInternetGateway", second, vpc1, 400, "InvalidParameterValue",
                "Network " + vpc1 + " already has an internet gateway attached");
        call("AttachInternetGateway", first, vpc2, 400, "Resource.AlreadyAssociated",
                "resource " + first + " is already attached to network " + vpc1);

        assertEquals(vpc1, attachedVpc(first));
        assertEquals("", attachedVpc(second));
    }

    @Test
    void detachNamingTheWrongVpcOrADetachedGatewayIsRefused() {
        String vpc1 = vpc("198.51.102.0/24");
        String vpc2 = vpc("198.51.103.0/24");
        String gw = igw();
        call("AttachInternetGateway", gw, vpc1, 200, null, null);

        call("DetachInternetGateway", gw, vpc2, 400, "Gateway.NotAttached",
                "resource " + gw + " is not attached to network " + vpc2);
        assertEquals(vpc1, attachedVpc(gw));

        call("DetachInternetGateway", gw, vpc1, 200, null, null);
        call("DetachInternetGateway", gw, vpc1, 400, "Gateway.NotAttached",
                "resource " + gw + " is not attached to network " + vpc1);
    }

    @Test
    void deleteRefusesAnAttachedGatewayAndAZeroedId() {
        String vpc1 = vpc("198.51.104.0/24");
        String gw = igw();
        call("AttachInternetGateway", gw, vpc1, 200, null, null);

        call("DeleteInternetGateway", gw, null, 400, "DependencyViolation",
                "The internetGateway '" + gw + "' has dependencies and cannot be deleted.");
        assertEquals(vpc1, attachedVpc(gw));

        call("DetachInternetGateway", gw, vpc1, 200, null, null);
        call("DeleteInternetGateway", gw, null, 200, null, null);
        ec2("DescribeInternetGateways", "000000000000", "us-east-1").formParam("InternetGatewayId.1", gw)
                .when().post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidInternetGatewayID.NotFound"))
                .body("Response.Errors.Error.Message", equalTo("The internetGateway ID '" + gw + "' does not exist"));

        call("DeleteInternetGateway", "igw-00000000", null, 400, "InvalidInternetGatewayId.Malformed",
                "The internet-gateway ID 'igw-00000000' is malformed");
    }

    @Test
    void missingRequiredIdsAre400MissingParameterAndAnUnknownVpcIsNotFoundOnDetach() {
        for (String action : new String[] {"DeleteInternetGateway", "AttachInternetGateway", "DetachInternetGateway"}) {
            ec2(action, "000000000000", "us-east-1").formParam("VpcId", vpc("198.51.107.0/24"))
                    .when().post("/").then().statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("MissingParameter"))
                    .body("Response.Errors.Error.Message",
                            equalTo("The request must contain the parameter InternetGatewayId"));
        }
        ec2("AttachInternetGateway", "000000000000", "us-east-1").formParam("InternetGatewayId", igw())
                .when().post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("MissingParameter"));
        String gw = igw();
        call("DetachInternetGateway", gw, "vpc-0123456789abcdef0", 400, "InvalidVpcID.NotFound",
                "The vpc ID 'vpc-0123456789abcdef0' does not exist");
    }

    /**
     * A dry run of deleting an attached gateway is answered with DryRunOperation, as AWS checks only permissions
     * on it (measured in us-east-1); detaching from a VPC the gateway isn't attached to keeps its error (not
     * measured).
     */
    @Test
    void aDryRunDeleteOfAnAttachedGatewayIsAnsweredWithDryRunOperation() {
        String vpc1 = vpc("198.51.105.0/24");
        String vpc2 = vpc("198.51.106.0/24");
        String gw = igw();
        call("AttachInternetGateway", gw, vpc1, 200, null, null);

        call("DeleteInternetGateway", gw, null, true, 412, "DryRunOperation",
                "Request would have succeeded, but DryRun flag is set.");
        call("DeleteInternetGateway", gw, null, 400, "DependencyViolation",
                "The internetGateway '" + gw + "' has dependencies and cannot be deleted.");
        call("DetachInternetGateway", gw, vpc2, true, 400, "Gateway.NotAttached",
                "resource " + gw + " is not attached to network " + vpc2);
        assertEquals(vpc1, attachedVpc(gw));
    }
}
