package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.StartGate;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertDryRunOperation;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.okIn;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * CreateVpcEndpoint's ClientToken: a retry with the token and the first call's request returns the first call's
 * endpoint and creates no other. The token with other parameters or other creation tags fails with
 * IdempotentParameterMismatch; without a token every call creates an endpoint.
 */
class Ec2VpcEndpointClientTokenTest {

    private static final String MISMATCH_CODE = "IdempotentParameterMismatch";
    private static final String MISMATCH = "Parameters differ from the previous request with this ClientToken.";
    private static final String TOKEN = "5f0b7c1e-93a6-4d0b-8a55-0d7c2b9e4f18";
    private static final String S3 = "com.amazonaws.us-east-1.s3";
    private static final String ECS = "com.amazonaws.us-east-1.ecs";

    private final Ec2QueryHandler handler = queryHandler(mockModeService());
    private final String vpcId = createVpc(handler);

    @Test
    void aRetryWithTheSameTokenReturnsTheFirstEndpoint() {
        String[] request = gatewayEndpoint(TOKEN, vpcId, "web");
        String body = ok(handler, "CreateVpcEndpoint", request);
        String first = endpointId(body);

        String retry = ok(handler, "CreateVpcEndpoint", request);

        assertEquals(first, endpointId(retry));
        assertEquals(List.of(TOKEN), XmlParser.extractAll(body, "clientToken"));
        assertEquals(List.of(TOKEN), XmlParser.extractAll(retry, "clientToken"));
        assertEquals(List.of(first), endpointIds(handler));
    }

    /** The token is a member of the CreateVpcEndpoint response, not of the VpcEndpoint that DescribeVpcEndpoints lists. */
    @Test
    void describeVpcEndpointsLeavesTheTokenOut() {
        ok(handler, "CreateVpcEndpoint", gatewayEndpoint(TOKEN, vpcId, "web"));

        assertEquals(List.of(), XmlParser.extractAll(ok(handler, "DescribeVpcEndpoints"), "clientToken"));
    }

    @Test
    void theSameTokenWithAnotherParameterIsAMismatch() {
        String subnet = createSubnet("10.0.1.0/24");
        String otherSubnet = createSubnet("10.0.2.0/24");
        String group = createSecurityGroup("one");
        String[] request = {"VpcId", vpcId, "ServiceName", ECS, "VpcEndpointType", "Interface", "SubnetId.1", subnet,
                "SecurityGroupId.1", group, "PolicyDocument", "{}", "ClientToken", TOKEN};
        String first = endpointId(ok(handler, "CreateVpcEndpoint", request));

        assertMismatch(with(request, "VpcId", createVpc(handler)));
        assertMismatch(with(request, "ServiceName", S3));
        assertMismatch(with(request, "VpcEndpointType", "GatewayLoadBalancer"));
        assertMismatch(with(request, "SubnetId.1", otherSubnet));
        assertMismatch(with(request, "SubnetId.2", otherSubnet));
        assertMismatch(with(request, "SecurityGroupId.1", createSecurityGroup("two")));
        assertMismatch(with(request, "PolicyDocument", "{\"Version\":\"2012-10-17\"}"));
        assertMismatch(with(request, "PrivateDnsEnabled", "false"));
        assertMismatch(with(request, "IpAddressType", "dualstack"));
        assertMismatch(with(request, "RouteTableId.1", routeTableId()));
        assertMismatch(with(with(request, "SubnetConfiguration.1.SubnetId", subnet),
                "SubnetConfiguration.1.Ipv4", "10.0.1.50"));
        assertEquals(List.of(first), endpointIds(handler));
    }

    @Test
    void theSameTokenWithOtherTagsIsAMismatch() {
        String first = endpointId(ok(handler, "CreateVpcEndpoint", gatewayEndpoint(TOKEN, vpcId, "web")));

        assertMismatch(gatewayEndpoint(TOKEN, vpcId, "api"));
        assertMismatch("VpcId", vpcId, "ServiceName", S3, "ClientToken", TOKEN);
        assertEquals(List.of(first), endpointIds(handler));
    }

