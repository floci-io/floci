package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.NetworkInterface;
import software.amazon.awssdk.services.ec2.model.PrivateIpAddressSpecification;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

@QuarkusTest
class Ec2NetworkMetadataIntegrationTest {
    private static final String ACCOUNT = "246813579012";
    private static final Region REGION = Region.EU_WEST_1;
    private static final String PREFIX = "/latest/meta-data/network/interfaces/macs";
    @TestHTTPResource("/")
    URI endpoint;
    @Inject
    Ec2Service service;

    @Inject
    EmulatorConfig config;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void legacyInstanceWithoutOwnerUsesTheDefaultAccount() throws Exception {
        String account = config.defaultAccountId();
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), account, REGION, endpoint);
        cleanup.register(client::close);
        String vpc = client.createVpc(r -> r.cidrBlock("10.96.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(r -> r.vpcId(vpc)));
        String subnet = client.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.96.1.0/24")
                .availabilityZone("eu-west-1a")).subnet().subnetId();
        cleanup.register(() -> client.deleteSubnet(r -> r.subnetId(subnet)));
        String id = client.runInstances(r -> r.imageId("ami-test").instanceType("t3.micro")
                .minCount(1).maxCount(1).subnetId(subnet)).instances().getFirst().instanceId();
        cleanup.register(() -> client.terminateInstances(r -> r.instanceIds(id)));
        Instance instance = service.findInstanceForAccount(account, REGION.id(), id).orElseThrow();
        cleanup.register(() -> instance.setOwnerId(account));
        instance.setOwnerId(null);
        String mac = instance.getNetworkInterfaces().getFirst().getMacAddress();
        try (Ec2MetadataTestFixture fixture = new Ec2MetadataTestFixture().withEc2(service)) {
            fixture.start(null, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), instance);
            String token = fixture.putToken("60").body();
            assertEquals(200, fixture.get(PREFIX, token).statusCode());
            assertEquals(mac + "/", fixture.get(PREFIX, token).body());
            String path = PREFIX + "/" + mac;
            assertEquals(instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId(),
                    fixture.get(path + "/interface-id", token).body());
            assertEquals(account, fixture.get(path + "/owner-id", token).body());
            assertEquals("10.96.1.0/24", fixture.get(path + "/subnet-ipv4-cidr-block", token).body());
            assertEquals("10.96.0.0/16", fixture.get(path + "/vpc-ipv4-cidr-block", token).body());
        }
    }

    @Test
    void sdkAttachmentsDriveTokenProtectedMetadataAndDetachRemovesIt() throws Exception {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, endpoint)) {
            String vpc = client.createVpc(r -> r.cidrBlock("10.94.0.0/16")
                    .amazonProvidedIpv6CidrBlock(true)).vpc().vpcId();
            String vpcIpv6 = client.describeVpcs(r -> r.vpcIds(vpc)).vpcs().getFirst()
                    .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
            String subnetIpv6 = vpcIpv6.substring(0, vpcIpv6.indexOf('/')) + "/64";
            String subnet = null;
            String eni = null;
            String attachment = null;
            List<String> instances = new ArrayList<>();
            try {
                subnet = client.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.94.1.0/24")
                        .availabilityZone("eu-west-1a").ipv6CidrBlock(subnetIpv6)).subnet().subnetId();
                String subnetId = subnet;
                client.associateVpcCidrBlock(r -> r.vpcId(vpc).cidrBlock("10.95.0.0/16"));
                String id = client.runInstances(r -> r.imageId("ami-test").instanceType("t3.micro")
                        .minCount(1).maxCount(1).subnetId(subnetId).metadataOptions(o -> o.httpTokens("required")))
                        .instances().getFirst().instanceId();
                instances.add(id);
                assertEquals("running", client.describeInstances(r -> r.instanceIds(id))
                        .reservations().getFirst().instances().getFirst().state().nameAsString());
                Instance instance = service.findInstanceForAccount(ACCOUNT, REGION.id(), id).orElseThrow();
                String primaryMac = instance.getNetworkInterfaces().getFirst().getMacAddress();
                NetworkInterface secondary = client.createNetworkInterface(r -> r.subnetId(subnetId)
                        .ipv6AddressCount(1).privateIpAddress("10.94.1.20").privateIpAddresses(PrivateIpAddressSpecification.builder()
                                .privateIpAddress("10.94.1.21").primary(false).build())).networkInterface();
                eni = secondary.networkInterfaceId();
                String eniId = eni;
                attachment = client.attachNetworkInterface(r -> r.instanceId(id).networkInterfaceId(eniId).deviceIndex(1))
                        .attachmentId();
                String secondaryMac = secondary.macAddress();
                Instance registered = Ec2MetadataTestFixture.instance(id);
                registered.setOwnerId(ACCOUNT);
                registered.setRegion(REGION.id());
                registered.setMetadataOptions(instance.getMetadataOptions());
                registered.setNetworkInterfaces(new ArrayList<>(instance.getNetworkInterfaces()));
                try (Ec2MetadataTestFixture fixture = new Ec2MetadataTestFixture().withEc2(service)) {
                    fixture.start(null, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), registered);
                    assertEquals(200, fixture.putToken("60").statusCode());
                    String token = fixture.putToken("60").body();
                    assertEquals(primaryMac, fixture.get("/latest/meta-data/mac", token).body());
                    assertEquals(401, fixture.get(PREFIX, null).statusCode());
                    assertEquals(401, fixture.get(PREFIX + "/", "invalid").statusCode());
                    String listing = fixture.get(PREFIX, token).body();
                    assertEquals(200, fixture.get(PREFIX, token).statusCode());
                    assertTrue(primaryMac.matches("([0-9a-f]{2}:){5}[0-9a-f]{2}"));
                    assertTrue(listing.contains(primaryMac + "/"));
                    assertTrue(listing.contains(secondaryMac + "/"));
                    assertEquals(listing, fixture.get(PREFIX + "/", token).body());
                    String path = PREFIX + "/" + secondaryMac;
                    assertTrue(fixture.get(path, token).body().contains("local-ipv4s"));
                    assertEquals(fixture.get(path, token).body(), fixture.get(path + "/", token).body());
                    for (Map.Entry<String, String> field : Map.of(
                            "interface-id", eniId, "device-number", "1", "network-card", "0",
                            "owner-id", ACCOUNT, "subnet-id", subnetId, "vpc-id", vpc,
                            "local-ipv4s", "10.94.1.20\n10.94.1.21", "subnet-ipv4-cidr-block", "10.94.1.0/24",
                            "vpc-ipv4-cidr-blocks", "10.94.0.0/16\n10.95.0.0/16").entrySet()) {
                        assertEquals(field.getValue(), fixture.get(path + "/" + field.getKey(), token).body(), field.getKey());
                    }
                    assertEquals(secondary.groups().getFirst().groupId(),
                            fixture.get(path + "/security-group-ids", token).body());
                    assertEquals(secondary.groups().getFirst().groupName(),
                            fixture.get(path + "/security-groups", token).body());
                    assertEquals(secondary.privateDnsName(), fixture.get(path + "/local-hostname", token).body());
                    assertEquals(secondaryMac, fixture.get(path + "/mac", token).body());
                    assertEquals(eniId, fixture.get(PREFIX + "/" + secondaryMac.toUpperCase(Locale.ROOT)
                            + "/interface-id", token).body());
                    assertEquals("10.94.0.0/16", fixture.get(path + "/vpc-ipv4-cidr-block", token).body());
                    assertEquals(secondary.ipv6Addresses().getFirst().ipv6Address(),
                            fixture.get(path + "/ipv6s", token).body());
                    assertEquals(subnetIpv6, fixture.get(path + "/subnet-ipv6-cidr-blocks", token).body());
                    assertEquals(vpcIpv6, fixture.get(path + "/vpc-ipv6-cidr-blocks", token).body());
                    assertEquals(secondary.ipv6Addresses().getFirst().ipv6Address(),
                            fixture.get(PREFIX + "/" + secondaryMac.toUpperCase(Locale.ROOT) + "/ipv6s", token).body());
                    assertTrue(fixture.get(path, token).body().contains("ipv6s"));
                    String primaryPath = PREFIX + "/" + primaryMac;
                    assertEquals(instance.getPrivateIpAddress(), fixture.get(primaryPath + "/local-ipv4s", token).body());
                    assertEquals("0", fixture.get(primaryPath + "/device-number", token).body());
                    assertEquals(404, fixture.get(primaryPath + "/ipv6s", token).statusCode());
                    assertFalse(fixture.get(primaryPath, token).body().contains("ipv6s"));
                    for (String absent : List.of("ipv4-prefix", "public-ipv4s", "missing", "mac/extra")) {
                        assertEquals(404, fixture.get(path + "/" + absent, token).statusCode(), absent);
                    }
                    for (String field : List.of("interface-id", "ipv6s", "subnet-ipv6-cidr-blocks", "vpc-ipv6-cidr-blocks")) {
                        assertEquals(404, fixture.get(PREFIX + "/00:00:00:00:00:00/" + field, token).statusCode(), field);
                    }
                    String otherId = client.runInstances(r -> r.imageId("ami-test").instanceType("t3.micro")
                            .minCount(1).maxCount(1).subnetId(subnetId)).instances().getFirst().instanceId();
                    instances.add(otherId);
                    Instance other = service.findInstanceForAccount(ACCOUNT, REGION.id(), otherId).orElseThrow();
                    fixture.server().registerContainer(Ec2MetadataTestFixture.CALLER_IP, otherId, other);
                    String otherToken = fixture.putToken("60").body();
                    List<String> addressFields = List.of("local-ipv4s", "ipv6s", "subnet-ipv6-cidr-blocks", "vpc-ipv6-cidr-blocks");
                    for (String field : addressFields) {
                        assertEquals(401, fixture.get(path + "/" + field, token).statusCode(), field);
                        assertEquals(404, fixture.get(path + "/" + field, otherToken).statusCode(), field);
                    }
                    fixture.server().registerContainer(Ec2MetadataTestFixture.CALLER_IP, id, registered);
                    String attachmentId = attachment;
                    client.detachNetworkInterface(r -> r.attachmentId(attachmentId));
                    attachment = null;
                    // The token still references the pre-detach interface list; every field must use live EC2 state.
                    assertTrue(registered.getNetworkInterfaces().stream()
                            .anyMatch(network -> secondaryMac.equals(network.getMacAddress())));
                    for (String field : addressFields) {
                        assertEquals(404, fixture.get(path + "/" + field, token).statusCode(), field);
                    }
                    assertFalse(fixture.get(PREFIX, token).body().contains(secondaryMac));
                    Instance wrongScope = Ec2MetadataTestFixture.instance(id);
                    wrongScope.setOwnerId("135792468013");
                    wrongScope.setRegion(REGION.id());
                    wrongScope.setNetworkInterfaces(registered.getNetworkInterfaces());
                    assertTrue(service.networkMetadata(wrongScope).isEmpty());
                    assertScopedMetadataAbsent(fixture, wrongScope, path, addressFields);
                    wrongScope.setOwnerId(ACCOUNT);
                    wrongScope.setRegion("us-east-1");
                    assertTrue(service.networkMetadata(wrongScope).isEmpty());
                    assertScopedMetadataAbsent(fixture, wrongScope, path, addressFields);
                }
            } finally {
                if (attachment != null) {
                    String attachmentId = attachment;
                    client.detachNetworkInterface(r -> r.attachmentId(attachmentId));
                }
                if (eni != null) {
                    String eniId = eni;
                    client.deleteNetworkInterface(r -> r.networkInterfaceId(eniId));
                }
                if (!instances.isEmpty()) {
                    client.terminateInstances(r -> r.instanceIds(instances));
                }
                if (subnet != null) {
                    String subnetId = subnet;
                    client.deleteSubnet(r -> r.subnetId(subnetId));
                }
                client.deleteVpc(r -> r.vpcId(vpc));
            }
        }
    }

    private static void assertScopedMetadataAbsent(Ec2MetadataTestFixture fixture, Instance instance,
                                                   String path, List<String> fields) throws Exception {
        fixture.server().registerContainer(Ec2MetadataTestFixture.CALLER_IP, instance.getInstanceId(), instance);
        String token = fixture.putToken("60").body();
        assertEquals(404, fixture.get(PREFIX, token).statusCode());
        assertEquals(404, fixture.get(PREFIX + "/", token).statusCode());
        assertEquals(404, fixture.get(path, token).statusCode());
        for (String field : fields) {
            assertEquals(404, fixture.get(path + "/" + field, token).statusCode(), field);
        }
    }
}
