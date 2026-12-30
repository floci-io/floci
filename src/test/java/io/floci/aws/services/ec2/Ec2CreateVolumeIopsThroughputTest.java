package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlParser;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertDryRunOperation;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.describedVolumeIds;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.volumeId;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CreateVolume's {@code Iops} and {@code Throughput} checks, through the Query handler to a real service. Every error,
 * message and the order they come in was measured by dry run on AWS (us-east-1 and eu-central-1, 2026-12-23).
 */
class Ec2CreateVolumeIopsThroughputTest {

    private final Ec2Service service = mockModeService();
    private final Ec2QueryHandler handler = queryHandler(service);

    /**
     * Each refusal, as a dry run: Iops for a type without it or missing for io1, io2 and io2a; the IOPS range and the
     * IOPS per GiB; Throughput for a type other than gp3 and gp3a, over 2000 MiB/s, or over a quarter of a MiB/s per
     * IOPS (counting at least 3000); negative values; and the order between them and the size checks.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // Iops missing, or for a type that takes none (messages name the type in lower case; gp2 when unnamed).
            "io1  | 10   |       |      | InvalidParameterCombination | The parameter iops must be specified for io1 volumes.",
            "io2  | 10   |       |      | InvalidParameterCombination | The parameter iops must be specified for io2 volumes.",
            "io2a | 10   |       |      | InvalidParameterCombination | The parameter iops must be specified for io2a volumes.",
            "IO1  | 10   |       |      | InvalidParameterCombination | The parameter iops must be specified for io1 volumes.",
            "gp2  | 10   | 3000  |      | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes.",
            "st1  | 125  | 3000  |      | InvalidParameterCombination | The parameter iops is not supported for st1 volumes.",
            "sc1  | 125  | 3000  |      | InvalidParameterCombination | The parameter iops is not supported for sc1 volumes.",
            "standard | 10 | 3000 |     | InvalidParameterCombination | The parameter iops is not supported for standard volumes.",
            "     | 10   | 3000  |      | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes.",
            "gp2  | 10   | 0     |      | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes.",
            // The IOPS range.
            "io1  | 1280 | 99    |      | InvalidParameterValue | Volume iops of 99 is too low; minimum is 100.",
            "io1  | 1280 | 0     |      | InvalidParameterValue | Volume iops of 0 is too low; minimum is 100.",
            "io1  | 1280 | 64001 |      | InvalidParameterValue | Volume iops of 64001 is too high; maximum is 64000.",
            "io2  | 1000 | 99    |      | InvalidParameterValue | Volume iops of 99 is too low; minimum is 100.",
            "io2  | 1000 | 256001 |     | InvalidParameterValue | Volume iops of 256001 is too high; maximum is 256000.",
            "io2a | 1000 | 256001 |     | InvalidParameterValue | Volume iops of 256001 is too high; maximum is 256000.",
            "gp3  | 10   | 0     |      | InvalidParameterValue | Volume iops of 0 is too low; minimum is 100.",
            "gp3  | 1000 | 80001 |      | InvalidParameterValue | Volume iops of 80001 is too high; maximum is 80000.",
            "gp3a | 1000 | 80001 |      | InvalidParameterValue | Volume iops of 80001 is too high; maximum is 80000.",
            // IOPS per GiB.
            "io1  | 10   | 501   |      | InvalidParameterValue | Iops to volume size ratio of 50.100000 is too high; maximum is 50",
            "io2  | 10   | 10001 |      | InvalidParameterValue | Iops to volume size ratio of 1000.100000 is too high; maximum is 1000",
            "io2  | 4    | 4001  |      | InvalidParameterValue | Iops to volume size ratio of 1000.250000 is too high; maximum is 1000",
            "gp3  | 10   | 5001  |      | InvalidParameterValue | Iops to volume size ratio of 500.100000 is too high; maximum is 500",
            "gp3  | 1    | 501   |      | InvalidParameterValue | Iops to volume size ratio of 501.000000 is too high; maximum is 500",
            "gp3  | 1    | 2999  |      | InvalidParameterValue | Iops to volume size ratio of 2999.000000 is too high; maximum is 500",
            "gp3  | 1    | 3001  |      | InvalidParameterValue | Iops to volume size ratio of 3001.000000 is too high; maximum is 500",
            "gp3  | 6    | 3001  |      | InvalidParameterValue | Iops to volume size ratio of 500.166667 is too high; maximum is 500",
            "gp3a | 1    | 999   |      | InvalidParameterValue | Iops to volume size ratio of 999.000000 is too high; maximum is 500",
            "gp3a | 1    | 3001  |      | InvalidParameterValue | Iops to volume size ratio of 3001.000000 is too high; maximum is 500",
            "gp3a | 10   | 5001  |      | InvalidParameterValue | Iops to volume size ratio of 500.100000 is too high; maximum is 500",
            // Throughput.
            "gp2  | 10   |       | 125  | InvalidParameterCombination | The throughput parameter is not supported for gp2 volumes.",
            "     | 10   |       | 125  | InvalidParameterCombination | The throughput parameter is not supported for gp2 volumes.",
            "io1  | 10   | 100   | 125  | InvalidParameterCombination | The throughput parameter is not supported for io1 volumes.",
            "gp3  | 1000 |       | 2001 | InvalidParameterValue | Volume throughput of 2001 is too high; maximum is 2000.",
            "gp3a | 1000 |       | 2001 | InvalidParameterValue | Volume throughput of 2001 is too high; maximum is 2000.",
            "gp3  | 1000 |       | 2000 | InvalidParameterValue | Throughput (MiBps) to iops ratio of 0.666667 is too high; maximum is 0.250000 MiBps per iops",
            "gp3  | 10   | 3000  | 751  | InvalidParameterValue | Throughput (MiBps) to iops ratio of 0.250333 is too high; maximum is 0.250000 MiBps per iops",
            "gp3  | 100  | 400   | 751  | InvalidParameterValue | Throughput (MiBps) to iops ratio of 0.250333 is too high; maximum is 0.250000 MiBps per iops",
            "gp3  | 100  | 4000  | 1001 | InvalidParameterValue | Throughput (MiBps) to iops ratio of 0.250250 is too high; maximum is 0.250000 MiBps per iops",
            "gp3a | 10   | 3000  | 751  | InvalidParameterValue | Throughput (MiBps) to iops ratio of 0.250333 is too high; maximum is 0.250000 MiBps per iops",
            // Negative values, before an unknown type and a missing size.
            "io1  | 1280 | -1    |      | InvalidParameterValue | Value (-1) for parameter iops is invalid. Value must be a positive integer.",
            "gp9  | 10   | -1    |      | InvalidParameterValue | Value (-1) for parameter iops is invalid. Value must be a positive integer.",
            "io1  |      | -1    |      | InvalidParameterValue | Value (-1) for parameter iops is invalid. Value must be a positive integer.",
            "gp2  | 10   | -1    |      | InvalidParameterValue | Value (-1) for parameter iops is invalid. Value must be a positive integer.",
            "gp3  | 10   | -1    | -1   | InvalidParameterValue | Value (-1) for parameter iops is invalid. Value must be a positive integer.",
            "gp3  | 10   |       | -1   | InvalidParameterValue | Value (-1) for parameter throughput is invalid. Value must be a positive integer.",
            "io1  | -1   | -1    |      | InvalidParameterValue | Value (-1) for parameter size is invalid. Value must be a positive integer.",
            // Order: an unknown type and a missing size first; the Iops combination before the size range, which
            // comes before the IOPS range and ratio, which come before every Throughput check.
            "gp9  | 10   | 50    |      | UnknownVolumeType | Unsupported volume type 'gp9' for volume creation.",
            "io1  |      |       |      | MissingParameter | The request must contain the parameter size/snapshot",
            "io1  | 3    |       |      | InvalidParameterCombination | The parameter iops must be specified for io1 volumes.",
            "gp2  | 0    | 50    |      | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes.",
            "st1  | 10   | 100   |      | InvalidParameterCombination | The parameter iops is not supported for st1 volumes.",
            "gp2  | 10   | 3000  | 125  | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes.",
            "io1  | 3    | 50    |      | InvalidParameterValue | The volume size is invalid for io1 volumes: 3 GiB. io1 volumes must be at least 4 GiB in size. Please specify a volume size above the minimum limit.",
            "io1  | 3    | 99999 |      | InvalidParameterValue | The volume size is invalid for io1 volumes: 3 GiB. io1 volumes must be at least 4 GiB in size. Please specify a volume size above the minimum limit.",
            "io1  | 3    | 100   | 125  | InvalidParameterValue | The volume size is invalid for io1 volumes: 3 GiB. io1 volumes must be at least 4 GiB in size. Please specify a volume size above the minimum limit.",
            "st1  | 10   |       | 125  | InvalidParameterValue | The volume size is invalid for st1 volumes: 10 GiB. st1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "gp2  | 20000 |      | 125  | InvalidParameterValue | Volume of 20000GiB is too large for volume type gp2; maximum is 16384GiB",
            "gp3  | 70000 | 3000 |      | InvalidParameterValue | Volume of 70000GiB is too large for volume type gp3; maximum is 65536GiB",
            "io1  | 10   | 99999 | 125  | InvalidParameterValue | Volume iops of 99999 is too high; maximum is 64000.",
            "io1  | 10   | 50    | 125  | InvalidParameterValue | Volume iops of 50 is too low; minimum is 100.",
            "io1  | 10   | 501   | 125  | InvalidParameterValue | Iops to volume size ratio of 50.100000 is too high; maximum is 50",
            "gp3  | 3    | 99999 |      | InvalidParameterValue | Volume iops of 99999 is too high; maximum is 80000.",
            "gp3  | 1000 | 80001 | 2001 | InvalidParameterValue | Volume iops of 80001 is too high; maximum is 80000.",
            "gp3  | 10   | 5001  | 2001 | InvalidParameterValue | Iops to volume size ratio of 500.100000 is too high; maximum is 500"})
    void aVolumeWhoseIopsOrThroughputDoNotSuitItIsRefused(String volumeType, String size, String iops,
                                                          String throughput, String code, String message) {
        assertError(send(handler, "CreateVolume", params(volumeType, size, iops, throughput, "true")), code, message);
    }

    /** The real call refuses as the dry run does, and makes no volume. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "io1 | 10   |      |     | InvalidParameterCombination | The parameter iops must be specified for io1 volumes.",
            "gp2 | 10   | 3000 |     | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes.",
            "io1 | 10   | 501  |     | InvalidParameterValue | Iops to volume size ratio of 50.100000 is too high; maximum is 50",
            "gp3 | 10   | 3000 | 751 | InvalidParameterValue | Throughput (MiBps) to iops ratio of 0.250333 is too high; maximum is 0.250000 MiBps per iops"})
    void theRealCallRefusesAsTheDryRunDoes(String volumeType, String size, String iops, String throughput, String code,
                                           String message) {
        assertError(send(handler, "CreateVolume", params(volumeType, size, iops, throughput, "false")), code, message);
        assertEquals(List.of(), describedVolumeIds(handler));
    }

    /**
     * What AWS's dry run accepts: each range's ends, the most IOPS per GiB, a gp3 volume under its 3000 baseline IOPS,
     * the per-GiB limit waived for gp3 at exactly 3000 IOPS and for gp3a from 1000 to 3000, and throughput up to a
     * quarter of a MiB/s per IOPS, counting at least 3000.
     */
    @ParameterizedTest
    @CsvSource({"io1, 1280, 100, ", "io1, 1280, 64000, ", "io1, 10, 500, ", "io2, 1000, 100, ", "io2, 1000, 256000, ",
            "io2, 10, 10000, ", "io2a, 10, 10000, ", "gp3, 10, 5000, ", "gp3, 1000, 2999, ", "gp3, 10, 100, ",
            "gp3, 1000, 80000, ", "gp3a, 10, 3000, ", "gp3, 10, , ", "gp3, 1000, , 125", "gp3, 10, 3000, 750",
            "gp3, 100, 400, 750", "gp3, 100, 4000, 1000", "gp3, 10, , 0", "gp3a, 10, 3000, 750", "IO1, 10, 500, ", "gp3, 1, 3000, ", "gp3, 2, 3000, ",
            "gp3, 7, 3500, ", "gp3a, 1, 1000, ", "gp3a, 1, 2999, ", "gp3a, 1, 3000, "})
    void aVolumeWhoseIopsAndThroughputSuitItIsAccepted(String volumeType, String size, String iops, String throughput) {
        Response answer = send(handler, "CreateVolume", params(volumeType, size, iops, throughput, "true"));

        assertDryRunOperation(answer);
    }

