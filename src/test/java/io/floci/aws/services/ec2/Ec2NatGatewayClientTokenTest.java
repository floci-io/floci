package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlParser;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * CreateNatGateway's ClientToken. The AWS SDKs and CLI fill it in on every call, as Terraform's aws_nat_gateway
 * does, and resend it when they retry, so a retry with the token and the first call's request returns the first call's gateway and creates no other. The token
 * with other parameters or other creation tags fails with IdempotentParameterMismatch; without a token every call
 * creates a gateway.
 */
class Ec2NatGatewayClientTokenTest {

    private static final String TOKEN = "a3c0f6d2-58b4-4e0f-9b0e-2c4d7e1f9a63";

    private final Ec2QueryHandler handler = queryHandler(mockModeService());
    private final String subnetId = subnetIds(handler).get(0);

    @Test
    void aRetryWithTheSameTokenReturnsTheFirstPrivateGateway() {
        String body = ok(handler, "CreateNatGateway", privateGateway(TOKEN, subnetId, "web"));
        String first = natGatewayId(body);

        assertEquals(TOKEN, XmlParser.extractFirst(body, "clientToken", null));
        assertEquals(first, natGatewayId(ok(handler, "CreateNatGateway", privateGateway(TOKEN, subnetId, "web"))));
        assertEquals(List.of(first), natGatewayIds());
    }

    /** The first gateway holds the Elastic IP, so a second create for it would be a failed gateway. */
    @Test
    void aRetryWithTheSameTokenReturnsTheFirstPublicGatewayAndKeepsItsElasticIp() {
        String allocationId = XmlParser.extractFirst(ok(handler, "AllocateAddress", "Domain", "vpc"),
                "allocationId", null);
        String[] params = {"SubnetId", subnetId, "AllocationId", allocationId, "ClientToken", TOKEN};
        String first = natGatewayId(ok(handler, "CreateNatGateway", params));

        String retry = ok(handler, "CreateNatGateway", params);

        assertEquals(first, natGatewayId(retry));
        assertEquals("available", XmlParser.extractFirst(retry, "state", null));
        assertEquals(List.of(first), natGatewayIds());
    }

    /** A failed gateway holds no Elastic IP, so the address can be released while the gateway is still stored. */
    @Test
    void aRetryReturnsAFailedGatewayAfterItsElasticIpWasReleased() {
        String allocationId = XmlParser.extractFirst(ok(handler, "AllocateAddress", "Domain", "vpc"),
                "allocationId", null);
        String holder = natGatewayId(ok(handler, "CreateNatGateway", "SubnetId", subnetId,
                "AllocationId", allocationId));
        String[] params = {"SubnetId", subnetId, "AllocationId", allocationId, "ClientToken", TOKEN};
        String failed = natGatewayId(ok(handler, "CreateNatGateway", params));
        ok(handler, "DeleteNatGateway", "NatGatewayId", holder);
        ok(handler, "ReleaseAddress", "AllocationId", allocationId);

        String retry = ok(handler, "CreateNatGateway", params);

        assertEquals(failed, natGatewayId(retry));
        assertEquals("failed", XmlParser.extractFirst(retry, "state", null));
    }

    /** The first gateway holds the address, so a second create for it would fail with InvalidIPAddress.InUse. */
    @Test
    void aRetryWithTheSameTokenAndAPrivateAddressReturnsTheFirstGateway() {
        String address = XmlParser.extractFirst(ok(handler, "DescribeSubnets", "SubnetId.1", subnetId),
                "cidrBlock", null).replaceFirst("\\.0/\\d+$", ".50");
        String[] params = {"SubnetId", subnetId, "ConnectivityType", "private", "PrivateIpAddress", address,
                "ClientToken", TOKEN};
        String first = natGatewayId(ok(handler, "CreateNatGateway", params));

        assertEquals(first, natGatewayId(ok(handler, "CreateNatGateway", params)));
        assertEquals(List.of(first), natGatewayIds());
    }

