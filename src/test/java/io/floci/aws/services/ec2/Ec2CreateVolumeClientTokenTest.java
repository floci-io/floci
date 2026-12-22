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
        String stored = service.createVolume(REGION, "us-east-1a", "gp3", 8, false, null, 0, null, snapshot, List.of(),
                TOKEN).getVolumeId();

        assertEquals(stored, volumeId(send(handler, "CreateVolume", "AvailabilityZone", "us-east-1a",
                "VolumeType", "gp3", "SnapshotId", snapshot, "ClientToken", TOKEN)));
        assertEquals(Stream.of(source, stored).sorted().toList(), describedVolumeIds());
    }

    /** A size below 1 GiB is refused without a snapshot, and a negative one with one too, as AWS refuses them. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "0  | gp3 | false | The volume size is invalid for gp3 volumes: 0 GiB. gp3 volumes must be at least 1 GiB in size. Please specify a volume size above the minimum limit.",
            "0  |     | false | The volume size is invalid for gp2 volumes: 0 GiB. gp2 volumes must be at least 1 GiB in size. Please specify a volume size above the minimum limit.",
            "-1 | gp3 | false | Value (-1) for parameter size is invalid. Value must be a positive integer.",
            "-1 | gp3 | true  | Value (-1) for parameter size is invalid. Value must be a positive integer."})
    void aVolumeSizeBelowOneGibIsRefused(String size, String volumeType, boolean fromSnapshot, String message) {
        List<String> params = new ArrayList<>(List.of("AvailabilityZone", "us-east-1a", "Size", size, "DryRun", "true"));
        if (volumeType != null) {
            params.addAll(List.of("VolumeType", volumeType));
        }
        if (fromSnapshot) {
            // A snapshot the Region does not hold: the size is checked before the snapshot is looked up.
            params.addAll(List.of("SnapshotId", "snap-0123456789abcdef0"));
        }

        assertError(send(handler, "CreateVolume", params.toArray(String[]::new)), "InvalidParameterValue", message);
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

    private List<String> describedVolumeIds() {
        return XmlParser.extractAll(ok(handler, "DescribeVolumes"), "volumeId").stream().sorted().toList();
    }

    private static String volumeId(Response response) {
        String body = String.valueOf(response.getEntity());
        assertEquals(200, response.getStatus(), body);
        return XmlParser.extractFirst(body, "volumeId", null);
    }
}