    /** The order of the subnets, and a parameter sent with the value it defaults to, make no other request. */
    @Test
    void aRetryThatReordersTheSubnetsOrNamesTheDefaultsReturnsTheFirstEndpoint() {
        String subnet = createSubnet("10.0.1.0/24");
        String otherSubnet = createSubnet("10.0.2.0/24");
        String first = endpointId(ok(handler, "CreateVpcEndpoint", "VpcId", vpcId, "ServiceName", ECS,
                "VpcEndpointType", "Interface", "SubnetId.1", subnet, "SubnetId.2", otherSubnet,
                "ClientToken", TOKEN));

        String retry = ok(handler, "CreateVpcEndpoint", "VpcId", vpcId, "ServiceName", ECS,
                "VpcEndpointType", "Interface", "SubnetId.1", otherSubnet, "SubnetId.2", subnet,
                "PrivateDnsEnabled", "true", "IpAddressType", "ipv4", "ClientToken", TOKEN);

        assertEquals(first, endpointId(retry));
        assertEquals(List.of(first), endpointIds(handler));
    }

    /** An empty address pins none, as an omitted one does, so both are the same request. */
    @Test
    void aRetryThatSendsAnEmptySubnetAddressInsteadOfNoneReturnsTheFirstEndpoint() {
        String subnet = createSubnet("10.0.1.0/24");
        String[] request = {"VpcId", vpcId, "ServiceName", ECS, "VpcEndpointType", "Interface",
                "SubnetConfiguration.1.SubnetId", subnet, "ClientToken", TOKEN};
        String first = endpointId(ok(handler, "CreateVpcEndpoint", request));

        String[] retry = with(with(request, "SubnetConfiguration.1.Ipv4", ""), "SubnetConfiguration.1.Ipv6", "");

        assertEquals(first, endpointId(ok(handler, "CreateVpcEndpoint", retry)));
        assertEquals(List.of(first), endpointIds(handler));
    }

    /** The order of the subnets does not matter, but the first of two addresses for one subnet is the one used. */
    @Test
    void aRetryMayReorderSubnetConfigurationsButNotTheAddressesOfOneSubnet() {
        String subnet = createSubnet("10.0.1.0/24");
        String otherSubnet = createSubnet("10.0.2.0/24");
        String first = endpointId(ok(handler, "CreateVpcEndpoint",
                pinned(subnet, "10.0.1.50", subnet, "10.0.1.60", otherSubnet, "10.0.2.50")));

        String retry = ok(handler, "CreateVpcEndpoint",
                pinned(otherSubnet, "10.0.2.50", subnet, "10.0.1.50", subnet, "10.0.1.60"));

        assertEquals(first, endpointId(retry));
        assertMismatch(pinned(subnet, "10.0.1.60", subnet, "10.0.1.50", otherSubnet, "10.0.2.50"));
        assertEquals(List.of(first), endpointIds(handler));
    }

    /** The retry is compared with the first request, not with the endpoint as it is now. */
    @Test
    void aRetryStillMatchesAfterTheEndpointWasTaggedAndModified() {
        String[] request = gatewayEndpoint(TOKEN, vpcId, "web");
        String first = endpointId(ok(handler, "CreateVpcEndpoint", request));
        ok(handler, "CreateTags", "ResourceId.1", first, "Tag.1.Key", "Team", "Tag.1.Value", "network");
        ok(handler, "ModifyVpcEndpoint", "VpcEndpointId", first, "AddRouteTableId.1", routeTableId());

        String retry = ok(handler, "CreateVpcEndpoint", request);

        assertEquals(first, endpointId(retry));
        assertEquals(List.of("Name", "Team"), XmlParser.extractAll(retry, "key").stream().sorted().toList());
        assertEquals(List.of(first), endpointIds(handler));
    }