    /**
     * The EBS CSI driver's IOPS limit probe, a 4 GiB dry run asking the most IOPS an int holds, gets AWS's answer, from
     * which the driver reads the type's maximum IOPS (its "maximum is (\d+)" pattern), or that the type takes none
     * (each measured with the driver's request).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "io1  | InvalidParameterValue | Volume iops of 2147483647 is too high; maximum is 64000.",
            "io2  | InvalidParameterValue | Volume iops of 2147483647 is too high; maximum is 256000.",
            "io2a | InvalidParameterValue | Volume iops of 2147483647 is too high; maximum is 256000.",
            "gp3  | InvalidParameterValue | Volume iops of 2147483647 is too high; maximum is 80000.",
            "gp3a | InvalidParameterValue | Volume iops of 2147483647 is too high; maximum is 80000.",
            "gp2  | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes.",
            "st1  | InvalidParameterCombination | The parameter iops is not supported for st1 volumes."})
    void theEbsCsiDriversIopsLimitProbeGetsTheTypesMaximum(String volumeType, String code, String message) {
        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "VolumeType", volumeType,
                "Size", "4", "Iops", String.valueOf(Integer.MAX_VALUE), "TagSpecification.1.ResourceType", "volume",
                "TagSpecification.1.Tag.1.Key", "CSIVolumeName", "TagSpecification.1.Tag.1.Value", "IopsLimitDryRun",
                "DryRun", "true"), code, message);
    }

    /** An io1 volume with its IOPS is made with them. */
    @Test
    void anIo1VolumeKeepsItsIops() {
        String volume = ok(handler, "CreateVolume", params("io1", "10", "500", null, "false"));

        assertEquals("io1", XmlParser.extractFirst(volume, "volumeType", null));
        assertEquals("500", XmlParser.extractFirst(volume, "iops", null));
    }

