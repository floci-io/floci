package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.VolumeStatusDetails;
import software.amazon.awssdk.services.ec2.model.VolumeStatusItem;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2DescribeVolumeStatusIntegrationTest {

    @Test
    void sdkReadsTheStatusAndOnlyTheOwningAccountListsTheVolume() {
        try (Ec2Client owner = AwsTestClients.create(Ec2Client.builder(), "111111111111", Region.US_EAST_1);
             Ec2Client other = AwsTestClients.create(Ec2Client.builder(), "222222222222", Region.US_EAST_1)) {
            String id = owner.createVolume(r -> r.availabilityZone("us-east-1a").size(4)).volumeId();
            try {
                List<VolumeStatusItem> states = owner.describeVolumeStatus(r -> r.volumeIds(id)).volumeStatuses();
                assertEquals(1, states.size());
                VolumeStatusItem item = states.getFirst();
                assertEquals(id, item.volumeId());
                assertEquals("us-east-1a", item.availabilityZone());
                assertEquals("ok", item.volumeStatus().statusAsString());
                List<VolumeStatusDetails> details = item.volumeStatus().details();
                assertEquals(2, details.size());
                assertEquals("io-enabled", details.getFirst().nameAsString());
                assertEquals("passed", details.getFirst().status());
                assertEquals("io-performance", details.getLast().nameAsString());
                assertEquals("not-applicable", details.getLast().status());
                assertTrue(other.describeVolumeStatus().volumeStatuses().stream()
                        .noneMatch(volume -> id.equals(volume.volumeId())));
            } finally {
                owner.deleteVolume(r -> r.volumeId(id));
            }
        }
    }
}
