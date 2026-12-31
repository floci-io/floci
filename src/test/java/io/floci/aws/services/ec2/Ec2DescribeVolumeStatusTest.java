package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertDryRunOperation;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.createVolume;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.sorted;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** DescribeVolumeStatus reports every volume as ok, and narrows by the filters AWS documents for it. */
class Ec2DescribeVolumeStatusTest {

    private final Ec2Service service = mockModeService();
    private final Ec2QueryHandler handler = queryHandler(service);

    @Test
    void unattachedVolumesReportPassingIoWithoutAMeasuredPerformance() {
        String general = createVolume(handler, "us-east-1a", "gp3", 4);
        String provisioned = createVolume(handler, "us-east-1a", "io2", 4);
        for (String id : List.of(general, provisioned)) {
            String response = ok(handler, "DescribeVolumeStatus", "VolumeId.1", id);
            assertEquals(List.of(id), XmlParser.extractAll(response, "volumeId"));
            assertEquals(List.of("us-east-1a"), XmlParser.extractAll(response, "availabilityZone"));
            assertEquals(List.of("io-enabled", "io-performance"), XmlParser.extractAll(response, "name"));
            assertEquals(List.of("ok", "passed", "not-applicable"), XmlParser.extractAll(response, "status"));
        }
    }

    @Test
    void theFiltersNarrowByZoneAndByTheResultOfTheChecks() {
        String first = createVolume(handler, "us-east-1a", "gp3", 4);
        String second = createVolume(handler, "us-east-1b", "io2", 4);

        assertEquals(List.of(second), ids("availability-zone", "us-east-1b"));
        assertEquals(sorted(first, second), ids("volume-status.status", "ok"));
        assertEquals(List.of(), ids("volume-status.status", "impaired"));
        assertEquals(List.of(), ids("volume-status.details-status", "normal"));
        assertEquals(sorted(first, second), ids("volume-status.details-status", "not-applicable"));
        assertEquals(sorted(first, second), ids("volume-status.details-name", "io-performance"));
        assertEquals(sorted(first, second), ids("volume-status.details-name", "io-enabled"));
        assertEquals(List.of(), ids("event.event-type", "potential-data-inconsistency"));
    }

    @Test
    void theInstanceAVolumeIsAttachedToNarrowsAndThePerformanceOfTheAttachmentMatchesNone() {
        Instance running = service.runInstances("us-east-1", "ami-1234567890abcdef0", "t3.micro", 1, 1, null,
                List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        running.setState(InstanceState.running());
        String instance = running.getInstanceId();
        String zone = running.getPlacement().getAvailabilityZone();
        String attached = createVolume(handler, zone, "GP3", 4);
        String free = createVolume(handler, zone, "gp3", 4);
        String gp2 = createVolume(handler, zone, "gp2", 4);
        ok(handler, "AttachVolume", "VolumeId", gp2, "InstanceId", instance, "Device", "/dev/sdg");
        ok(handler, "AttachVolume", "VolumeId", attached, "InstanceId", instance, "Device", "/dev/sdf");

        String response = ok(handler, "DescribeVolumeStatus", "VolumeId.1", attached);
        assertEquals(List.of("io-enabled", "io-performance"), XmlParser.extractAll(response, "name"));
        assertEquals(List.of("ok", "passed", "normal"), XmlParser.extractAll(response, "status"));
        assertEquals(List.of("ok", "passed", "not-applicable"), XmlParser.extractAll(
                ok(handler, "DescribeVolumeStatus", "VolumeId.1", gp2), "status"));
        assertTrue(ids("volume-status.details-status", "normal").contains(attached));
        List<String> narrowed = ids("attachment-status.instance-id", instance);
        assertTrue(narrowed.contains(attached), narrowed::toString);
        assertFalse(narrowed.contains(free), narrowed::toString);
        assertEquals(List.of(), ids("attachment-status.instance-id", "i-0123456789abcdef0"));
        assertEquals(List.of(), ids("attachment-status.io-performance", "normal"));
    }

    @Test
    void anUnknownFilterOrVolumeIsRefused() {
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class, () ->
                service.describeVolumeStatus("us-east-1", List.of(),
                        List.of(Map.entry("volume-type", List.of("gp3"))), null, null)).getErrorCode());
        assertEquals("InvalidVolume.NotFound", assertThrows(AwsException.class, () ->
                service.describeVolumeStatus("us-east-1", List.of("vol-0123456789abcdef0"), List.of(), null, null))
                .getErrorCode());
    }

    @Test
    void aLongListComesInPages() {
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            all.add(createVolume(handler, "us-east-1a", "gp3", 4));
        }
        String page = ok(handler, "DescribeVolumeStatus", "MaxResults", "5");
        List<String> listed = new ArrayList<>(XmlParser.extractAll(page, "volumeId"));
        assertEquals(5, listed.size());
        listed.addAll(XmlParser.extractAll(ok(handler, "DescribeVolumeStatus", "MaxResults", "5",
                "NextToken", XmlParser.extractFirst(page, "nextToken", null)), "volumeId"));
        assertEquals(all.stream().sorted().toList(), listed);
    }

    @Test
    void anExplicitPageSizeIsCappedAndOmittingItReturnsAllVolumes() {
        for (int i = 0; i < 1001; i++) {
            service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 0, null, null, List.of());
        }
        String page = ok(handler, "DescribeVolumeStatus", "MaxResults", "1001");
        assertEquals(1000, XmlParser.extractAll(page, "volumeId").size());
        String token = XmlParser.extractFirst(page, "nextToken", null);
        String remaining = ok(handler, "DescribeVolumeStatus", "NextToken", token);
        assertEquals(1, XmlParser.extractAll(remaining, "volumeId").size());
        assertEquals(1001, XmlParser.extractAll(ok(handler, "DescribeVolumeStatus"), "volumeId").size());
    }

    @Test
    void explicitSizeBelowFiveAndSizeCombinedWithIdsAreRefused() {
        assertQueryError("InvalidMaxResults", "MaxResults", "4");
        String id = createVolume(handler, "us-east-1a", "gp3", 4);
        assertQueryError("InvalidParameterCombination", "VolumeId.1", id, "MaxResults", "5");
    }

    @Test
    void dryRunParsesThePageSizeBeforeAnswering() {
        assertQueryError("InvalidParameterValue", "DryRun", "true", "MaxResults", "bad");
        assertDryRunOperation(send(handler, "DescribeVolumeStatus", "DryRun", "true", "MaxResults", "4"));
    }

    private void assertQueryError(String code, String... params) {
        Response response = send(handler, "DescribeVolumeStatus", params);
        assertEquals(400, response.getStatus());
        assertEquals(code, XmlParser.extractFirst(String.valueOf(response.getEntity()), "Code", null));
    }

    private List<String> ids(String filter, String value) {
        return XmlParser.extractAll(ok(handler, "DescribeVolumeStatus", "Filter.1.Name", filter,
                "Filter.1.Value.1", value), "volumeId").stream().sorted().toList();
    }
}