    /**
     * A gp3 or gp3a volume asking less than 3000 IOPS or 125 MiB/s, or naming neither, is made with them; more is
     * kept. Measured with real calls on 1 GiB volumes: Iops 100 gives 3000 and Throughput 124 or 0 gives 125, gp3a
     * included.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "gp3  | 1  | -    | -   | 3000 | 125",
            "gp3  | 1  | 100  | -   | 3000 | 125",
            "gp3  | 1  | -    | 124 | 3000 | 125",
            "gp3  | 1  | -    | 0   | 3000 | 125",
            "gp3  | 10 | 2000 | 126 | 3000 | 126",
            "gp3  | 10 | 4000 | 250 | 4000 | 250",
            "gp3a | 1  | 100  | -   | 3000 | 125",
            "gp3a | 1  | -    | 124 | 3000 | 125",
            "gp3a | 1  | -    | -   | 3000 | 125",
            "gp3a | 10 | 4000 | 250 | 4000 | 250"})
    void aGp3VolumeUnderItsBaselineIsMadeWithTheBaseline(String volumeType, String size, String iops,
                                                         String throughput, String storedIops,
                                                         String storedThroughput) {
        String volume = ok(handler, "CreateVolume", params(volumeType, size, iops, throughput, "false"));

        assertEquals(storedIops, XmlParser.extractFirst(volume, "iops", null), volume);
        assertEquals(storedThroughput, XmlParser.extractFirst(volume, "throughput", null), volume);
        String described = ok(handler, "DescribeVolumes", "VolumeId.1", XmlParser.extractFirst(volume, "volumeId", null));
        assertEquals(storedIops, XmlParser.extractFirst(described, "iops", null), described);
        assertEquals(storedThroughput, XmlParser.extractFirst(described, "throughput", null), described);
    }

    /**
     * From a snapshot, the checks apply to the size the volume gets, the snapshot's 8 GiB when the request names none:
     * 401 IOPS on io1 is refused for 50.125 per GiB, 400 accepted (each measured by dry run), a dry run and the real
     * call alike.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "io1 |      | InvalidParameterCombination | The parameter iops must be specified for io1 volumes.",
            "io1 | 401  | InvalidParameterValue | Iops to volume size ratio of 50.125000 is too high; maximum is 50",
            "io1 | 50   | InvalidParameterValue | Volume iops of 50 is too low; minimum is 100.",
            "gp2 | 3000 | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes."})
    void aVolumeFromASnapshotIsCheckedAtTheSnapshotsSize(String volumeType, String iops, String code, String message) {
        String source = volumeId(send(handler, "CreateVolume", params("gp3", "8", null, null, "false")));
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);
        for (String dryRun : List.of("true", "false")) {
            List<String> params = new ArrayList<>(List.of("AvailabilityZone", "us-east-1a", "SnapshotId", snapshot,
                    "VolumeType", volumeType, "DryRun", dryRun));
            if (iops != null) {
                params.addAll(List.of("Iops", iops));
            }

            assertError(send(handler, "CreateVolume", params.toArray(String[]::new)), code, message);
        }
        assertEquals(List.of(source), describedVolumeIds(handler));
    }

    /** From a snapshot, io1 with 400 IOPS on its 8 GiB is made. */
    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void aVolumeFromASnapshotWithIopsThatSuitItsSizeIsAccepted(String dryRun) {
        String source = volumeId(send(handler, "CreateVolume", params("gp3", "8", null, null, "false")));
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);

