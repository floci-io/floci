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
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.VolumeType;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * An instance's {@code block-device-mapping/} metadata, as measured on AWS (AL2023, 12-2026): {@code ami} is the root
 * device without {@code /dev/}, {@code root} its full name, and {@code ebs1} and on the devices of the other EBS
 * volumes attached when the instance launched or last started, as named then, without {@code /dev/}. A volume
 * attached or detached later changes the list only once the instance starts again.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-instance-metadata.html">Instance metadata categories</a>
 */
@QuarkusTest
class Ec2BlockDeviceMetadataIntegrationTest {
    private static final String ACCOUNT = "246813579013";
    private static final Region REGION = Region.EU_WEST_1;
    private static final String PREFIX = "/latest/meta-data/block-device-mapping";

    @TestHTTPResource("/")
    URI endpoint;
    @Inject
    Ec2Service service;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void theMappingListsTheVolumesOfTheLastStartAndALaterOneAfterTheNextStart() throws Exception {
        Ec2Client client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, endpoint);
        cleanup.register(client::close);
        String id = client.runInstances(r -> r.imageId("ami-test").instanceType("t3.micro").minCount(1).maxCount(1)
                .blockDeviceMappings(b -> b.deviceName("/dev/sdf").ebs(e -> e.volumeSize(1).volumeType(VolumeType.GP3)
                        .deleteOnTermination(true)))).instances().getFirst().instanceId();
        cleanup.register(() -> client.terminateInstances(r -> r.instanceIds(id)));

        assertMapping(id, "ami\nebs1\nroot", "xvda", "sdf", "/dev/xvda");

        String zone = client.describeInstances(r -> r.instanceIds(id)).reservations().getFirst().instances()
                .getFirst().placement().availabilityZone();
        String late = client.createVolume(r -> r.availabilityZone(zone).size(1).volumeType(VolumeType.GP3))
                .volumeId();
        cleanup.register(() -> client.deleteVolume(r -> r.volumeId(late)));
        client.attachVolume(r -> r.volumeId(late).instanceId(id).device("/dev/sdg"));
        cleanup.register(() -> client.detachVolume(r -> r.volumeId(late).force(true)));

        // Attached after the launch: not in the metadata until the instance starts again.
        assertMapping(id, "ami\nebs1\nroot", "xvda", "sdf", "/dev/xvda");

        client.stopInstances(r -> r.instanceIds(id));
        client.waiter().waitUntilInstanceStopped(r -> r.instanceIds(id));
        client.startInstances(r -> r.instanceIds(id));
        assertEquals(InstanceStateName.RUNNING, client.waiter().waitUntilInstanceRunning(r -> r.instanceIds(id))
                .matched().response().orElseThrow().reservations().getFirst().instances().getFirst().state().name());

        assertMapping(id, "ami\nebs1\nebs2\nroot", "xvda", "sdf", "/dev/xvda");
        assertEbs2(id, "sdg");

        // Detached while running: the list stays the one of the last start, entries not renumbered.
        String first = client.describeVolumes(r -> r.filters(f -> f.name("attachment.device").values("/dev/sdf"),
                f -> f.name("attachment.instance-id").values(id))).volumes().getFirst().volumeId();
        client.detachVolume(r -> r.volumeId(first));
        // Detached, it no longer goes with the instance at termination.
        cleanup.register(() -> client.deleteVolume(r -> r.volumeId(first)));
        assertMapping(id, "ami\nebs1\nebs2\nroot", "xvda", "sdf", "/dev/xvda");
        assertEbs2(id, "sdg");
    }

    private void assertEbs2(String id, String device) throws Exception {
        try (Ec2MetadataTestFixture fixture = fixture(id)) {
            String token = fixture.putToken("60").body();
            assertEquals(device, fixture.get(PREFIX + "/ebs2", token).body());
        }
    }

    /** The listing, with and without its slash, then {@code ami}, {@code ebs1} and {@code root}; ebs9 is unknown. */
    private void assertMapping(String id, String listing, String ami, String ebs1, String root) throws Exception {
        try (Ec2MetadataTestFixture fixture = fixture(id)) {
            String token = fixture.putToken("60").body();
            assertEquals(listing, fixture.get(PREFIX + "/", token).body());
            assertEquals(listing, fixture.get(PREFIX, token).body());
            assertEquals(ami, fixture.get(PREFIX + "/ami", token).body());
            assertEquals(ebs1, fixture.get(PREFIX + "/ebs1", token).body());
            assertEquals(root, fixture.get(PREFIX + "/root", token).body());
            assertEquals(404, fixture.get(PREFIX + "/ebs9", token).statusCode());
        }
    }

    private Ec2MetadataTestFixture fixture(String id) throws Exception {
        Instance instance = service.findInstanceForAccount(ACCOUNT, REGION.id(), id).orElseThrow();
        Ec2MetadataTestFixture fixture = new Ec2MetadataTestFixture().withEc2(service);
        fixture.start(null, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), instance);
        return fixture;
    }
}
