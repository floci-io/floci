package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.createVolume;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.sorted;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** DescribeVolumes narrows by the documented snapshot-id, size and multi-attach-enabled filters. */
class Ec2DescribeVolumesFilterTest {

    private final Ec2QueryHandler handler = queryHandler(mockModeService());

    @Test
    void theSnapshotIdFilterKeepsOnlyTheVolumesMadeFromThatSnapshot() {
        String source = createVolume(handler, "us-east-1a", "gp3", 3);
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);
        String restored = XmlParser.extractFirst(ok(handler, "CreateVolume", "AvailabilityZone", "us-east-1a",
                "SnapshotId", snapshot), "volumeId", null);

        assertEquals(List.of(restored), describedVolumeIds("snapshot-id", snapshot));
    }

    @Test
    void aVolumeMadeFromNoSnapshotMatchesAWildcardOrAnEmptySnapshotId() {
        // As measured on AWS: * and "" both return a volume made from no snapshot.
        String bare = createVolume(handler, "us-east-1a", "gp3", 3);
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", bare), "snapshotId", null);
        String restored = XmlParser.extractFirst(ok(handler, "CreateVolume", "AvailabilityZone", "us-east-1a",
                "SnapshotId", snapshot), "volumeId", null);

        assertEquals(sorted(bare, restored), describedVolumeIds("snapshot-id", "*"));
        assertEquals(List.of(bare), describedVolumeIds("snapshot-id", ""));
        assertEquals(List.of(restored), describedVolumeIds("snapshot-id", "snap-*"));
    }

    @Test
    void theSizeFilterKeepsOnlyTheVolumesOfThatSize() {
        String small = createVolume(handler, "us-east-1a", "gp3", 3);
        createVolume(handler, "us-east-1a", "gp3", 5);

        assertEquals(List.of(small), describedVolumeIds("size", "3"));
    }

    @Test
    void theMultiAttachEnabledFilterTellsVolumesWithItFromVolumesWithout() {
        String shared = createVolume(handler, "us-east-1a", "io2", 4);
        ok(handler, "ModifyVolume", "VolumeId", shared, "MultiAttachEnabled", "true");
        String plain = createVolume(handler, "us-east-1a", "gp3", 3);

        assertEquals(List.of(shared), describedVolumeIds("multi-attach-enabled", "true"));
        assertEquals(List.of(plain), describedVolumeIds("multi-attach-enabled", "false"));
    }

    private List<String> describedVolumeIds(String filter, String value) {
        return XmlParser.extractAll(ok(handler, "DescribeVolumes", "Filter.1.Name", filter, "Filter.1.Value.1", value),
                "volumeId").stream().sorted().toList();
    }
}