        Response answer = send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "SnapshotId", snapshot,
                "VolumeType", "io1", "Iops", "400", "DryRun", dryRun);

        if (Boolean.parseBoolean(dryRun)) {
            assertDryRunOperation(answer);
        } else {
            assertEquals(200, answer.getStatus(), String.valueOf(answer.getEntity()));
            assertEquals("400", XmlParser.extractFirst(String.valueOf(answer.getEntity()), "iops", null));
        }
    }

    /**
     * A snapshot the Region does not hold is refused before the Iops and Throughput checks, which need its size; only
     * a negative value comes first (measured).
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "io1 |       |      | InvalidSnapshot.NotFound | Snapshot does not exist",
            "io1 | 50    |      | InvalidSnapshot.NotFound | Snapshot does not exist",
            "gp2 | 3000  |      | InvalidSnapshot.NotFound | Snapshot does not exist",
            "io1 | 99999 |      | InvalidSnapshot.NotFound | Snapshot does not exist",
            "gp2 |       | 125  | InvalidSnapshot.NotFound | Snapshot does not exist",
            "gp3 |       | 2001 | InvalidSnapshot.NotFound | Snapshot does not exist",
            "io1 | -1    |      | InvalidParameterValue | Value (-1) for parameter iops is invalid. Value must be a positive integer."})
    void aSnapshotTheRegionLacksIsRefusedBeforeTheIopsChecks(String volumeType, String iops, String throughput,
                                                             String code, String message) {
        List<String> params = new ArrayList<>(List.of("AvailabilityZone", "us-east-1a",
                "SnapshotId", "snap-0123456789abcdef0", "VolumeType", volumeType, "DryRun", "true"));
        if (iops != null) {
            params.addAll(List.of("Iops", iops));
        }
        if (throughput != null) {
            params.addAll(List.of("Throughput", throughput));
        }

        assertError(send(handler, "CreateVolume", params.toArray(String[]::new)), code, message);
    }

    /** A CreateVolume request in us-east-1a; null values are left out. */
    private static String[] params(String volumeType, String size, String iops, String throughput, String dryRun) {
        List<String> params = new ArrayList<>(List.of("AvailabilityZone", "us-east-1a", "DryRun", dryRun));
        if (volumeType != null) {
            params.addAll(List.of("VolumeType", volumeType));
        }
        if (size != null) {
            params.addAll(List.of("Size", size));
        }
        if (iops != null) {
            params.addAll(List.of("Iops", iops));
        }
        if (throughput != null) {
            params.addAll(List.of("Throughput", throughput));
        }
        return params.toArray(String[]::new);
    }


}
