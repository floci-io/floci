package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import org.w3c.dom.ls.DOMImplementationLS;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DryRun on the network ACL, managed prefix list, capacity reservation and IPAM calls is answered with
 * DryRunOperation and HTTP 412 before the resource is resolved, as AWS answers it, and the request changes nothing.
 */
@QuarkusTest
class Ec2NetworkAclPrefixListIpamDryRunIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726300000000L);
    private static final String ACL = "acl-0123456789abcdef0";
    private static final String PREFIX_LIST = "pl-0123456789abcdef0";
    private static final String POOL = "ipam-pool-0123456789abcdef0";
    private static final String RESERVATION = "cr-0123456789abcdef0";
    private static final String ENTRY = "&RuleNumber=100&Protocol=-1&RuleAction=allow&Egress=false"
            + "&CidrBlock=10.0.0.0/16";

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    /**
     * Measured on AWS: each is answered before any lookup, for unknown or malformed resources and values. The two
     * network ACL deletes are not: AWS looks the ACL up first (see the cases below).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CreateNetworkAcl|VpcId=vpc-0123456789abcdef0",
            "CreateNetworkAcl|VpcId=vpc-xyz",
            "CreateNetworkAclEntry|NetworkAclId=" + ACL + ENTRY,
            "CreateNetworkAclEntry|NetworkAclId=acl-xyz" + ENTRY,
            "CreateNetworkAclEntry|NetworkAclId=" + ACL + "&RuleNumber=40000&Protocol=-1&RuleAction=allow"
                    + "&Egress=false&CidrBlock=10.0.0.0/16",
            "CreateNetworkAclEntry|NetworkAclId=" + ACL + "&RuleNumber=100&Protocol=-1&RuleAction=allow"
                    + "&Egress=false&CidrBlock=nope",
            // Egress isn't required: the real call reads a missing one as false.
            "CreateNetworkAclEntry|NetworkAclId=" + ACL + "&RuleNumber=100&Protocol=-1&RuleAction=allow"
                    + "&CidrBlock=10.0.0.0/16",
            "ReplaceNetworkAclEntry|NetworkAclId=" + ACL + ENTRY,
            "ReplaceNetworkAclAssociation|AssociationId=aclassoc-0123456789abcdef0&NetworkAclId=" + ACL,
            "ReplaceNetworkAclAssociation|AssociationId=aclassoc-xyz&NetworkAclId=" + ACL,
            "CreateManagedPrefixList|PrefixListName=dry&MaxEntries=5&AddressFamily=IPv4",
            "CreateManagedPrefixList|PrefixListName=dry&MaxEntries=5&AddressFamily=IPv9",
            "CreateManagedPrefixList|PrefixListName=dry&MaxEntries=5&AddressFamily=IPv4&Entry.1.Cidr=nope",
            "ModifyManagedPrefixList|PrefixListId=" + PREFIX_LIST + "&AddEntry.1.Cidr=10.0.0.0/16",
            "ModifyManagedPrefixList|PrefixListId=pl-xyz",
            "DeleteManagedPrefixList|PrefixListId=" + PREFIX_LIST,
            "DeleteManagedPrefixList|PrefixListId=pl-xyz",
            "CreateCapacityReservation|InstanceType=t3.micro&InstancePlatform=Linux/UNIX&InstanceCount=1"
                    + "&AvailabilityZone=us-east-1a",
            "CreateCapacityReservation|InstanceType=x9.nothing&InstancePlatform=Linux/UNIX&InstanceCount=1"
                    + "&AvailabilityZone=us-east-1a",
            "CreateCapacityReservation|InstanceType=t3.micro&InstancePlatform=Linux/UNIX&InstanceCount=0"
                    + "&AvailabilityZone=us-east-1a",
            "CreateCapacityReservation|InstanceType=t3.micro&InstancePlatform=Linux/UNIX&InstanceCount=1",
            "CancelCapacityReservation|CapacityReservationId=" + RESERVATION,
            "CancelCapacityReservation|CapacityReservationId=cr-xyz",
            "ProvisionIpamPoolCidr|IpamPoolId=" + POOL + "&Cidr=10.0.0.0/16",
            "AllocateIpamPoolCidr|IpamPoolId=" + POOL + "&NetmaskLength=24",
            "AllocateIpamPoolCidr|IpamPoolId=ipam-pool-xyz&NetmaskLength=24",
            "ReleaseIpamPoolAllocation|IpamPoolId=" + POOL + "&Cidr=10.0.0.0/24"
                    + "&IpamPoolAllocationId=ipam-pool-alloc-0123456789abcdef0",
            "EnableIpamOrganizationAdminAccount|DelegatedAdminAccountId=000000000000",
            "DisableIpamOrganizationAdminAccount|DelegatedAdminAccountId=000000000000"
    })
    void aDryRunIsAnsweredWithDryRunOperation(String action, String query) {
        dryRun(action, query).then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"))
                .body("Response.Errors.Error.Message",
                        equalTo("Request would have succeeded, but DryRun flag is set."));
    }

    /** A dry run the real call would refuse before any lookup keeps the real call's error. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CreateCapacityReservation|InstanceType=t3.micro&InstancePlatform=Linux/UNIX&InstanceCount=abc"
                    + "|InvalidParameterValue",
            "CreateManagedPrefixList|PrefixListName=dry&MaxEntries=abc&AddressFamily=IPv4|InvalidParameterValue",
            "AllocateIpamPoolCidr|IpamPoolId=" + POOL + "&NetmaskLength=abc|InvalidParameterValue",
            "CreateNetworkAclEntry|NetworkAclId=" + ACL + "&RuleNumber=abc&Protocol=-1&RuleAction=allow"
                    + "&Egress=false&CidrBlock=10.0.0.0/16|InvalidParameterValue",
            "ReplaceNetworkAclEntry|NetworkAclId=" + ACL + "&RuleNumber=100&Protocol=6&RuleAction=allow"
                    + "&Egress=false&CidrBlock=10.0.0.0/16&PortRange.From=&PortRange.To=80|InvalidParameterValue",
            "CreateNetworkAclEntry|NetworkAclId=" + ACL + "&RuleNumber=100&Protocol=1&RuleAction=allow"
                    + "&Egress=false&CidrBlock=10.0.0.0/16&Icmp.Type=&Icmp.Code=0|InvalidParameterValue",
            "CreateCapacityReservation|InstanceType=t3.micro&InstancePlatform=Linux/UNIX&InstanceCount=1"
                    + "&EndDate=notadate|InvalidParameterValue",
            // Measured on AWS: the network ACL deletes look the ACL up first. AWS refuses an unknown or malformed
            // one as InvalidNetworkAclId.Malformed; Floci keeps its real call's code.
            "DeleteNetworkAcl|NetworkAclId=acl-xyz|InvalidNetworkAclID.NotFound",
            "DeleteNetworkAcl|NetworkAclId=" + ACL + "|InvalidNetworkAclID.NotFound",
            "DeleteNetworkAclEntry|NetworkAclId=" + ACL + "&RuleNumber=100&Egress=false|InvalidNetworkAclID.NotFound"
    })
    void aDryRunTheRealCallWouldRefuseKeepsItsError(String action, String query, String errorCode) {
        dryRun(action, query).then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(errorCode));
        QueryRequests.request(account, "ec2", action).formParams(params(query)).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo(errorCode));
    }

    /**
     * A dry run without a member the call's model marks required is refused with MissingParameter, as AWS refuses
     * it (measured in us-east-1 on CreateTransitGatewayRouteTable and CreateTransitGatewayVpcAttachment).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CreateNetworkAcl|",
            "DeleteNetworkAclEntry|NetworkAclId=" + ACL + "&Egress=false",
            "CancelCapacityReservation|",
            "ReleaseIpamPoolAllocation|IpamPoolId=" + POOL + "&Cidr=10.0.0.0/24"
    })
    void aDryRunWithoutARequiredMemberIsRefused(String action, String query) {
        dryRun(action, query).then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("MissingParameter"));
    }

    /** A DryRun value that is not a boolean is refused as one. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CreateNetworkAcl|VpcId=vpc-0123456789abcdef0|maybe",
            "DeleteManagedPrefixList|PrefixListId=" + PREFIX_LIST + "|''",
            "CancelCapacityReservation|CapacityReservationId=" + RESERVATION + "|maybe",
            "ProvisionIpamPoolCidr|IpamPoolId=" + POOL + "&Cidr=10.0.0.0/16|maybe"
    })
    void aDryRunValueThatIsNotABooleanIsRefused(String action, String query, String value) {
        QueryRequests.request(account, "ec2", action).formParams(params(query))
                .formParam("DryRun", "''".equals(value) ? "" : value).post("/").then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    void aDryRunOfEachCallLeavesTheResourcesAsTheyWere() {
        String vpc = ec2("CreateVpc", "CidrBlock", "10.70.0.0/16").getString("CreateVpcResponse.vpc.vpcId");
        String subnet = ec2("CreateSubnet", "VpcId", vpc, "CidrBlock", "10.70.1.0/24", "AvailabilityZone",
                "us-east-1a").getString("CreateSubnetResponse.subnet.subnetId");
        String acl = ec2("CreateNetworkAcl", "VpcId", vpc).getString("CreateNetworkAclResponse.networkAcl.networkAclId");
        ec2("CreateNetworkAclEntry", "NetworkAclId", acl, "RuleNumber", "100", "Protocol", "-1",
                "RuleAction", "allow", "Egress", "false", "CidrBlock", "10.0.0.0/16");
        String association = ec2("DescribeNetworkAcls", "Filter.1.Name", "association.subnet-id",
                "Filter.1.Value.1", subnet).getString(
                "DescribeNetworkAclsResponse.networkAclSet.item.associationSet.item.networkAclAssociationId");
        String prefixList = ec2("CreateManagedPrefixList", "PrefixListName", "kept", "MaxEntries", "5",
                "AddressFamily", "IPv4", "Entry.1.Cidr", "10.1.0.0/16")
                .getString("CreateManagedPrefixListResponse.prefixList.prefixListId");
        String reservation = ec2("CreateCapacityReservation", "InstanceType", "t3.micro",
                "InstancePlatform", "Linux/UNIX", "InstanceCount", "1", "AvailabilityZone", "us-east-1a")
                .getString("CreateCapacityReservationResponse.capacityReservation.capacityReservationId");
        String ipam = ec2("CreateIpam").getString("CreateIpamResponse.ipam.ipamId");
        String scope = ec2("DescribeIpams", "IpamId.1", ipam)
                .getString("DescribeIpamsResponse.ipamSet.item.privateDefaultScopeId");
        String pool = ec2("CreateIpamPool", "IpamScopeId", scope, "AddressFamily", "ipv4")
                .getString("CreateIpamPoolResponse.ipamPool.ipamPoolId");
        ec2("ProvisionIpamPoolCidr", "IpamPoolId", pool, "Cidr", "10.80.0.0/16");
        XmlPath allocated = ec2("AllocateIpamPoolCidr", "IpamPoolId", pool, "NetmaskLength", "24");
        String allocation = allocated.getString("AllocateIpamPoolCidrResponse.ipamPoolAllocation.ipamPoolAllocationId");
        String allocationCidr = allocated.getString("AllocateIpamPoolCidrResponse.ipamPoolAllocation.cidr");
        String defaultAcl = ec2("DescribeNetworkAcls", "Filter.1.Name", "vpc-id", "Filter.1.Value.1", vpc,
                "Filter.2.Name", "default", "Filter.2.Value.1", "true")
                .getString("DescribeNetworkAclsResponse.networkAclSet.item.networkAclId");
        String before = snapshot(prefixList, pool);

        String entry = "NetworkAclId=" + acl + "&RuleNumber=200&Protocol=-1&RuleAction=deny&Egress=false"
                + "&CidrBlock=10.9.0.0/16";
        for (String[] call : new String[][]{
                {"CreateNetworkAcl", "VpcId=" + vpc},
                {"CreateNetworkAclEntry", entry},
                {"ReplaceNetworkAclEntry", "NetworkAclId=" + acl + "&RuleNumber=100&Protocol=-1&RuleAction=deny"
                        + "&Egress=false&CidrBlock=10.0.0.0/16"},
                {"DeleteNetworkAclEntry", "NetworkAclId=" + acl + "&RuleNumber=100&Egress=false"},
                {"ReplaceNetworkAclAssociation", "AssociationId=" + association + "&NetworkAclId=" + acl},
                {"DeleteNetworkAcl", "NetworkAclId=" + acl},
                // Measured on AWS: answered for the default ACL, which the real call refuses to delete.
                {"DeleteNetworkAcl", "NetworkAclId=" + defaultAcl},
                {"CreateManagedPrefixList", "PrefixListName=dry&MaxEntries=5&AddressFamily=IPv4"},
                {"ModifyManagedPrefixList", "PrefixListId=" + prefixList + "&AddEntry.1.Cidr=10.2.0.0/16"},
                {"DeleteManagedPrefixList", "PrefixListId=" + prefixList},
                {"CreateCapacityReservation", "InstanceType=t3.micro&InstancePlatform=Linux/UNIX&InstanceCount=1"
                        + "&AvailabilityZone=us-east-1a"},
                {"CancelCapacityReservation", "CapacityReservationId=" + reservation},
                {"ProvisionIpamPoolCidr", "IpamPoolId=" + pool + "&Cidr=10.81.0.0/16"},
                {"AllocateIpamPoolCidr", "IpamPoolId=" + pool + "&NetmaskLength=24"},
                {"ReleaseIpamPoolAllocation", "IpamPoolId=" + pool + "&Cidr=" + allocationCidr
                        + "&IpamPoolAllocationId=" + allocation}}) {
            dryRun(call[0], call[1]).then().statusCode(412)
                    .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        }

        assertEquals(before, snapshot(prefixList, pool));
    }

    /** Every network ACL, prefix list and capacity reservation of this test's account, and the pool's CIDRs. */
    private String snapshot(String prefixList, String pool) {
        return String.join("\n",
                body("DescribeNetworkAcls"),
                body("DescribeManagedPrefixLists"),
                body("GetManagedPrefixListEntries", "PrefixListId", prefixList),
                body("DescribeCapacityReservations"),
                body("GetIpamPoolCidrs", "IpamPoolId", pool),
                body("GetIpamPoolAllocations", "IpamPoolId", pool));
    }

    /** The response to {@code action} without its {@code requestId}, which differs on every call. */
    private String body(String action, String... params) {
        String xml = QueryRequests.request(account, "ec2", action, params).post("/").then().statusCode(200)
                .extract().asString();
        try {
            Document document = XmlParser.parseDocument(xml);
            NodeList requestIds = document.getElementsByTagName("requestId");
            for (int i = requestIds.getLength() - 1; i >= 0; i--) {
                requestIds.item(i).getParentNode().removeChild(requestIds.item(i));
            }
            return ((DOMImplementationLS) document.getImplementation()).createLSSerializer().writeToString(document);
        } catch (Exception e) {
            throw new AssertionError("Unreadable " + action + " response: " + xml, e);
        }
    }

    private Response dryRun(String action, String query) {
        return QueryRequests.request(account, "ec2", action).formParams(params(query))
                .formParam("DryRun", "true").post("/");
    }

    private static Map<String, String> params(String query) {
        Map<String, String> params = new LinkedHashMap<>();
        if (query != null && !query.isEmpty()) {
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=", 2);
                params.put(kv[0], kv[1]);
            }
        }
        return params;
    }

    private XmlPath ec2(String action, String... params) {
        return QueryRequests.request(account, "ec2", action, params).post("/").then().statusCode(200)
                .extract().xmlPath();
    }
}
