package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.rds.RdsDnsRecordSource;
import io.floci.aws.services.rds.RdsEndpointAddresses;
import io.floci.aws.services.route53.Route53DnsRecordSource;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.route53.model.VpcAssociation;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ParallelLocks;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.datagram.DatagramSocket;
import io.vertx.core.datagram.DatagramSocketOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
class Route53DnsPacketIntegrationTest {
    @Inject
    Route53Service route53;
    @Inject
    Route53DnsRecordSource source;
    @Inject
    Vertx vertx;
    @Inject
    EmulatorConfig config;

    @Inject
    Ec2MetadataServer metadata;
    @Inject
    jakarta.enterprise.inject.Instance<DnsClientVpcSource> origins; // CDI Instance and the EC2 model share a name.

    private final List<String> zoneIds = new ArrayList<>();

    @Test
    void conflictingRuntimeOriginsRefusePrivateRecordsAcrossTheWire() throws Exception {
        String zone = uniqueName() + ".example";
        String id;
        try (Route53Client client = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1)) {
            id = client.createHostedZone(request -> request.name(zone).callerReference(UUID.randomUUID().toString())
                    .vpc(vpc -> vpc.vpcId("vpc-conflict").vpcRegion("us-east-1"))).hostedZone().id();
            zoneIds.add(id);
        }
        String name = "service." + zone;
        change(id, "CREATE", record(name, "A", 17, "192.0.2.17"));
        DnsClientVpcSource known = address -> Optional.of(new DnsClientVpcSource.ClientVpc(
                config.defaultAccountId(), "us-east-1", "vpc-conflict"));
        byte[] request = DnsTestQuery.query(name, 1, 0x1234);
        for (DnsClientVpcSource.ClientVpc other : List.of(
                new DnsClientVpcSource.ClientVpc("111111111111", "us-east-1", "vpc-conflict"),
                new DnsClientVpcSource.ClientVpc(config.defaultAccountId(), "us-west-2", "vpc-conflict"),
                new DnsClientVpcSource.ClientVpc(config.defaultAccountId(), "us-east-1", "vpc-other"))) {
            DnsClientVpcSource conflicting = address -> Optional.of(other);
            for (List<DnsClientVpcSource> providers : List.of(List.of(known, conflicting), List.of(conflicting, known))) {
                ByteBuffer response = ByteBuffer.wrap(queryWithOrigins(request, providers));
                assertEquals(5, response.getShort(2) & 15);
                assertEquals(0, response.getShort(6));
            }
        }
        DnsTestQuery.assertAddress(queryWithOrigins(request, List.of(known, known)), "192.0.2.17", name);
        DnsTestQuery.assertAddress(queryWithOrigins(request, List.of()), "192.0.2.17", name);
    }

    @Test
    @ResourceLock(ParallelLocks.PORTS)
    void ec2RuntimeOriginReconcilesPrivateDnsAccessAcrossTheWire() throws Exception {
        String zone = uniqueName() + ".example";
        String id;
        String publicId;
        try (Route53Client client = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1)) {
            publicId = client.createHostedZone(request -> request.name(zone).callerReference(UUID.randomUUID().toString()))
                    .hostedZone().id();
            zoneIds.add(publicId);
            id = client.createHostedZone(request -> request.name(zone).callerReference(UUID.randomUUID().toString())
                    .vpc(vpc -> vpc.vpcId("vpc-ec2-dns").vpcRegion("us-east-1"))).hostedZone().id();
            zoneIds.add(id);
        }
        String name = "service." + zone;
        change(id, "CREATE", record(name, "A", 17, "192.0.2.17"));
        change(publicId, "CREATE", record(name, "A", 31, "203.0.113.17"));
        Instance instance = new Instance();
        instance.setInstanceId("i-" + UUID.randomUUID());
        instance.setOwnerId(config.defaultAccountId());
        instance.setRegion("us-east-1");
        instance.setVpcId("vpc-ec2-dns");
        List<DnsClientVpcSource> runtimeOrigins = origins.stream().toList();
        byte[] request = DnsTestQuery.query(name, 1, 0x1234);
        try {
            DnsTestQuery.assertAddress(queryWithOrigins(request, runtimeOrigins), "192.0.2.17", name);
            metadata.registerContainer("127.0.0.1", instance.getInstanceId(), instance);
            byte[] allowed = queryWithOrigins(request, runtimeOrigins);
            assertPrivateHeader(allowed, 0, 1);
            assertEquals(17, ByteBuffer.wrap(allowed).getInt(request.length + 6));
            assertArrayEquals(new DnsRecord.Address(1, "192.0.2.17").data(),
                    Arrays.copyOfRange(allowed, allowed.length - 4, allowed.length));
            metadata.reconcileContainerAddresses(Set.of("192.0.2.99"), instance);
            DnsTestQuery.assertAddress(queryWithOrigins(request, runtimeOrigins), "192.0.2.17", name);
            metadata.reconcileContainerAddresses(Set.of("127.0.0.1"), instance);
            assertPrivateHeader(queryWithOrigins(request, runtimeOrigins), 0, 1);
            instance.setRegion("us-west-2");
            DnsTestQuery.assertAddress(queryWithOrigins(request, runtimeOrigins), "203.0.113.17", name);
            instance.setRegion("us-east-1");
            instance.setOwnerId("222222222222");
            DnsTestQuery.assertAddress(queryWithOrigins(request, runtimeOrigins), "203.0.113.17", name);
            instance.setOwnerId(config.defaultAccountId());
            instance.setVpcId("vpc-other");
            DnsTestQuery.assertAddress(queryWithOrigins(request, runtimeOrigins), "203.0.113.17", name);
            instance.setVpcId("vpc-ec2-dns");
            metadata.unregisterInstance(instance);
            DnsTestQuery.assertAddress(queryWithOrigins(request, runtimeOrigins), "192.0.2.17", name);
        } finally {
            metadata.unregisterInstance(instance);
        }
    }

    @Test
    void privateSrvPreservesEveryFieldAndTtlAcrossTheWire() throws Exception {
        String zone = uniqueName() + ".example";
        String id = route53.createHostedZone(zone, UUID.randomUUID().toString(), null,
                new VpcAssociation("vpc-srv", "us-east-1")).zone().getId();
        zoneIds.add(id);
        String name = "_api._tcp." + zone;
        change(id, "CREATE", record(name, "SRV", 17,
                "20 0 8080 first." + zone + ".", "10 100 65535 second." + zone));

        byte[] request = DnsTestQuery.query(name, 33, 0x1234);
        byte[] response = query(request, "vpc-srv");
        assertPrivateHeader(response, 0, 2);
        ByteBuffer packet = ByteBuffer.wrap(response);
        packet.position(request.length);
        List<String> values = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            assertEquals(name, EmbeddedDnsServer.readName(packet, response));
            assertEquals(33, packet.getShort());
            assertEquals(1, packet.getShort());
            assertEquals(17, packet.getInt());
            int length = Short.toUnsignedInt(packet.getShort());
            int start = packet.position();
            values.add(Short.toUnsignedInt(packet.getShort()) + " "
                    + Short.toUnsignedInt(packet.getShort()) + " "
                    + Short.toUnsignedInt(packet.getShort()) + " "
                    + EmbeddedDnsServer.readName(packet, response));
            assertEquals(start + length, packet.position());
        }
        assertEquals(List.of("10 100 65535 second." + zone, "20 0 8080 first." + zone),
                values.stream().sorted().toList());

        assertPrivateHeader(query(DnsTestQuery.query(name, 1, 0x1234), "vpc-srv"), 0, 0);
        assertPrivateHeader(query(DnsTestQuery.query("_tcp." + zone, 33, 0x1234), "vpc-srv"), 0, 0);
        assertPrivateHeader(query(DnsTestQuery.query("absent." + zone, 33, 0x1234), "vpc-srv"), 3, 0);
    }

    @ParameterizedTest
    @CsvSource({"1,1", "2,1", "1,28", "2,28"})
    void privateCnamePreservesMissingTargetResponseAcrossTheWire(int depth, int type) throws Exception {
        String name = uniqueName() + ".example";
        String id = route53.createHostedZone(name, UUID.randomUUID().toString(), null,
                new VpcAssociation("vpc-cname-negative", "us-east-1")).zone().getId();
        zoneIds.add(id);
        String missing = "missing." + name;
        for (int hop = 0; hop < depth; hop++) {
            String target = hop + 1 == depth ? missing : "alias" + (hop + 1) + "." + name;
            change(id, "CREATE", record("alias" + hop + "." + name, "CNAME", 30, target + "."));
        }

        assertEquals(3, ByteBuffer.wrap(query(DnsTestQuery.query(missing, type, 0x1234), "vpc-cname-negative")).getShort(2) & 15);
        byte[] response = query(DnsTestQuery.query("alias0." + name, type, 0x1234), "vpc-cname-negative");
        assertEquals(3, ByteBuffer.wrap(response).getShort(2) & 15,
                "A private CNAME must preserve its target's NXDOMAIN response");
        assertEquals(0, ByteBuffer.wrap(response).getShort(6));

        ResourceRecordSet text = record(missing, "TXT", 60, "\"present\"");
        change(id, "CREATE", text);
        byte[] noData = query(DnsTestQuery.query("alias0." + name, type, 0x1234), "vpc-cname-negative");
        assertEquals(0, ByteBuffer.wrap(noData).getShort(2) & 15);
        assertEquals(0, ByteBuffer.wrap(noData).getShort(6));
        change(id, "DELETE", text);
        assertEquals(3, ByteBuffer.wrap(query(DnsTestQuery.query("alias0." + name, type, 0x1234), "vpc-cname-negative")).getShort(2) & 15);

        change(id, "CREATE", record(missing, "A", 600, "192.0.2.17"));
        byte[] request = DnsTestQuery.query("alias0." + name, 1, 0x1234);
        byte[] restored = query(request, "vpc-cname-negative");
        assertEquals(0, ByteBuffer.wrap(restored).getShort(2) & 15);
        assertEquals(1, ByteBuffer.wrap(restored).getShort(6));
        assertEquals(30, ByteBuffer.wrap(restored).getInt(request.length + 6));
        assertArrayEquals(new DnsRecord.Address(1, "192.0.2.17").data(),
                Arrays.copyOfRange(restored, restored.length - 4, restored.length));
    }

    @AfterEach
    void deleteOwnedZones() {
        for (String id : zoneIds.reversed()) {
            String apex = route53.getHostedZone(id).getName();
            List<Map<String, Object>> deletes = route53.listResourceRecordSets(id, null, null, 100).stream()
                    .filter(record -> !(record.getName().equals(apex)
                            && ("NS".equals(record.getType()) || "SOA".equals(record.getType()))))
                    .map(record -> Map.<String, Object>of("action", "DELETE", "rrs", record)).toList();
            if (!deletes.isEmpty()) {
                route53.changeResourceRecordSets(id, deletes, null);
            }
            route53.deleteHostedZone(id);
        }
    }

    @Test
    void apiChangesAndDeletesReachAuthoritativeTxtDespiteAwsEndpointSpoofing() throws Exception {
        String name = uniqueName() + ".amazonaws.com";
        String id = createZone(name);
        String endpoint = "version." + name;
        for (String value : List.of("first", "second")) {
            given().contentType("application/xml").body("""
                    <ChangeResourceRecordSetsRequest xmlns="https://route53.amazonaws.com/doc/2013-04-01/">
                      <ChangeBatch><Changes><Change><Action>UPSERT</Action><ResourceRecordSet>
                        <Name>%s</Name><Type>TXT</Type><TTL>17</TTL>
                        <ResourceRecords><ResourceRecord><Value>"%s"</Value></ResourceRecord></ResourceRecords>
                      </ResourceRecordSet></Change></Changes></ChangeBatch>
                    </ChangeResourceRecordSetsRequest>
                    """.formatted(endpoint, value))
                    .post("/2013-04-01/hostedzone/" + id + "/rrset").then().statusCode(200);
            byte[] request = DnsTestQuery.query(endpoint, 16, 0x1234);
            byte[] response = query(request);
            assertHeader(response, 0, true, 1, 0);
            assertEquals(17, ByteBuffer.wrap(response).getInt(request.length + 6));
            assertArrayEquals(new DnsRecord.Txt("\"" + value + "\"").data(),
                    Arrays.copyOfRange(response, request.length + 12, response.length));
        }
        change(id, "DELETE", record(endpoint, "TXT", 17, "\"second\""));
        assertNegative(query(DnsTestQuery.query(endpoint, 16, 0x1234)), name, 3, 900);
    }

    @ParameterizedTest
    @CsvSource({"A,1,192.0.2.7,192.0.2.8", "AAAA,28,2001:db8::7,2001:db8::8"})
    void sdkAddressChangesAndDeletesReachAuthoritativeDns(
            String recordType, int type, String first, String second) throws Exception {
        String name = uniqueName() + ".example";
        String id = createZone(name);
        String endpoint = "address." + name;
        try (Route53Client client = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1)) {
            for (String value : List.of(first, second)) {
                client.changeResourceRecordSets(request -> request.hostedZoneId(id).changeBatch(batch -> batch
                        .changes(change -> change.action("UPSERT").resourceRecordSet(record -> record
                                .name(endpoint).type(recordType).ttl(17L)
                                .resourceRecords(resource -> resource.value(value))))));
                byte[] request = DnsTestQuery.query(endpoint, type, 0x1234);
                byte[] response = query(request);
                assertHeader(response, 0, true, 1, 0);
                assertEquals(type, ByteBuffer.wrap(response).getShort(request.length + 2));
                assertEquals(17, ByteBuffer.wrap(response).getInt(request.length + 6));
                assertArrayEquals(new DnsRecord.Address(type, value).data(),
                        Arrays.copyOfRange(response, request.length + 12, response.length));
            }
            client.changeResourceRecordSets(request -> request.hostedZoneId(id).changeBatch(batch -> batch
                    .changes(change -> change.action("DELETE").resourceRecordSet(record -> record
                            .name(endpoint).type(recordType).ttl(17L)
                            .resourceRecords(resource -> resource.value(second))))));
        }
        assertNegative(query(DnsTestQuery.query(endpoint, type, 0x1234)), name, 3, 900);
    }

    @ParameterizedTest
    @CsvSource({"A,1,192.0.2.7,192.0.2.8", "AAAA,28,2001:db8::7,2001:db8::8"})
    void publicAddressSetsRetainValuesTtlAndNegativeAuthority(
            String recordType, int type, String first, String second) throws Exception {
        String name = uniqueName() + ".example";
        String id = createZone(name);
        String endpoint = "address." + name;
        change(id, "CREATE", record(endpoint, recordType, 23, first, second));
        byte[] request = DnsTestQuery.query(endpoint, type, 0x1234);
        byte[] response = query(request);
        assertHeader(response, 0, true, 2, 0);
        ByteBuffer packet = ByteBuffer.wrap(response);
        packet.position(request.length);
        for (String value : List.of(first, second)) {
            assertEquals(endpoint, EmbeddedDnsServer.readName(packet, response));
            assertEquals(type, packet.getShort());
            assertEquals(1, packet.getShort());
            assertEquals(23, packet.getInt());
            byte[] address = new byte[Short.toUnsignedInt(packet.getShort())];
            packet.get(address);
            assertArrayEquals(new DnsRecord.Address(type, value).data(), address);
        }
        assertEquals(0, packet.remaining());
        int otherAddressType = type == 1 ? 28 : 1;
        assertNegative(query(DnsTestQuery.query(endpoint, otherAddressType, 0x1234)), name, 0, 900);
        assertNegative(query(DnsTestQuery.query("missing." + name, type, 0x1234)), name, 3, 900);
    }

    @Test
    void delegationNamesAndSoaUseTheStoredZone() throws Exception {
        String name = uniqueName() + ".example";
        String id = createZone(name);
        List<String> expected = route53.getAssignedNameServers(id);
        byte[] request = DnsTestQuery.query(name, 2, 0x1234);
        byte[] response = query(request);
        assertHeader(response, 0, true, 4, 0);
        ByteBuffer packet = ByteBuffer.wrap(response);
        packet.position(request.length);
        List<String> actual = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            EmbeddedDnsServer.readName(packet, response);
            assertEquals(2, packet.getShort());
            assertEquals(1, packet.getShort());
            packet.getInt();
            packet.getShort();
            actual.add(EmbeddedDnsServer.readName(packet, response));
        }
        assertEquals(expected, actual);
        ResourceRecordSet soa = route53.listResourceRecordSets(id, null, null, 100).stream()
                .filter(record -> "SOA".equals(record.getType())).findFirst().orElseThrow();
        byte[] soaRequest = DnsTestQuery.query(name, 6, 0x1234);
        byte[] soaResponse = query(soaRequest);
        assertHeader(soaResponse, 0, true, 1, 0);
        assertArrayEquals(new DnsRecord.Soa(soa.getRecords().getFirst().getValue()).data(),
                Arrays.copyOfRange(soaResponse, soaRequest.length + 12, soaResponse.length));
    }

    @Test
    void negativeAnswersDistinguishNamesEmptyNonterminalsAndWildcardMatches() throws Exception {
        String name = uniqueName() + ".example";
        String id = createZone(name);
        change(id, "UPSERT", record(name, "SOA", 120,
                "ns.example. host.example. 1 7200 900 1209600 30"));
        change(id, "CREATE", record("address." + name, "A", 60, "192.0.2.1"));
        change(id, "CREATE", record("leaf.branch." + name, "TXT", 60, "\"leaf\""));
        assertNegative(query(DnsTestQuery.query("address." + name, 16, 0x1234)), name, 0, 30);
        assertNegative(query(DnsTestQuery.query("branch." + name, 16, 0x1234)), name, 0, 30);
        assertNegative(query(DnsTestQuery.query("absent." + name, 16, 0x1234)), name, 3, 30);
        change(id, "CREATE", record("*." + name, "TXT", 45, "\"wildcard\""));
        assertHeader(query(DnsTestQuery.query("other." + name, 16, 0x1234)), 0, true, 1, 0);
        assertNegative(query(DnsTestQuery.query("missing.branch." + name, 16, 0x1234)), name, 3, 30);
    }

    @Test
    void mostSpecificZoneWinsAndDuplicateZoneIdentityIsRefused() throws Exception {
        String parent = uniqueName() + ".example";
        String child = "child." + parent;
        String parentId = createZone(parent);
        change(parentId, "CREATE", record("marker." + child, "TXT", 60, "\"parent\""));
        createZone(child);
        assertNegative(query(DnsTestQuery.query("marker." + child, 16, 0x1234)), child, 3, 900);
        createZone(child);
        assertHeader(query(DnsTestQuery.query("marker." + child, 16, 0x1234)), 5, false, 0, 0);
    }

    @Test
    void unsupportedTypesRoutingAndDelegationDoNotBecomeAuthoritativeNoData() throws Exception {
        String name = uniqueName() + ".example";
        String id = createZone(name);
        ResourceRecordSet weighted = record("weighted." + name, "TXT", 60, "\"one\"");
        weighted.setSetIdentifier("one");
        weighted.setWeight(1L);
        change(id, "CREATE", weighted);
        change(id, "CREATE", record("alias." + name, "CNAME", 60, "target.example."));
        change(id, "CREATE", record("delegated." + name, "NS", 60, "other.example."));
        for (int type : List.of(15, 5)) {
            assertTrue(source.resolveAuthoritative(name, type).isEmpty());
        }
        String emptyZone = uniqueName() + ".example";
        createZone(emptyZone);
        byte[] address = query(DnsTestQuery.query(emptyZone, 1, 0x1234));
        assertNegative(address, emptyZone, 0, 900);
        for (String label : List.of("weighted", "alias", "leaf.delegated")) {
            assertHeader(query(DnsTestQuery.query(label + "." + name, 16, 0x1234)), 5, false, 0, 0);
        }
    }

    @ParameterizedTest
    @CsvSource({"A,1,1", "AAAA,28,0"})
    void anOwnNameAliasToATargetFlociDoesNotServeAnswersAsTheEmulator(String recordType, int type, int answers)
            throws Exception {
        String zone = uniqueName() + ".localhost.floci.io";
        String id = createZone(zone);
        String name = "api.auth." + zone;
        AliasTarget cloudFront = new AliasTarget();
        cloudFront.setHostedZoneId("Z2FDTNDATAQYW2");
        cloudFront.setDnsName("d111111abcdef8.cloudfront.net.");
        ResourceRecordSet alias = new ResourceRecordSet();
        alias.setName(name);
        alias.setType(recordType);
        alias.setAliasTarget(cloudFront);
        change(id, "CREATE", alias);

        byte[] response = query(DnsTestQuery.query(name, type, 0x1234));
        assertPrivateHeader(response, 0, answers);
        if (type == 1) {
            DnsTestQuery.assertAddress(response, "127.0.0.1", name);
        }
        for (int field : List.of(2, 4, -1, -2)) {
            assertHeader(query(malformed(DnsTestQuery.query(name, type, 0x1234), field)), 5, false, 0, 0);
        }
    }

    /**
     * A public zone named like the suffix, holding an address record, a TXT record, an alias to a target Floci does not
     * serve, a record below a service name and one that makes an empty non-terminal, next to a second, empty zone named
     * like a service's endpoint domain. Each zone answers the name itself (records, NODATA, NXDOMAIN or REFUSED), and
     * an address query still gets the answer Floci gives before the zones exist. A packet the zone refuses on its own
     * stays refused.
     */
    @ParameterizedTest
    @CsvSource(textBlock = """
            '',                        1,  0, 0
            '',                        28, 0, 0
            abc123.dsql.us-east-1,     1,  3, 0
            abc123.dsql.us-east-1,     28, 3, 0
            uploads.s3,                1,  3, 0
            uploads.s3,                28, 3, 0
            s3,                        1,  3, 0
            s3,                        28, 3, 0
            sts.us-east-1,             1,  3, 0
            sts.us-east-1,             28, 3, 0
            foo,                       1,  3, 0
            foo,                       28, 3, 0
            api,                       1,  5, 0
            api,                       28, 0, 0
            plain,                     1,  0, 1
            plain,                     28, 0, 0
            us-east-1,                 1,  0, 0
            us-east-1,                 28, 0, 0
            txt,                       1,  0, 0
            txt,                       28, 0, 0
            sqs.us-east-1,             1,  0, 0
            sqs.us-east-1,             28, 0, 0
            execute-api.us-east-1,     1,  0, 0
            execute-api.us-east-1,     28, 0, 0
            abc.execute-api.us-east-1, 1,  3, 0
            abc.execute-api.us-east-1, 28, 3, 0
            """)
    void aPublicZoneNamedLikeTheSuffixLeavesEveryAddressAnswerUnderItToFloci(
            String label, int type, int zoneCode, int zoneAnswers) throws Exception {
        String suffix = EmbeddedDnsServer.DEFAULT_SUFFIX;
        String name = label.isEmpty() ? suffix : label + "." + suffix;
        byte[] request = DnsTestQuery.query(name, type, 0x1234);
        byte[] withoutZones = query(request);
        String id = createZone(suffix);
        change(id, "CREATE", record("plain." + suffix, "A", 60, "192.0.2.10"));
        change(id, "CREATE", record("txt." + suffix, "TXT", 60, "\"txt\""));
        change(id, "CREATE", record("app.us-east-1." + suffix, "A", 60, "192.0.2.11"));
        change(id, "CREATE", record("x.sqs.us-east-1." + suffix, "A", 60, "192.0.2.12"));
        AliasTarget regionalDomain = new AliasTarget();
        regionalDomain.setHostedZoneId("Z1UJRXOUMOOFQ8");
        regionalDomain.setDnsName("api." + suffix + ".regional.local.");
        ResourceRecordSet alias = new ResourceRecordSet();
        alias.setName("api." + suffix);
        alias.setType("A");
        alias.setAliasTarget(regionalDomain);
        change(id, "CREATE", alias);
        createZone("execute-api.us-east-1." + suffix);

        DnsAnswer zone = source.resolveAuthoritative(name, type).orElseThrow();
        assertEquals(zoneCode, zone.responseCode());
        assertEquals(zoneAnswers, zone.records().size());
        byte[] response = query(request);
        assertArrayEquals(withoutZones, response);
        assertPrivateHeader(response, 0, type == 1 ? 1 : 0);
        if (type == 1) {
            DnsTestQuery.assertAddress(response, "127.0.0.1", name);
        }
        for (int field : List.of(2, 4, -1, -2)) {
            assertHeader(query(malformed(DnsTestQuery.query(name, type, 0x1234), field)), 5, false, 0, 0);
        }
    }

    /** In a public zone named like the suffix, TXT, NS and SOA queries keep the zone's authoritative answers. */
    @Test
    void aPublicZoneNamedLikeTheSuffixKeepsItsTextNameServerAndSoaAnswers() throws Exception {
        String suffix = EmbeddedDnsServer.DEFAULT_SUFFIX;
        String id = createZone(suffix);
        change(id, "CREATE", record("txt." + suffix, "TXT", 60, "\"txt\""));

        byte[] textRequest = DnsTestQuery.query("txt." + suffix, 16, 0x1234);
        byte[] text = query(textRequest);
        assertHeader(text, 0, true, 1, 0);
        assertArrayEquals(new DnsRecord.Txt("\"txt\"").data(),
                Arrays.copyOfRange(text, textRequest.length + 12, text.length));
        assertNegative(query(DnsTestQuery.query("foo." + suffix, 16, 0x1234)), suffix, 3, 900);
        assertHeader(query(DnsTestQuery.query(suffix, 2, 0x1234)), 0, true, 4, 0);
        assertHeader(query(DnsTestQuery.query(suffix, 6, 0x1234)), 0, true, 1, 0);
    }

    /**
     * The zones and records AWS was measured with, a public zone named like an endpoint domain, which changed no
     * address answer under it: as the suffix itself, as Floci's S3 and DSQL endpoint domains, and as the measured S3
     * zone under the {@code amazonaws.com} suffix that AWS endpoint spoofing adds.
     */
    @ParameterizedTest
    @MethodSource("endpointDomainZoneCases")
    void aPublicZoneNamedLikeAnEndpointDomainChangesNoAddressAnswer(String zone, String name, int type)
            throws Exception {
        String id = createZone(zone);
        change(id, "CREATE", record(zone, "A", 60, "192.0.2.10"));
        change(id, "CREATE", record(zone, "AAAA", 60, "2001:db8::10"));
        change(id, "CREATE", record(zone, "TXT", 60, "\"floci-measure-20261129\""));
        change(id, "CREATE", record(zone, "MX", 60, "10 mail.example.com"));
        change(id, "CREATE", record("plain." + zone, "A", 60, "192.0.2.11"));

        byte[] textRequest = DnsTestQuery.query(zone, 16, 0x1234);
        byte[] text = query(textRequest);
        assertHeader(text, 0, true, 1, 0);
        assertArrayEquals(new DnsRecord.Txt("\"floci-measure-20261129\"").data(),
                Arrays.copyOfRange(text, textRequest.length + 12, text.length));
        byte[] response = query(DnsTestQuery.query(name, type, 0x1234));
        assertPrivateHeader(response, 0, type == 1 ? 1 : 0);
        if (type == 1) {
            DnsTestQuery.assertAddress(response, "127.0.0.1", name);
        }
    }

    static Stream<Arguments> endpointDomainZoneCases() {
        Map<String, String> serviceNames = Map.of(
                "localhost.floci.io", "o4ee7kqkynhcvilbissg244hny.dsql.us-east-1.localhost.floci.io",
                "s3.localhost.floci.io", "floci-measure-any-bucket.s3.localhost.floci.io",
                "dsql.us-east-1.localhost.floci.io", "o4ee7kqkynhcvilbissg244hny.dsql.us-east-1.localhost.floci.io",
                "s3.eu-west-1.amazonaws.com", "floci-measure-any-bucket.s3.eu-west-1.amazonaws.com");
        return serviceNames.entrySet().stream().sorted(Map.Entry.comparingByKey()).flatMap(zone -> Stream.of(
                        zone.getKey(), "plain." + zone.getKey(), "nothing-here." + zone.getKey(), zone.getValue())
                .flatMap(name -> Stream.of(1, 28).map(type -> Arguments.of(zone.getKey(), name, type))));
    }

    /**
     * With RDS endpoints in their VPC and AWS endpoint spoofing on, an instance's endpoint name answers as RDS serves
     * it, whatever a public zone holds at that name and whichever order the two sources are listed in. A name of the
     * same zone that RDS does not own gets Floci's address, as every other name under the suffix does.
     */
    @Test
    void anRdsEndpointServedInItsVpcAnswersAsRdsServesItWhateverAPublicZoneHoldsAtItsName() throws Exception {
        String zone = uniqueName() + ".us-east-1.rds.amazonaws.com";
        String endpoint = "db1." + zone;
        String neighbour = "db2." + zone;
        String id = createZone(zone);
        change(id, "CREATE", record(endpoint, "A", 60, "192.0.2.10"));
        change(id, "CREATE", record(neighbour, "A", 60, "192.0.2.11"));
        assertEquals(List.of("192.0.2.10"), source.resolveAuthoritative(endpoint, 1).orElseThrow().addresses());
        RdsEndpointAddresses endpointAddresses = mock(RdsEndpointAddresses.class);
        when(endpointAddresses.enabled()).thenReturn(true);
        when(endpointAddresses.names(endpoint)).thenReturn(true);
        when(endpointAddresses.addressOf(endpoint)).thenReturn(Optional.of("10.0.1.20"));
        RdsDnsRecordSource rds = new RdsDnsRecordSource(endpointAddresses);
        List<List<DnsRecordSource>> orders = List.of(List.of(rds, source), List.of(source, rds));

        for (List<DnsRecordSource> sources : orders) {
            byte[] running = queryWithSources(DnsTestQuery.query(endpoint, 1, 0x1234), sources, List.of());
            assertPrivateHeader(running, 0, 1);
            DnsTestQuery.assertAddress(running, "10.0.1.20", endpoint);
            byte[] other = queryWithSources(DnsTestQuery.query(neighbour, 1, 0x1234), sources, List.of());
            assertPrivateHeader(other, 0, 1);
            DnsTestQuery.assertAddress(other, "127.0.0.1", neighbour);
        }
        when(endpointAddresses.addressOf(endpoint)).thenReturn(Optional.empty());
        for (List<DnsRecordSource> sources : orders) {
            assertPrivateHeader(queryWithSources(DnsTestQuery.query(endpoint, 1, 0x1234), sources, List.of()), 0, 0);
        }
    }

    @Test
    void privateZonePrecedenceAndPublicQueryShapeRemainExplicit() throws Exception {
        String name = uniqueName() + ".example";
        String id = createZone(name);
        change(id, "CREATE", record("marker." + name, "TXT", 60, "\"public\""));
        for (int field : List.of(2, 4, -1, -2)) {
            assertHeader(query(malformed(DnsTestQuery.query("marker." + name, 16, 0x1234), field)), 5, false, 0, 0);
        }
        String privateId = route53.createHostedZone(name, UUID.randomUUID().toString(), null,
                new VpcAssociation("vpc-dns-packet", "us-east-1")).zone().getId();
        zoneIds.add(privateId);
        change(privateId, "CREATE", record("address." + name, "A", 60, "192.0.2.9"));
        DnsClientVpcSource.ClientVpc origin = new DnsClientVpcSource.ClientVpc(
                config.defaultAccountId(), "us-east-1", "vpc-dns-packet");
        assertEquals(List.of("192.0.2.9"), source.resolve("address." + name, 1, origin).orElseThrow().addresses());
        assertFalse(source.resolve("marker." + name, 16, origin).orElseThrow().isPublicAuthorityAnswer());
    }

    @Test
    void malformedStoredValuesAndTtlsStayRefused() throws Exception {
        String name = uniqueName() + ".example";
        String id = createZone(name);
        for (String type : List.of("A", "AAAA", "TXT", "NS", "SOA")) {
            String owner = "bad-" + type.toLowerCase() + "." + name;
            change(id, "UPSERT", record(owner, type, 60, (String) null));
            int queryType = switch (type) {
                case "A" -> 1;
                case "AAAA" -> 28;
                case "NS" -> 2;
                case "SOA" -> 6;
                default -> 16;
            };
            assertHeader(query(DnsTestQuery.query(owner, queryType, 0x1234)), 5, false, 0, 0);
        }
        for (long ttl : List.of(-1L, 2147483648L)) {
            change(id, "UPSERT", record("ttl." + name, "TXT", ttl, "\"value\""));
            assertHeader(query(DnsTestQuery.query("ttl." + name, 16, 0x1234)), 5, false, 0, 0);
        }
        change(id, "UPSERT", record(name, "SOA", 60, (String) null));
        assertHeader(query(DnsTestQuery.query("missing." + name, 16, 0x1234)), 5, false, 0, 0);
    }

    @Test
    void txtSegmentsAndTruncationRetainCompleteWireRecords() throws Exception {
        String name = uniqueName() + ".example";
        String id = createZone(name);
        String value = "\"a b\" \"\\\"\\\\\\377\" \"\"";
        change(id, "CREATE", record("text." + name, "TXT", 90, value));
        byte[] request = DnsTestQuery.query("text." + name, 16, 0x1234);
        byte[] response = query(request);
        assertArrayEquals(new byte[]{3, 'a', ' ', 'b', 3, '"', '\\', (byte) 255, 0},
                Arrays.copyOfRange(response, request.length + 12, response.length));
        change(id, "UPSERT", record("text." + name, "TXT", 90,
                "\"" + "x".repeat(255) + "\" \"" + "y".repeat(255) + "\""));
        byte[] truncated = query(request);
        assertTrue(truncated.length <= 512);
        assertTrue((ByteBuffer.wrap(truncated).getShort(2) & 0x0200) != 0);
        assertEquals(0, ByteBuffer.wrap(truncated).getShort(6));
        ByteBuffer edns = ByteBuffer.allocate(request.length + 11).put(request);
        edns.putShort(10, (short) 1).put((byte) 0).putShort((short) 41).putShort((short) 1232)
                .putInt(0).putShort((short) 0);
        assertHeader(query(edns.array()), 0, true, 1, 0);
    }

    private String createZone(String name) {
        String id = route53.createHostedZone(name, UUID.randomUUID().toString(), null, null).zone().getId();
        zoneIds.add(id);
        return id;
    }

    private void change(String id, String action, ResourceRecordSet record) {
        route53.changeResourceRecordSets(id, List.of(Map.of("action", action, "rrs", record)), null);
    }

    private static ResourceRecordSet record(String name, String type, long ttl, String... values) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        record.setTtl(ttl);
        record.setRecords(Arrays.stream(values).map(ResourceRecord::new).toList());
        return record;
    }

    private static String uniqueName() {
        return "dns-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** A shape a public zone refuses: opcode 1, two questions, class CH, or the reserved Z bit. */
    private static byte[] malformed(byte[] request, int field) {
        ByteBuffer packet = ByteBuffer.wrap(request);
        if (field == -2) {
            packet.putShort(2, (short) 0x0140);
        } else if (field == -1) {
            packet.putShort(request.length - 2, (short) 3);
        } else {
            packet.putShort(field, (short) (field == 2 ? 0x0900 : 2));
        }
        return request;
    }


    private static void assertPrivateHeader(byte[] response, int rcode, int answers) {
        ByteBuffer packet = ByteBuffer.wrap(response);
        assertEquals(rcode, packet.getShort(2) & 15);
        assertEquals(answers, packet.getShort(6));
        assertEquals(0, packet.getShort(8));
    }

    private static void assertHeader(byte[] response, int rcode, boolean authoritative, int answers, int authorities) {
        ByteBuffer packet = ByteBuffer.wrap(response);
        assertEquals(rcode, packet.getShort(2) & 15);
        assertEquals(authoritative, (packet.getShort(2) & 0x0400) != 0);
        assertEquals(0, packet.getShort(2) & 0x0080, "public authority does not advertise recursion");
        assertEquals(answers, packet.getShort(6));
        assertEquals(authorities, packet.getShort(8));
    }

    private static void assertNegative(byte[] response, String zone, int rcode, int ttl) {
        assertHeader(response, rcode, true, 0, 1);
        ByteBuffer packet = ByteBuffer.wrap(response);
        packet.position(12);
        EmbeddedDnsServer.readName(packet, response);
        packet.getInt();
        assertEquals(zone, EmbeddedDnsServer.readName(packet, response));
        assertEquals(6, packet.getShort());
        assertEquals(1, packet.getShort());
        assertEquals(ttl, packet.getInt());
        int length = Short.toUnsignedInt(packet.getShort());
        assertEquals(length, packet.remaining());
    }

    private byte[] query(byte[] request) throws Exception {
        return query(request, null);
    }

    private byte[] query(byte[] request, String vpcId) throws Exception {
        List<DnsClientVpcSource> origins = vpcId == null ? List.of()
                : List.of(address -> Optional.of(new DnsClientVpcSource.ClientVpc(
                        config.defaultAccountId(), "us-east-1", vpcId)));
        return queryWithOrigins(request, origins);
    }

    private byte[] queryWithOrigins(byte[] request, List<DnsClientVpcSource> runtimeOrigins) throws Exception {
        return queryWithSources(request, List.of(source), runtimeOrigins);
    }

    private byte[] queryWithSources(byte[] request, List<DnsRecordSource> sources,
                                    List<DnsClientVpcSource> runtimeOrigins) throws Exception {
        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of("amazonaws.com"), sources, List.of(), runtimeOrigins);
        DatagramSocket server = vertx.createDatagramSocket(new DatagramSocketOptions().setIpV6(false));
        DatagramSocket client = vertx.createDatagramSocket(new DatagramSocketOptions().setIpV6(false));
        try {
            server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            server.handler(packet -> dns.handleQuery(vertx, server, packet.data().getBytes(),
                    packet.sender().host(), packet.sender().port(), "127.0.0.1"));
            client.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            CompletableFuture<byte[]> received = new CompletableFuture<>();
            client.handler(packet -> received.complete(packet.data().getBytes()));
            client.send(Buffer.buffer(request), server.localAddress().port(), "127.0.0.1")
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            return received.get(5, TimeUnit.SECONDS);
        } finally {
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }
}