    /** The first call already succeeded, so what it named is not looked up again. */
    @Test
    void aRetryReturnsTheEndpointAfterItsRouteTableWasDeleted() {
        String routeTable = XmlParser.extractFirst(ok(handler, "CreateRouteTable", "VpcId", vpcId),
                "routeTableId", null);
        String[] request = {"VpcId", vpcId, "ServiceName", S3, "RouteTableId.1", routeTable, "ClientToken", TOKEN};
        String first = endpointId(ok(handler, "CreateVpcEndpoint", request));
        ok(handler, "ModifyVpcEndpoint", "VpcEndpointId", first, "RemoveRouteTableId.1", routeTable);
        ok(handler, "DeleteRouteTable", "RouteTableId", routeTable);

        assertEquals(first, endpointId(ok(handler, "CreateVpcEndpoint", request)));
    }

    @Test
    void withoutATokenEveryCallCreatesAnEndpoint() {
        String body = ok(handler, "CreateVpcEndpoint", gatewayEndpoint(null, vpcId, "web"));
        String second = endpointId(ok(handler, "CreateVpcEndpoint", gatewayEndpoint(null, vpcId, "web")));

        assertNull(XmlParser.extractFirst(body, "clientToken", null));
        assertNotEquals(endpointId(body), second);
        assertEquals(List.of(endpointId(body), second).stream().sorted().toList(), endpointIds(handler));
    }

    @Test
    void aDeletedEndpointNoLongerHoldsItsToken() {
        String[] request = gatewayEndpoint(TOKEN, vpcId, "web");
        String first = endpointId(ok(handler, "CreateVpcEndpoint", request));
        ok(handler, "DeleteVpcEndpoints", "VpcEndpointId.1", first);

        String second = endpointId(ok(handler, "CreateVpcEndpoint", request));

        assertNotEquals(first, second);
        assertEquals(List.of(second), endpointIds(handler));
    }

    @Test
    void aDryRunNeitherUsesATokenNorAnswersWithItsEndpoint() {
        String[] request = gatewayEndpoint(TOKEN, vpcId, "web");
        assertDryRunOperation(send(handler, "CreateVpcEndpoint", with(request, "DryRun", "true")));
        assertEquals(List.of(), endpointIds(handler));

        String[] other = gatewayEndpoint(TOKEN, vpcId, "api");
        String first = endpointId(ok(handler, "CreateVpcEndpoint", other));

        assertDryRunOperation(send(handler, "CreateVpcEndpoint", with(other, "DryRun", "true")));
        assertEquals(List.of(first), endpointIds(handler));
    }

    /** The EC2 idempotency guide scopes the token to the Region. */
    @Test
    void theSameTokenInAnotherRegionCreatesThatRegionsOwnEndpoint() {
        String first = endpointId(ok(handler, "CreateVpcEndpoint", gatewayEndpoint(TOKEN, vpcId, "web")));
        String otherVpc = XmlParser.extractFirst(okIn("eu-west-1", handler, "CreateVpc", "CidrBlock", "10.0.0.0/16"),
                "vpcId", null);

        String second = endpointId(okIn("eu-west-1", handler, "CreateVpcEndpoint",
                gatewayEndpoint(TOKEN, otherVpc, "web")));

        assertNotEquals(first, second);
        assertEquals(List.of(first), endpointIds(handler));
        assertEquals(List.of(second),
                XmlParser.extractAll(okIn("eu-west-1", handler, "DescribeVpcEndpoints"), "vpcEndpointId"));
    }

    @Test
    void theSameTokenInAnotherAccountCreatesThatAccountsOwnEndpoint() {
        RequestContext context = new RequestContext();
        context.setAccountId("111111111111");
        Ec2QueryHandler shared = queryHandler(mockModeService(context, null));
        String first = endpointId(ok(shared, "CreateVpcEndpoint", gatewayEndpoint(TOKEN, createVpc(shared), "web")));

        context.setAccountId("222222222222");
        String second = endpointId(ok(shared, "CreateVpcEndpoint", gatewayEndpoint(TOKEN, createVpc(shared), "web")));

        assertNotEquals(first, second);
        assertEquals(List.of(second), endpointIds(shared));
    }

