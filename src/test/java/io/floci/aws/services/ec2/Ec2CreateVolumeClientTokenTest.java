package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static io.floci.aws.testing.Ec2QueryHandlerFixtures.REGION;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.assertError;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * CreateVolume's ClientToken, sent through the Query handler to a real service, as the EBS CSI
 * driver sends it when it retries. A retry with the token and the request the first call made
 * returns that call's volume and creates no other; the token with another parameter or other
 * creation tags fails with IdempotentParameterMismatch; without a token every call creates a volume.
 */
class Ec2CreateVolumeClientTokenTest {

    private static final String TOKEN = "4f9a8d0c2b7e41f3a6c5d8e9b0a1c2d3";
    private static final String MISMATCH = "Parameters differ from the previous request with this ClientToken.";

    private final Ec2Service service = mockModeService();
    private final Ec2QueryHandler handler = queryHandler(service);

    @Test
    void aRetryWithTheSameTokenAndParametersReturnsTheFirstVolume() {
        String first = volumeId(createVolume(TOKEN, "us-east-1a", "10", "pvc-1"));

        assertEquals(first, volumeId(createVolume(TOKEN, "us-east-1a", "10", "pvc-1")));
        assertEquals(List.of(first), describedVolumeIds());
    }

    @Test
    void theSameTokenWithAnotherSizeOrOtherTagsIsAMismatch() {
        String first = volumeId(createVolume(TOKEN, "us-east-1a", "10", "pvc-1"));

        assertError(createVolume(TOKEN, "us-east-1a", "11", "pvc-1"), "IdempotentParameterMismatch", MISMATCH);
        assertError(createVolume(TOKEN, "us-east-1a", "10", "pvc-2"), "IdempotentParameterMismatch", MISMATCH);
        assertEquals(List.of(first), describedVolumeIds());
    }

    @Test
    void withoutATokenEveryCallCreatesAVolume() {
        String first = volumeId(createVolume(null, "us-east-1a", "10", "pvc-1"));
        String second = volumeId(createVolume(null, "us-east-1a", "10", "pvc-1"));

        assertNotEquals(first, second);
        assertEquals(Stream.of(first, second).sorted().toList(), describedVolumeIds());
    }