    @Test
    void theSameTokenWithAnotherSubnetConnectivityOrTagsIsAMismatch() {
        String first = natGatewayId(ok(handler, "CreateNatGateway", privateGateway(TOKEN, subnetId, "web")));
        String otherSubnet = subnetIds(handler).get(1);

        assertMismatch(send(handler, "CreateNatGateway", privateGateway(TOKEN, otherSubnet, "web")));
        assertMismatch(send(handler, "CreateNatGateway", privateGateway(TOKEN, subnetId, "api")));
        assertMismatch(send(handler, "CreateNatGateway", "SubnetId", subnetId, "ConnectivityType", "private",
                "ClientToken", TOKEN));
        assertMismatch(send(handler, "CreateNatGateway", "SubnetId", subnetId, "ConnectivityType", "private",
                "SecondaryPrivateIpAddressCount", "2", "ClientToken", TOKEN,
                "TagSpecification.1.ResourceType", "natgateway",
                "TagSpecification.1.Tag.1.Key", "Name", "TagSpecification.1.Tag.1.Value", "web"));
        assertEquals(List.of(first), natGatewayIds());
    }

    /** The retry is compared with the first request, not with the gateway's tags as they are now. */
    @Test
    void aRetryStillMatchesAfterTheGatewayWasTagged() {
        String first = natGatewayId(ok(handler, "CreateNatGateway", privateGateway(TOKEN, subnetId, "web")));
        ok(handler, "CreateTags", "ResourceId.1", first, "Tag.1.Key", "Team", "Tag.1.Value", "network");

        String retry = ok(handler, "CreateNatGateway", privateGateway(TOKEN, subnetId, "web"));

        assertEquals(first, natGatewayId(retry));
        assertEquals(List.of("Name", "Team"), XmlParser.extractAll(retry, "key").stream().sorted().toList());
        assertEquals(List.of(first), natGatewayIds());
    }

    @Test
    void withoutATokenEveryCallCreatesAGateway() {
        String first = natGatewayId(ok(handler, "CreateNatGateway", privateGateway(null, subnetId, "web")));
        String second = natGatewayId(ok(handler, "CreateNatGateway", privateGateway(null, subnetId, "web")));

        assertNotEquals(first, second);
        assertEquals(List.of(first, second).stream().sorted().toList(), natGatewayIds());
    }

    @Test
    void aDeletedGatewayNoLongerHoldsItsToken() {
        String first = natGatewayId(ok(handler, "CreateNatGateway", privateGateway(TOKEN, subnetId, "web")));
        ok(handler, "DeleteNatGateway", "NatGatewayId", first);

        String second = natGatewayId(ok(handler, "CreateNatGateway", privateGateway(TOKEN, subnetId, "web")));

        assertNotEquals(first, second);
        assertEquals(List.of(second), natGatewayIds());
    }

    @Test
    void concurrentCreatesWithOneClientTokenMakeOneGateway() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 20; round++) {
                Ec2QueryHandler racing = queryHandler(mockModeService());
                String racingSubnet = subnetIds(racing).get(0);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<String>> ids = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    ids.add(pool.submit(() -> {
                        go.await();
                        return natGatewayId(ok(racing, "CreateNatGateway", privateGateway(TOKEN, racingSubnet, "web")));
                    }));
                }
                go.countDown();
                Set<String> distinct = ConcurrentHashMap.newKeySet();
                for (Future<String> id : ids) {
                    distinct.add(id.get());
                }
                assertEquals(1, distinct.size(), "round " + round + ": " + distinct);
                assertEquals(List.copyOf(distinct),
                        XmlParser.extractAll(ok(racing, "DescribeNatGateways"), "natGatewayId"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** A private gateway in {@code subnet} tagged with {@code Name}; a null token is left out. */
    private static String[] privateGateway(String token, String subnet, String name) {
        List<String> params = new ArrayList<>(List.of("SubnetId", subnet, "ConnectivityType", "private",
                "TagSpecification.1.ResourceType", "natgateway",
                "TagSpecification.1.Tag.1.Key", "Name", "TagSpecification.1.Tag.1.Value", name));
        if (token != null) {
            params.addAll(List.of("ClientToken", token));
        }
        return params.toArray(String[]::new);
    }

    private static List<String> subnetIds(Ec2QueryHandler handler) {
        return XmlParser.extractAll(ok(handler, "DescribeSubnets"), "subnetId").stream().sorted().toList();
    }

    private List<String> natGatewayIds() {
        return XmlParser.extractAll(ok(handler, "DescribeNatGateways"), "natGatewayId").stream().sorted().toList();
    }

    private static String natGatewayId(String body) {
        return XmlParser.extractFirst(body, "natGatewayId", null);
    }

    private static void assertMismatch(Response response) {
        String body = String.valueOf(response.getEntity());
        assertEquals(400, response.getStatus(), body);
        assertEquals("IdempotentParameterMismatch", XmlParser.extractFirst(body, "Code", null), body);
    }
}
