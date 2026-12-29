package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertDryRunOperation;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ModifyVolume checks the volume it would make as CreateVolume checks a new one, at the target size and type, with
 * CreateVolume's errors and messages. Every refusal was measured with real ModifyVolume calls on a 1 GiB gp3 volume
 * (us-east-1, 2026-12-24); AWS's dry run checks none of them.
 */
class Ec2ModifyVolumeChecksServiceTest {

    private final Ec2Service service = mockModeService();
    private final Ec2QueryHandler handler = queryHandler(service);

    /** Each refusal AWS gave a 1 GiB gp3 volume (3000 IOPS, 125 MiB/s), a dry run and the real call alike. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "0     |          |       |      | InvalidParameterValue | New size cannot be smaller than existing size",
            "      |          | -1    |      | InvalidParameterValue | Value (-1) for parameter iops is invalid. Value must be a positive integer.",
            "      |          |       | -1   | InvalidParameterValue | Value (-1) for parameter throughput is invalid. Value must be a positive integer.",
            "      | unknown  |       |      | UnknownVolumeType | Unsupported volume type 'unknown' for volume creation.",
            "65537 |          |       |      | InvalidParameterValue | Volume of 65537GiB is too large for volume type gp3; maximum is 65536GiB",
            "16385 | gp2      |       |      | InvalidParameterValue | Volume of 16385GiB is too large for volume type gp2; maximum is 16384GiB",
            "1025  | standard |       |      | InvalidParameterValue | Volume of 1025GiB is too large for volume type standard; maximum is 1024GiB",
            "      | st1      |       |      | InvalidParameterValue | The volume size is invalid for st1 volumes: 1 GiB. st1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "124   | st1      |       |      | InvalidParameterValue | The volume size is invalid for st1 volumes: 124 GiB. st1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "      | sc1      |       |      | InvalidParameterValue | The volume size is invalid for sc1 volumes: 1 GiB. sc1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "      | io1      |       |      | InvalidParameterCombination | The parameter iops must be specified for io1 volumes.",
            "      | io2      |       |      | InvalidParameterCombination | The parameter iops must be specified for io2 volumes.",
            "      | io1      | 100   |      | InvalidParameterValue | Iops to volume size ratio of 100.000000 is too high; maximum is 50",
            "      | io1      | 99    |      | InvalidParameterValue | Volume iops of 99 is too low; minimum is 100.",
            "2000  | io1      | 64001 |      | InvalidParameterValue | Volume iops of 64001 is too high; maximum is 64000.",
            "      | io2      | 1001  |      | InvalidParameterValue | Iops to volume size ratio of 1001.000000 is too high; maximum is 1000",
            "      | gp2      | 3000  |      | InvalidParameterCombination | The parameter iops is not supported for gp2 volumes.",
            "      | gp2      |       | 125  | InvalidParameterCombination | The throughput parameter is not supported for gp2 volumes.",
            "125   | st1      | 500   |      | InvalidParameterCombination | The parameter iops is not supported for st1 volumes.",
            "      |          | 99    |      | InvalidParameterValue | Volume iops of 99 is too low; minimum is 100.",
            "      |          | 501   |      | InvalidParameterValue | Iops to volume size ratio of 501.000000 is too high; maximum is 500",
            "      |          | 2999  |      | InvalidParameterValue | Iops to volume size ratio of 2999.000000 is too high; maximum is 500",
            "      |          | 80001 |      | InvalidParameterValue | Volume iops of 80001 is too high; maximum is 80000.",
            "      |          |       | 2001 | InvalidParameterValue | Volume throughput of 2001 is too high; maximum is 2000.",
            "      |          |       | 751  | InvalidParameterValue | Throughput (MiBps) to iops ratio of 0.250333 is too high; maximum is 0.250000 MiBps per iops",
            "      | gp3a     | 999   |      | InvalidParameterValue | Iops to volume size ratio of 999.000000 is too high; maximum is 500"})
    void aChangeAwsRefusesIsRefused(String size, String volumeType, String iops, String throughput,
                                    String code, String message) {
        String volume = gp3Volume();
        for (String dryRun : List.of("true", "false")) {
            assertError(send(handler, "ModifyVolume", params(volume, size, volumeType, iops, throughput, dryRun)),
                    code, message);
        }
        String described = ok(handler, "DescribeVolumes", "VolumeId.1", volume);
        assertEquals("gp3", XmlParser.extractFirst(described, "volumeType", null), described);
        assertEquals("1", XmlParser.extractFirst(described, "size", null), described);
    }

    /**
     * A change that suits the target is accepted: the same size (measured), and changes within each range. A gp3 or
     * gp3a target asking under 3000 IOPS or 125 MiB/s gets them, as CreateVolume and a launch give them, and a gp2
     * target its baseline for its size. A type in any case is taken, as CreateVolume takes it, and stored in lower
     * case, so type filters find the volume.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "1   |          |      |     | gp3      | 3000 | 125",
            "10  |          | 5000 | 500 | gp3      | 5000 | 500",
            "125 | st1      |      |     | st1      |      |",
            "4   | io1      | 200  |     | io1      | 200  |",
            "    | gp2      |      |     | gp2      | 100  |",
            "    | gp3a     |      |     | gp3a     | 3000 | 125",
            "    |          | 100  |     | gp3      | 3000 | 125",
            "    |          |      | 0   | gp3      | 3000 | 125",
            "    | GP3A     |      |     | gp3a     | 3000 | 125"})
    void aChangeThatSuitsTheTargetIsMade(String size, String volumeType, String iops, String throughput,
                                         String storedType, String storedIops, String storedThroughput) {
        String volume = gp3Volume();
        assertDryRunOperation(send(handler, "ModifyVolume", params(volume, size, volumeType, iops, throughput, "true")));

        ok(handler, "ModifyVolume", params(volume, size, volumeType, iops, throughput, "false"));

        String described = ok(handler, "DescribeVolumes", "VolumeId.1", volume);
        assertEquals(storedType, XmlParser.extractFirst(described, "volumeType", null), described);
        assertEquals(storedIops, XmlParser.extractFirst(described, "iops", null), described);
        assertEquals(storedThroughput, XmlParser.extractFirst(described, "throughput", null), described);
    }

    /** An io1 volume keeps its IOPS across a size change that names none, and they are checked at the new size. */
    @Test
    void anIo1VolumeKeepsItsIopsAcrossAResize() {
        String volume = XmlParser.extractFirst(ok(handler, "CreateVolume", "AvailabilityZone", "us-east-1a",
                "VolumeType", "io1", "Size", "10", "Iops", "500"), "volumeId", null);

        ok(handler, "ModifyVolume", "VolumeId", volume, "Size", "20");

        String described = ok(handler, "DescribeVolumes", "VolumeId.1", volume);
        assertEquals("20", XmlParser.extractFirst(described, "size", null), described);
        assertEquals("500", XmlParser.extractFirst(described, "iops", null), described);
    }

    private String gp3Volume() {
        return XmlParser.extractFirst(ok(handler, "CreateVolume", "AvailabilityZone", "us-east-1a",
                "VolumeType", "gp3", "Size", "1"), "volumeId", null);
    }

    private static String[] params(String volumeId, String size, String volumeType, String iops, String throughput,
                                   String dryRun) {
        List<String> params = new ArrayList<>(List.of("VolumeId", volumeId, "DryRun", dryRun));
        if (size != null) {
            params.addAll(List.of("Size", size));
        }
        if (volumeType != null) {
            params.addAll(List.of("VolumeType", volumeType));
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