    @Test
    void concurrentCreatesWithOneClientTokenMakeOneEndpoint() throws Exception {
        for (int round = 0; round < 20; round++) {
            Ec2QueryHandler racing = queryHandler(mockModeService());
            String[] request = gatewayEndpoint(TOKEN, createVpc(racing), "web");

            StartGate.Results<String> results = StartGate.runConcurrently(8, index ->
                    endpointId(ok(racing, "CreateVpcEndpoint", request)));

            assertEquals(List.of(), results.errors(), "round " + round);
            Set<String> distinct = Set.copyOf(results.values());
            assertEquals(1, distinct.size(), "round " + round + ": " + distinct);
            assertEquals(List.copyOf(distinct), endpointIds(racing));
        }
    }

    private void assertMismatch(String... params) {
        assertError(send(handler, "CreateVpcEndpoint", params), MISMATCH_CODE, MISMATCH);
    }

    /** An S3 gateway endpoint in {@code vpc} tagged with {@code Name}; a null token is left out. */
    private static String[] gatewayEndpoint(String token, String vpc, String name) {
        String[] params = {"VpcId", vpc, "ServiceName", S3, "TagSpecification.1.ResourceType", "vpc-endpoint",
                "TagSpecification.1.Tag.1.Key", "Name", "TagSpecification.1.Tag.1.Value", name};
        return token == null ? params : with(params, "ClientToken", token);
    }

    /** An interface endpoint with a SubnetConfiguration for each pair of subnet and IPv4 address. */
    private String[] pinned(String... subnetsAndAddresses) {
        List<String> params = new ArrayList<>(List.of("VpcId", vpcId, "ServiceName", ECS,
                "VpcEndpointType", "Interface", "ClientToken", TOKEN));
        for (int i = 0; i < subnetsAndAddresses.length; i += 2) {
            String prefix = "SubnetConfiguration." + (i / 2 + 1);
            params.addAll(List.of(prefix + ".SubnetId", subnetsAndAddresses[i],
                    prefix + ".Ipv4", subnetsAndAddresses[i + 1]));
        }
        return params.toArray(String[]::new);
    }

    /** {@code params} with {@code name} set to {@code value}, replaced where it is already there. */
    private static String[] with(String[] params, String name, String value) {
        List<String> changed = new ArrayList<>(Arrays.asList(params));
        for (int i = 0; i < changed.size(); i += 2) {
            if (name.equals(changed.get(i))) {
                changed.set(i + 1, value);
                return changed.toArray(String[]::new);
            }
        }
        changed.addAll(List.of(name, value));
        return changed.toArray(String[]::new);
    }

    private static String createVpc(Ec2QueryHandler handler) {
        return XmlParser.extractFirst(ok(handler, "CreateVpc", "CidrBlock", "10.0.0.0/16"), "vpcId", null);
    }

    private String createSubnet(String cidr) {
        return XmlParser.extractFirst(ok(handler, "CreateSubnet", "VpcId", vpcId, "CidrBlock", cidr),
                "subnetId", null);
    }

    private String createSecurityGroup(String name) {
        return XmlParser.extractFirst(ok(handler, "CreateSecurityGroup", "VpcId", vpcId, "GroupName", name,
                "GroupDescription", name), "groupId", null);
    }

    /** The VPC's main route table. */
    private String routeTableId() {
        return XmlParser.extractFirst(ok(handler, "DescribeRouteTables", "Filter.1.Name", "vpc-id",
                "Filter.1.Value.1", vpcId), "routeTableId", null);
    }

    private static List<String> endpointIds(Ec2QueryHandler handler) {
        return XmlParser.extractAll(ok(handler, "DescribeVpcEndpoints"), "vpcEndpointId").stream().sorted().toList();
    }

    private static String endpointId(String body) {
        return XmlParser.extractFirst(body, "vpcEndpointId", null);
    }
}
