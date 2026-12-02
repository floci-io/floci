package io.floci.aws.core.common.dns;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.CreateDomainNameResponse;
import software.amazon.awssdk.services.apigateway.model.EndpointType;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.AliasTarget;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A Route 53 alias to a regional API Gateway custom domain, queried over UDP. */
@QuarkusTest
class ApiGatewayAliasDnsIntegrationTest {
    private static final String CERTIFICATE_ARN =
            "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";

    @Inject
    EmbeddedDnsServer dns;
    @Inject
    Vertx vertx;

    @Test
    void anAliasToARegionalCustomDomainResolvesToTheListener() throws Exception {
        try (ApiGatewayClient apigateway = AwsTestClients.create(
                     ApiGatewayClient.builder(), "730000000001", Region.US_EAST_1);
             Route53Client route53 = AwsTestClients.create(
                     Route53Client.builder(), "730000000001", Region.US_EAST_1)) {
            String zoneName = UUID.randomUUID() + ".example.test";
            String name = "gateway." + zoneName;
            String zone = null;
            ResourceRecordSet installed = null;
            DatagramSocket listener = null;
            try {
                listener = dns.bind(vertx, "127.0.0.1", 0, false)
                        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                CreateDomainNameResponse domain = apigateway.createDomainName(r -> r.domainName(name)
                        .regionalCertificateArn(CERTIFICATE_ARN)
                        .endpointConfiguration(c -> c.types(EndpointType.REGIONAL)));
                zone = route53.createHostedZone(r -> r.name(zoneName)
                        .callerReference(UUID.randomUUID().toString())).hostedZone().id();

                installed = alias(name, domain.regionalDomainName(), domain.regionalHostedZoneId());
                change(route53, zone, ChangeAction.CREATE, installed);
                assertAddress(query(listener, name), "127.0.0.1");

                installed = alias(name, domain.regionalDomainName(), "WRONG");
                change(route53, zone, ChangeAction.UPSERT, installed);
                assertEquals(5, rcode(query(listener, name)));

                change(route53, zone, ChangeAction.DELETE, installed);
                installed = null;
                apigateway.deleteDomainName(r -> r.domainName(name));
            } finally {
                if (listener != null) {
                    listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                }
                if (installed != null) {
                    change(route53, zone, ChangeAction.DELETE, installed);
                }
                if (zone != null) {
                    String created = zone;
                    route53.deleteHostedZone(r -> r.id(created));
                }
            }
        }
    }

    @Test
    void anAliasResolvesAnotherAccountsDomainAndIsRefusedOnceTheNameIsDuplicated() throws Exception {
        try (ApiGatewayClient owner = AwsTestClients.create(
                     ApiGatewayClient.builder(), "730000000003", Region.US_EAST_1);
             ApiGatewayClient other = AwsTestClients.create(
                     ApiGatewayClient.builder(), "730000000004", Region.EU_WEST_1);
             Route53Client route53 = AwsTestClients.create(
                     Route53Client.builder(), "730000000004", Region.US_EAST_1)) {
            String zoneName = UUID.randomUUID() + ".example.test";
            String name = "gateway." + zoneName;
            String zone = null;
            ResourceRecordSet installed = null;
            DatagramSocket listener = null;
            boolean ownerDomain = false;
            boolean otherDomain = false;
            try {
                listener = dns.bind(vertx, "127.0.0.1", 0, false)
                        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                CreateDomainNameResponse domain = owner.createDomainName(r -> r.domainName(name)
                        .regionalCertificateArn(CERTIFICATE_ARN)
                        .endpointConfiguration(c -> c.types(EndpointType.REGIONAL)));
                ownerDomain = true;
                zone = route53.createHostedZone(r -> r.name(zoneName)
                        .callerReference(UUID.randomUUID().toString())).hostedZone().id();
                installed = alias(name, domain.regionalDomainName().toUpperCase(Locale.ROOT),
                        domain.regionalHostedZoneId());
                change(route53, zone, ChangeAction.CREATE, installed);
                assertAddress(query(listener, name), "127.0.0.1");

                other.createDomainName(r -> r.domainName(name)
                        .regionalCertificateArn(CERTIFICATE_ARN.replace("us-east-1", "eu-west-1"))
                        .endpointConfiguration(c -> c.types(EndpointType.REGIONAL)));
                otherDomain = true;
                assertEquals(5, rcode(query(listener, name)));
            } finally {
                if (listener != null) {
                    listener.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
                }
                if (installed != null) {
                    change(route53, zone, ChangeAction.DELETE, installed);
                }
                if (zone != null) {
                    String created = zone;
                    route53.deleteHostedZone(r -> r.id(created));
                }
                if (ownerDomain) {
                    owner.deleteDomainName(r -> r.domainName(name));
                }
                if (otherDomain) {
                    other.deleteDomainName(r -> r.domainName(name));
                }
            }
        }
    }

    private static ResourceRecordSet alias(String name, String target, String zone) {
        return ResourceRecordSet.builder().name(name).type("A").aliasTarget(AliasTarget.builder()
                .dnsName(target + ".").hostedZoneId(zone).evaluateTargetHealth(false).build()).build();
    }

    private static void change(Route53Client client, String zone, ChangeAction action, ResourceRecordSet record) {
        client.changeResourceRecordSets(r -> r.hostedZoneId(zone).changeBatch(b -> b.changes(
                Change.builder().action(action).resourceRecordSet(record).build())));
    }

    private static byte[] query(DatagramSocket listener, String name) throws Exception {
        byte[] request = DnsTestQuery.query(name, 1, 1234);
        // Vert.x and the JDK both name their UDP socket DatagramSocket.
        try (java.net.DatagramSocket client = new java.net.DatagramSocket(
                0, InetAddress.getByName("127.0.0.1"))) {
            client.connect(InetAddress.getByName(listener.localAddress().host()), listener.localAddress().port());
            client.setSoTimeout(5000);
            client.send(new DatagramPacket(request, request.length));
            DatagramPacket reply = new DatagramPacket(new byte[4096], 4096);
            client.receive(reply);
            return Arrays.copyOf(reply.getData(), reply.getLength());
        }
    }

    private static int rcode(byte[] answer) {
        return ByteBuffer.wrap(answer).getShort(2) & 15;
    }

    private static void assertAddress(byte[] answer, String address) {
        ByteBuffer packet = ByteBuffer.wrap(answer);
        assertEquals(0, rcode(answer));
        assertEquals(1, packet.getShort(6));
        packet.position(12);
        EmbeddedDnsServer.readName(packet, answer);
        packet.getInt();
        EmbeddedDnsServer.readName(packet, answer);
        assertEquals(1, packet.getShort());
        assertEquals(1, packet.getShort());
        packet.getInt();
        assertEquals(4, packet.getShort());
        byte[] value = new byte[4];
        packet.get(value);
        assertArrayEquals(new DnsRecord.Address(1, address).data(), value);
    }
}