    /** A retry gets the first call's volume even once that volume's snapshot is deleted. */
    @Test
    void aRetryFromADeletedSnapshotReturnsTheFirstVolume() {
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId",
                volumeId(createVolume(null, "us-east-1a", "3", "source"))), "snapshotId", null);
        String[] fromSnapshot = {"AvailabilityZone", "us-east-1a", "SnapshotId", snapshot, "ClientToken", TOKEN};
        String first = volumeId(send(handler, "CreateVolume", fromSnapshot));
        ok(handler, "DeleteSnapshot", "SnapshotId", snapshot);

        assertEquals(first, volumeId(send(handler, "CreateVolume", fromSnapshot)));
        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "SnapshotId", snapshot),
                "InvalidSnapshot.NotFound", "Snapshot does not exist");
    }

    /** A retry that asks an encrypted snapshot's volume to be unencrypted is refused, not given the first volume. */
    @Test
    void aRetryAskingAnEncryptedSnapshotsVolumeToBeUnencryptedIsRefused() {
        String source = volumeId(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "3",
                "Encrypted", "true"));
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);
        String first = volumeId(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "SnapshotId", snapshot,
                "ClientToken", TOKEN));

        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "SnapshotId", snapshot,
                "Encrypted", "false", "ClientToken", TOKEN), "InvalidParameterCombination",
                "EncryptedVolume parameter [false] is inconsistent with snapshot encryption state [true]");
        assertEquals(Stream.of(source, first).sorted().toList(), describedVolumeIds());
    }

    /**
     * A volume stored before an omitted Size took a snapshot's size, which the handler then sent as 8, still answers a
     * retry that leaves Size out.
     */
    @Test
    void aRetryWithoutASizeMatchesAVolumeStoredWhenItsSizeWasSentAs8() {
        String source = volumeId(createVolume(null, "us-east-1a", "3", "source"));
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);
        String stored = service.createVolume(REGION, "us-east-1a", "gp3", 8, false, null, null, null, snapshot,
                List.of(), TOKEN).getVolumeId();

        assertEquals(stored, volumeId(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a",
                "VolumeType", "gp3", "SnapshotId", snapshot, "ClientToken", TOKEN)));
        assertEquals(Stream.of(source, stored).sorted().toList(), describedVolumeIds());
    }

    /**
     * A size outside its volume type's range is refused without a snapshot, and a negative one with one too, with
     * AWS's messages (each measured by dry run). Type names match ignoring case, and the messages name them in lower
     * case; a negative size is refused before an unknown type.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "0     | gp3      | false | The volume size is invalid for gp3 volumes: 0 GiB. gp3 volumes must be at least 1 GiB in size. Please specify a volume size above the minimum limit.",
            "0     |          | false | The volume size is invalid for gp2 volumes: 0 GiB. gp2 volumes must be at least 1 GiB in size. Please specify a volume size above the minimum limit.",
            "3     | io1      | false | The volume size is invalid for io1 volumes: 3 GiB. io1 volumes must be at least 4 GiB in size. Please specify a volume size above the minimum limit.",
            "3     | io2      | false | The volume size is invalid for io2 volumes: 3 GiB. io2 volumes must be at least 4 GiB in size. Please specify a volume size above the minimum limit.",
            "124   | st1      | false | The volume size is invalid for st1 volumes: 124 GiB. st1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "0     | sc1      | false | The volume size is invalid for sc1 volumes: 0 GiB. sc1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "16385 |          | false | Volume of 16385GiB is too large for volume type gp2; maximum is 16384GiB",
            "65537 | gp3      | false | Volume of 65537GiB is too large for volume type gp3; maximum is 65536GiB",
            "16385 | io1      | false | Volume of 16385GiB is too large for volume type io1; maximum is 16384GiB",
            "65537 | io2      | false | Volume of 65537GiB is too large for volume type io2; maximum is 65536GiB",
            "16385 | st1      | false | Volume of 16385GiB is too large for volume type st1; maximum is 16384GiB",
            "16385 | sc1      | false | Volume of 16385GiB is too large for volume type sc1; maximum is 16384GiB",
            "1025  | standard | false | Volume of 1025GiB is too large for volume type standard; maximum is 1024GiB",
            "0     | gp3a     | false | The volume size is invalid for gp3a volumes: 0 GiB. gp3a volumes must be at least 1 GiB in size. Please specify a volume size above the minimum limit.",
            "65537 | gp3a     | false | Volume of 65537GiB is too large for volume type gp3a; maximum is 65536GiB",
            "3     | io2a     | false | The volume size is invalid for io2a volumes: 3 GiB. io2a volumes must be at least 4 GiB in size. Please specify a volume size above the minimum limit.",
            "65537 | io2a     | false | Volume of 65537GiB is too large for volume type io2a; maximum is 65536GiB",
            "0     | ST1      | false | The volume size is invalid for st1 volumes: 0 GiB. st1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "16385 | Gp2      | false | Volume of 16385GiB is too large for volume type gp2; maximum is 16384GiB",
            "-1    | gp9      | false | Value (-1) for parameter size is invalid. Value must be a positive integer.",
            "-1    | gp3      | false | Value (-1) for parameter size is invalid. Value must be a positive integer.",
            "-1    | gp3      | true  | Value (-1) for parameter size is invalid. Value must be a positive integer."})
    void aVolumeSizeOutsideItsTypesRangeIsRefused(String size, String volumeType, boolean fromSnapshot, String message) {
        List<String> params = new ArrayList<>(List.of("AvailabilityZone", "us-east-1a", "Size", size, "DryRun", "true"));
        if (volumeType != null) {
            params.addAll(List.of("VolumeType", volumeType));
        }
        withIopsIfRequired(params, volumeType);
        if (fromSnapshot) {
            // A snapshot the Region does not hold: the size is checked before the snapshot is looked up.
            params.addAll(List.of("SnapshotId", "snap-0123456789abcdef0"));
        }

        assertError(send(handler, "CreateVolume", params.toArray(String[]::new)), "InvalidParameterValue", message);
    }

    /**
     * An unknown volume type is refused with CreateVolume's own error, before a missing or out-of-range size, a dry run
     * and the real call alike, and makes no volume (measured by dry run).
     */
    @ParameterizedTest
    @CsvSource({"10, true", "10, false", "0, true", "0, false", ", true", ", false"})
    void aVolumeOfAnUnknownTypeIsRefused(String size, String dryRun) {
        List<String> params = new ArrayList<>(List.of("AvailabilityZone", "us-east-1a", "VolumeType", "gp9",
                "DryRun", dryRun));
        if (size != null) {
            params.addAll(List.of("Size", size));
        }

        assertError(send(handler, "CreateVolume", params.toArray(String[]::new)), "UnknownVolumeType",
                "Unsupported volume type 'gp9' for volume creation.");
        assertEquals(List.of(), describedVolumeIds());
    }

    /** From a snapshot too, an unknown volume type is refused with CreateVolume's own error (measured by dry run). */
    @Test
    void aVolumeFromASnapshotOfAnUnknownTypeIsRefused() {
        String source = volumeId(createVolume(null, "us-east-1a", "8", "source"));
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);

        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "SnapshotId", snapshot,
                "VolumeType", "gp9"), "UnknownVolumeType", "Unsupported volume type 'gp9' for volume creation.");
        assertEquals(List.of(source), describedVolumeIds());
    }

    /**
     * A snapshot RegisterImage recorded without a size gives its volume the default 8 GiB, and the range applies to
     * those 8 GiB, a dry run and the real call alike.
     */
    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void aVolumeFromAnUnsizedSnapshotIsHeldToItsTypesRangeAtTheDefaultSize(String dryRun) {
        String snapshot = "snap-0123456789abcdef1";
        ok(handler, "RegisterImage", "Name", "unsized-root", "RootDeviceName", "/dev/xvda",
                "BlockDeviceMapping.1.DeviceName", "/dev/xvda", "BlockDeviceMapping.1.Ebs.SnapshotId", snapshot);

        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "SnapshotId", snapshot,
                "VolumeType", "st1", "DryRun", dryRun), "InvalidParameterValue",
                "The volume size is invalid for st1 volumes: 8 GiB. st1 volumes must be at least 125 GiB in size. "
                        + "Please specify a volume size above the minimum limit.");
        assertEquals(List.of(), describedVolumeIds());
    }

    /** Each volume type's smallest and largest size are accepted (measured by dry run). */
    @ParameterizedTest
    @CsvSource({"gp2, 1", "gp2, 16384", "gp3, 1", "gp3, 65536", "io1, 4", "io1, 16384", "io2, 4", "io2, 65536",
            "st1, 125", "st1, 16384", "sc1, 125", "sc1, 16384", "standard, 1", "standard, 1024",
            "gp3a, 1", "gp3a, 65536", "io2a, 4", "io2a, 65536", "GP3A, 1"})
    void aVolumeTypesSmallestAndLargestSizeAreAccepted(String volumeType, String size) {
        List<String> params = new ArrayList<>(List.of("AvailabilityZone", "us-east-1a", "VolumeType", volumeType,
                "Size", size, "DryRun", "true"));
        withIopsIfRequired(params, volumeType);
        Response answer = send(handler, "CreateVolume", params.toArray(String[]::new));

        String body = String.valueOf(answer.getEntity());
        assertEquals(412, answer.getStatus(), body);
        assertEquals("DryRunOperation", XmlParser.extractFirst(body, "Code", null), body);
    }

    /**
     * From a snapshot, the range applies to the size the volume gets, the snapshot's when the request asks less or
     * nothing: from an 8 GiB snapshot an st1 volume is refused for its 8 GiB, an io1 one asking 3 GiB gets 8 (each
     * measured by dry run), a dry run and the real call alike.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "st1      |       | The volume size is invalid for st1 volumes: 8 GiB. st1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "st1      | 0     | The volume size is invalid for st1 volumes: 8 GiB. st1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "sc1      | 100   | The volume size is invalid for sc1 volumes: 100 GiB. sc1 volumes must be at least 125 GiB in size. Please specify a volume size above the minimum limit.",
            "gp2      | 16385 | Volume of 16385GiB is too large for volume type gp2; maximum is 16384GiB",
            "standard | 1025  | Volume of 1025GiB is too large for volume type standard; maximum is 1024GiB"})
    void aVolumeFromASnapshotOutsideItsTypesRangeIsRefused(String volumeType, String size, String message) {
        String source = volumeId(createVolume(null, "us-east-1a", "8", "source"));
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);
        for (String dryRun : List.of("true", "false")) {
            List<String> params = new ArrayList<>(List.of("AvailabilityZone", "us-east-1a", "SnapshotId", snapshot,
                    "VolumeType", volumeType, "DryRun", dryRun));
            if (size != null) {
                params.addAll(List.of("Size", size));
            }

            assertError(send(handler, "CreateVolume", params.toArray(String[]::new)), "InvalidParameterValue", message);
        }
        assertEquals(List.of(source), describedVolumeIds());
    }

    /** From a snapshot, a size under the type's minimum is accepted when the snapshot's lifts the volume to it. */
    @Test
    void aVolumeFromASnapshotAskingLessThanItsTypesMinimumGetsTheSnapshotsSize() {
        String source = volumeId(createVolume(null, "us-east-1a", "8", "source"));
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);

        String volume = ok(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "SnapshotId", snapshot,
                "VolumeType", "io1", "Iops", "100", "Size", "3");

        assertEquals("8", XmlParser.extractFirst(volume, "size", null));
    }

    /** With a snapshot, a size of 0 counts as unset: the volume takes the snapshot's size (measured). */
    @Test
    void aVolumeFromASnapshotWithASizeOfZeroTakesTheSnapshotsSize() {
        String source = volumeId(createVolume(null, "us-east-1a", "3", "source"));
        String snapshot = XmlParser.extractFirst(ok(handler, "CreateSnapshot", "VolumeId", source), "snapshotId", null);

        String volume = ok(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "SnapshotId", snapshot, "Size", "0");

        assertEquals("3", XmlParser.extractFirst(volume, "size", null));
    }

    /** A volume needs a size or a snapshot: AWS refuses a request with neither, a dry run too, and makes none. */
    @ParameterizedTest
    @ValueSource(strings = {"false", "true"})
    void aVolumeWithNeitherASizeNorASnapshotIsRefused(String dryRun) {
        assertError(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a", "VolumeType", "gp3",
                "DryRun", dryRun), "MissingParameter", "The request must contain the parameter size/snapshot");
        assertEquals(List.of(), describedVolumeIds());
    }

    /** The guide exempts the Availability Zone from the mismatch check: the token is zonal. */
    @Test
    void theSameTokenInAnotherZoneCreatesThatZonesVolume() {
        String first = volumeId(createVolume(TOKEN, "us-east-1a", "10", "pvc-1"));
        String other = volumeId(createVolume(TOKEN, "us-east-1b", "10", "pvc-1"));

        assertNotEquals(first, other);
        assertEquals(Stream.of(first, other).sorted().toList(), describedVolumeIds());
        assertEquals(other, volumeId(createVolume(TOKEN, "us-east-1b", "10", "pvc-1")));
    }

    /** The retry is compared with the first request, not with the volume as it is now. */
    @Test
    void aRetryStillMatchesAfterTheVolumeWasModifiedAndTagged() {
        String first = volumeId(createVolume(TOKEN, "us-east-1a", "10", "pvc-1"));
        ok(handler, "ModifyVolume", "VolumeId", first, "Size", "20");
        ok(handler, "CreateTags", "ResourceId.1", first, "Tag.1.Key", "Team", "Tag.1.Value", "storage");

        assertEquals(first, volumeId(createVolume(TOKEN, "us-east-1a", "10", "pvc-1")));
        assertEquals(List.of(first), describedVolumeIds());
    }

    /** Creates that race with one token are held apart by the token's lock, so one volume is made. */
    @Test
    void concurrentCreatesWithOneClientTokenMakeOneVolume() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 50; round++) {
                Ec2QueryHandler racing = queryHandler(mockModeService());
                CountDownLatch go = new CountDownLatch(1);
                List<Future<String>> ids = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    ids.add(pool.submit(() -> {
                        go.await();
                        return volumeId(createVolume(racing, TOKEN, "us-east-1a", "10", "pvc-1"));
                    }));
                }
                go.countDown();
                Set<String> distinct = ConcurrentHashMap.newKeySet();
                for (Future<String> id : ids) {
                    distinct.add(id.get());
                }
                assertEquals(1, distinct.size(), "round " + round + ": " + distinct);
                assertEquals(List.copyOf(distinct), XmlParser.extractAll(ok(racing, "DescribeVolumes"), "volumeId"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** Without a token there is nothing to replay, so a create does not read the volume store. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    void aCreateWithoutATokenDoesNotScanTheVolumes(String token) {
        AccountAwareStorageBackend<Volume> volumes = spy(AccountAwareStorageBackend.<Volume>inMemory(ACCOUNT));
        Ec2QueryHandler tokenless = queryHandler(mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-volumes.json", volumes)));
        clearInvocations(volumes);

        volumeId(createVolume(tokenless, token, "us-east-1a", "10", "pvc-1"));

        verify(volumes, never()).scan(any());
    }

    private Response createVolume(String token, String zone, String size, String name) {
        return createVolume(handler, token, zone, size, name);
    }

    /** A gp3 CreateVolume tagged with {@code Name}, as the CSI driver sends it; a null token is left out. */
    private static Response createVolume(Ec2QueryHandler handler, String token, String zone, String size,
                                         String name) {
        List<String> params = new ArrayList<>(List.of("AvailabilityZone", zone, "Size", size, "VolumeType", "gp3",
                "TagSpecification.1.ResourceType", "volume",
                "TagSpecification.1.Tag.1.Key", "Name", "TagSpecification.1.Tag.1.Value", name));
        if (token != null) {
            params.addAll(List.of("ClientToken", token));
        }
        return send(handler, "CreateVolume", params.toArray(String[]::new));
    }

    /**
     * Adds the fewest IOPS to a request for a type CreateVolume refuses without them (io1, io2 and io2a), so it gets
     * to the size check: without them AWS refuses it for the missing Iops first (measured).
     */
    private static void withIopsIfRequired(List<String> params, String volumeType) {
        if (volumeType != null && Set.of("io1", "io2", "io2a").contains(volumeType.toLowerCase(Locale.ROOT))) {
            params.addAll(List.of("Iops", "100"));
        }
    }

    private List<String> describedVolumeIds() {
        return XmlParser.extractAll(ok(handler, "DescribeVolumes"), "volumeId").stream().sorted().toList();
    }

    private static String volumeId(Response response) {
        String body = String.valueOf(response.getEntity());
        assertEquals(200, response.getStatus(), body);
        return XmlParser.extractFirst(body, "volumeId", null);
    }
}
