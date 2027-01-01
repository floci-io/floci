package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Snapshot;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedshiftSnapshotCopyServiceTest {
    private static final String ACCOUNT = "111111111111";
    private static final String SOURCE = "us-east-1";
    private static final String DESTINATION = "us-west-2";
    /** The key the copy of snapshot {@code nightly} is stored under in {@link #DESTINATION}. */
    private static final String NIGHTLY_COPY = RedshiftService.regionalKey(DESTINATION, "nightly");

    @TempDir
    Path directory;

    @Test
    void copiesAnAvailableSnapshotIntoTheDestinationRegionOnce() throws Exception {
        Fixture fixture = fixture();
        Cluster cluster = seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        cluster.setNodeType("ra3.xlplus");
        fixture.clusters().putForAccount(ACCOUNT, "warehouse", cluster);
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");

        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        Snapshot source = fixture.snapshots().getForAccount(ACCOUNT, "nightly").orElseThrow();
        assertTrue(source.getCopiedToRegions().contains(DESTINATION));
        Snapshot copy = fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY).orElseThrow();
        assertEquals("ra3.xlplus", copy.getNodeType());
        assertEquals("arn:aws:redshift:" + DESTINATION + ":" + ACCOUNT + ":snapshot:warehouse/nightly",
                copy.getSnapshotArn());
        assertEquals(SOURCE, copy.getSourceRegion());
        assertEquals(source.getSnapshotArn(), copy.getSourceSnapshotArn());
        assertEquals("backup contents", Files.readString(Path.of(copy.getSqlDump())));
        assertNotEquals(source.getSqlDump(), copy.getSqlDump());
        assertEquals(1, dumpFilesUnderCopies());
    }

    @Test
    void copyIsVisibleAndRestorableOnlyThroughTheDestinationRegion() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        Snapshot atDestination = fixture.service(DESTINATION).describeSnapshots("nightly", null).getFirst();
        Snapshot atSource = fixture.service(SOURCE).describeSnapshots("nightly", null).getFirst();

        assertTrue(atDestination.getSnapshotArn().contains(":" + DESTINATION + ":"));
        assertTrue(atSource.getSnapshotArn().contains(":" + SOURCE + ":"));
        assertEquals(1, fixture.service(DESTINATION).describeSnapshots(null, "warehouse").size());
        assertEquals(atDestination.getSqlDump(), fixture.service(DESTINATION).getSnapshot("nightly")
                .orElseThrow().getSqlDump());
    }

    @Test
    void snapshotsTakenBeforeCopyWasEnabledStayWhereTheyAre() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().plusSeconds(3600));
        fixture.service(SOURCE).createSnapshot("old", "warehouse");

        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        assertTrue(fixture.copies().scanForAccount(ACCOUNT, key -> true).isEmpty());
    }

    @Test
    void aCopyDeletedAtTheDestinationIsNotCopiedAgain() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        Path copiedDump = Path.of(fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY)
                .orElseThrow().getSqlDump());

        fixture.service(DESTINATION).deleteSnapshot("nightly");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        assertTrue(fixture.copies().scanForAccount(ACCOUNT, key -> true).isEmpty());
        assertFalse(Files.exists(copiedDump));
        assertTrue(fixture.snapshots().getForAccount(ACCOUNT, "nightly").isPresent());
    }

    @Test
    void deletingTheSourceLeavesTheCopyInPlace() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        fixture.service(SOURCE).deleteSnapshot("nightly");

        assertTrue(fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY).isPresent());
        assertEquals("nightly", fixture.service(DESTINATION).describeSnapshots("nightly", null)
                .getFirst().getSnapshotIdentifier());
        assertThrows(AwsException.class, () -> fixture.service(SOURCE).describeSnapshots("nightly", null));
    }

    @Test
    void copiedManualSnapshotsExpireAfterTheCopyRetentionAndLeaveTheSourceAlone() {
        Fixture fixture = fixture();
        Cluster cluster = seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        cluster.setSnapshotCopyManualRetentionPeriod(1);
        fixture.clusters().putForAccount(ACCOUNT, "warehouse", cluster);
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        Path copiedDump = Path.of(fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY)
                .orElseThrow().getSqlDump());

        fixture.service(SOURCE).runSnapshotCopies(Instant.now().plus(Duration.ofHours(12)));
        assertTrue(fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY).isPresent());

        fixture.service(SOURCE).runSnapshotCopies(Instant.now().plus(Duration.ofDays(2)));
        assertTrue(fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY).isEmpty());
        assertFalse(Files.exists(copiedDump));
        assertTrue(fixture.snapshots().getForAccount(ACCOUNT, "nightly").isPresent());
        assertTrue(Files.exists(Path.of(fixture.snapshots().getForAccount(ACCOUNT, "nightly")
                .orElseThrow().getSqlDump())));
    }

    @Test
    void aSnapshotWhoseDumpIsMissingIsLeftUncopiedAndRetried() throws IOException {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        Snapshot snapshot = fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        Files.delete(Path.of(snapshot.getSqlDump()));

        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        assertTrue(fixture.copies().scanForAccount(ACCOUNT, key -> true).isEmpty());
        assertTrue(fixture.snapshots().getForAccount(ACCOUNT, "nightly").orElseThrow()
                .getCopiedToRegions().isEmpty());
    }

    @Test
    void aCopyCommittedBeforeTheSourceWasMarkedIsNotCopiedTwice() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        Snapshot source = fixture.snapshots().getForAccount(ACCOUNT, "nightly").orElseThrow();
        Snapshot unmarked = new Snapshot(source);
        unmarked.getCopiedToRegions().clear();
        fixture.snapshots().putForAccount(ACCOUNT, "nightly", unmarked);
        String committedDump = fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY)
                .orElseThrow().getSqlDump();

        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        assertEquals(committedDump, fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY)
                .orElseThrow().getSqlDump());
        assertTrue(fixture.snapshots().getForAccount(ACCOUNT, "nightly").orElseThrow()
                .getCopiedToRegions().contains(DESTINATION));
        assertEquals(1, dumpFilesUnderCopies());
    }

    @Test
    void copiesKeepAccountsSeparate() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");

        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        assertTrue(fixture.copies().scanForAccount("222222222222", key -> true).isEmpty());
        assertTrue(Path.of(fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY).orElseThrow()
                .getSqlDump()).startsWith(directory.resolve("redshift-dumps").resolve(ACCOUNT)));
    }

    @Test
    void enablingCopyIntoTheClustersOwnRegionIsRefused() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", SOURCE, null, null);

        AwsException refused = assertThrows(AwsException.class,
                () -> fixture.service(SOURCE).enableSnapshotCopy("warehouse", SOURCE, null, null, null));
        assertEquals("UnknownSnapshotCopyRegionFault", refused.getErrorCode());

        Cluster enabled = fixture.service(SOURCE).enableSnapshotCopy("warehouse", DESTINATION, null, null, null);
        assertNotNull(enabled.getSnapshotCopyEnabledAt());
    }

    /**
     * A snapshot copy grant is made in the destination Region, as on AWS: enabling copy names one there, the copy
     * takes its key, and it can't be deleted there while the cluster copies with it. A grant of the same name in
     * the source Region is another grant.
     */
    @Test
    void theSnapshotCopyGrantIsTheDestinationRegions() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", SOURCE, null, null);
        fixture.service(SOURCE).createSnapshotCopyGrant("copies", "source-key", null);

        AwsException missing = assertThrows(AwsException.class,
                () -> fixture.service(SOURCE).enableSnapshotCopy("warehouse", DESTINATION, null, null, "copies"));
        assertEquals("SnapshotCopyGrantNotFoundFault", missing.getErrorCode());

        fixture.service(DESTINATION).createSnapshotCopyGrant("copies", "destination-key", null);
        fixture.service(SOURCE).enableSnapshotCopy("warehouse", DESTINATION, null, null, "copies");
        Cluster enabled = fixture.clusters().getForAccount(ACCOUNT, "warehouse").orElseThrow();
        enabled.setSnapshotCopyEnabledAt(Instant.now().minusSeconds(60));
        fixture.clusters().putForAccount(ACCOUNT, "warehouse", enabled);
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        assertEquals("destination-key", fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY)
                .orElseThrow().getKmsKeyId());
        AwsException inUse = assertThrows(AwsException.class,
                () -> fixture.service(DESTINATION).deleteSnapshotCopyGrant("copies"));
        assertEquals("InvalidSnapshotCopyGrantStateFault", inUse.getErrorCode());
        assertEquals("source-key", fixture.service(SOURCE).deleteSnapshotCopyGrant("copies").getKmsKeyId());
    }

    @Test
    void aNewSnapshotCannotTakeTheIdentifierOfACopyInThatRegion() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        fixture.service(SOURCE).deleteSnapshot("nightly");
        seedCluster(fixture, "replica", DESTINATION, null, null);

        AwsException refused = assertThrows(AwsException.class,
                () -> fixture.service(DESTINATION).createSnapshot("nightly", "replica"));
        assertEquals("ClusterSnapshotAlreadyExists", refused.getErrorCode());
    }

    @Test
    void aRecreatedSourceDoesNotReplaceTheRetainedCopyOfAnEarlierSnapshot() throws Exception {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        String key = NIGHTLY_COPY;
        Snapshot retained = new Snapshot(fixture.copies().getForAccount(ACCOUNT, key).orElseThrow());
        retained.setSourceSnapshotCreateTime(retained.getSourceSnapshotCreateTime().minusSeconds(30));
        retained.setTags(new LinkedHashMap<>(Map.of("env", "prod")));
        fixture.copies().putForAccount(ACCOUNT, key, retained);
        fixture.service(SOURCE).deleteSnapshot("nightly");
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");

        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        Snapshot kept = fixture.copies().getForAccount(ACCOUNT, key).orElseThrow();
        assertEquals(retained.getSqlDump(), kept.getSqlDump());
        assertEquals(Map.of("env", "prod"), kept.getTags());
        assertTrue(Files.exists(Path.of(kept.getSqlDump())));
        assertEquals(1, dumpFilesUnderCopies());
        assertTrue(fixture.snapshots().getForAccount(ACCOUNT, "nightly").orElseThrow()
                .getCopiedToRegions().isEmpty());
    }

    @Test
    void aCopyOfARemovedClusterKeepsItsOwnRetentionWhenTheNameIsReused() {
        Fixture fixture = fixture();
        Cluster cluster = seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        cluster.setSnapshotGeneration("gen-1");
        fixture.clusters().putForAccount(ACCOUNT, "warehouse", cluster);
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        String key = NIGHTLY_COPY;
        Snapshot copy = new Snapshot(fixture.copies().getForAccount(ACCOUNT, key).orElseThrow());
        copy.setSnapshotType("automated");
        copy.setSnapshotCreateTime(Instant.now().minus(Duration.ofDays(3)));
        copy.setAutomatedSnapshotRetentionPeriod(7);
        fixture.copies().putForAccount(ACCOUNT, key, copy);
        cluster.setSnapshotGeneration("gen-2");
        cluster.setSnapshotCopyRetentionPeriod(1);
        fixture.clusters().putForAccount(ACCOUNT, "warehouse", cluster);

        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        assertTrue(fixture.copies().getForAccount(ACCOUNT, key).isPresent());

        cluster.setSnapshotGeneration("gen-1");
        fixture.clusters().putForAccount(ACCOUNT, "warehouse", cluster);
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        assertTrue(fixture.copies().getForAccount(ACCOUNT, key).isEmpty());
    }

    @Test
    void describeTagsListsOnlyTheCopyTagsForASnapshotItShadows() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        String sourceArn = "arn:aws:redshift:" + SOURCE + ":" + ACCOUNT + ":snapshot:warehouse/nightly";
        String copyArn = "arn:aws:redshift:" + DESTINATION + ":" + ACCOUNT + ":snapshot:warehouse/nightly";
        fixture.service(SOURCE).createTags(sourceArn, Map.of("env", "prod"));
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());
        fixture.service(DESTINATION).createTags(copyArn, Map.of("env", "test"));

        List<RedshiftService.TaggedResource> tags = fixture.service(DESTINATION)
                .describeTags(null, "snapshot", null, null);

        assertEquals(List.of(new RedshiftService.TaggedResource(copyArn, "snapshot", "env", "test")), tags);
    }

    @Test
    void regionalCopyDoesNotInheritRestoreAccessGrants() throws Exception {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).authorizeSnapshotAccess("nightly", "warehouse", "222222222222");

        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        Snapshot copy = fixture.copies().getForAccount(ACCOUNT, NIGHTLY_COPY).orElseThrow();
        assertTrue(copy.getAccountsWithRestoreAccess().isEmpty());
    }

    @Test
    void authorizingAccessToACopyIsRefused() throws Exception {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", Instant.now().minusSeconds(60));
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        fixture.service(SOURCE).runSnapshotCopies(Instant.now());

        AwsException ex = assertThrows(AwsException.class,
                () -> fixture.service(DESTINATION).authorizeSnapshotAccess("nightly", "warehouse", "222222222222"));
        assertEquals("InvalidClusterSnapshotState", ex.getErrorCode());
    }

    /**
     * A snapshot is Regional on AWS: one taken in a Region, and not copied anywhere, is listed, found by its
     * identifier, changed, deleted and restored only in that Region.
     */
    @Test
    void aSnapshotIsReachedOnlyInTheRegionItWasTakenIn() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", SOURCE, null, null);
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        RedshiftService elsewhere = fixture.service(DESTINATION);

        assertEquals(List.of(), elsewhere.describeSnapshots(null, null));
        assertEquals(Optional.empty(), elsewhere.getSnapshot("nightly"));
        assertSnapshotNotFound(() -> elsewhere.describeSnapshots("nightly", null));
        assertSnapshotNotFound(() -> elsewhere.modifyClusterSnapshot("nightly", 5));
        assertSnapshotNotFound(() -> elsewhere.copyClusterSnapshot("nightly", "nightly-kept", null, null));
        assertSnapshotNotFound(() -> elsewhere.authorizeSnapshotAccess("nightly", null, "222222222222"));
        assertSnapshotNotFound(() -> elsewhere.restoreFromClusterSnapshot("restored", "nightly"));
        assertSnapshotNotFound(() -> elsewhere.deleteSnapshot("nightly"));

        Snapshot kept = fixture.service(SOURCE).describeSnapshots("nightly", null).getFirst();
        assertEquals(List.of(kept.getSnapshotIdentifier()), fixture.service(SOURCE).describeSnapshots(null, null)
                .stream().map(Snapshot::getSnapshotIdentifier).toList());
        assertEquals(-1, kept.getManualSnapshotRetentionPeriod());
        assertTrue(Files.exists(Path.of(kept.getSqlDump())));
        assertEquals("nightly", fixture.service(SOURCE).deleteSnapshot("nightly").getSnapshotIdentifier());
    }

    /** The tag calls find a snapshot by its ARN only in the Region it was taken in, and list it only there. */
    @Test
    void aSnapshotIsTaggedOnlyInTheRegionItWasTakenIn() {
        Fixture fixture = fixture();
        seedCluster(fixture, "warehouse", SOURCE, null, null);
        fixture.service(SOURCE).createSnapshot("nightly", "warehouse");
        String arn = "arn:aws:redshift:" + SOURCE + ":" + ACCOUNT + ":snapshot:warehouse/nightly";
        String elsewhereArn = "arn:aws:redshift:" + DESTINATION + ":" + ACCOUNT + ":snapshot:warehouse/nightly";
        fixture.service(SOURCE).createTags(arn, Map.of("env", "prod"));
        RedshiftService elsewhere = fixture.service(DESTINATION);

        assertEquals(List.of(), elsewhere.describeTags(null, "snapshot", null, null));
        assertSnapshotNotFound(() -> elsewhere.describeTags(elsewhereArn, null, null, null));
        assertSnapshotNotFound(() -> elsewhere.createTags(elsewhereArn, Map.of("env", "test")));
        assertSnapshotNotFound(() -> elsewhere.deleteTags(elsewhereArn, List.of("env")));
        assertEquals(Optional.empty(), elsewhere.findSnapshotAt(elsewhereArn));

        assertEquals(List.of(new RedshiftService.TaggedResource(arn, "snapshot", "env", "prod")),
                fixture.service(SOURCE).describeTags(null, "snapshot", null, null));
        assertEquals("nightly", elsewhere.findSnapshotAt(arn).orElseThrow().getSnapshotIdentifier());
    }

    private static void assertSnapshotNotFound(Executable call) {
        assertEquals("ClusterSnapshotNotFound", assertThrows(AwsException.class, call).getErrorCode());
    }

    private long dumpFilesUnderCopies() {
        Path root = directory.resolve("redshift-dumps").resolve(ACCOUNT).resolve("copies");
        if (!Files.isDirectory(root)) {
            return 0;
        }
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(Files::isRegularFile).count();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private Fixture fixture() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode("redshift")).thenReturn("persistent");
        StorageFactory factory = new StorageFactory(config, access);
        RedshiftContainerManager manager = mock(RedshiftContainerManager.class);
        try {
            doAnswer(invocation -> {
                Files.createDirectories(invocation.getArgument(3, Path.class).getParent());
                Files.writeString(invocation.getArgument(3, Path.class), "backup contents");
                return null;
            }).when(manager).takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        return new Fixture(factory, config, manager,
                factory.create("redshift", "redshift-clusters.json", new TypeReference<Map<String, Cluster>>() { }),
                factory.create("redshift", "redshift-snapshots.json", new TypeReference<Map<String, Snapshot>>() { }),
                factory.create("redshift", "redshift-snapshot-copies.json", new TypeReference<Map<String, Snapshot>>() { }));
    }

    private static Cluster seedCluster(Fixture fixture, String id, Instant copyEnabledAt) {
        return seedCluster(fixture, id, SOURCE, DESTINATION, copyEnabledAt);
    }

    /** An available cluster of {@code region}, copying its snapshots to {@code copyDestination} when not null. */
    private static Cluster seedCluster(Fixture fixture, String id, String region, String copyDestination,
                                       Instant copyEnabledAt) {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier(id);
        cluster.setNodeType("dc2.large");
        cluster.setMasterUsername("admin");
        cluster.setMasterPassword("Secret123!");
        cluster.setClusterStatus("available");
        cluster.setSnapshotRegion(region);
        cluster.setSnapshotCopyDestinationRegion(copyDestination);
        cluster.setSnapshotCopyRetentionPeriod(7);
        cluster.setSnapshotCopyManualRetentionPeriod(-1);
        cluster.setSnapshotCopyEnabledAt(copyEnabledAt);
        fixture.clusters().putForAccount(ACCOUNT, id, cluster);
        return cluster;
    }

    private record Fixture(StorageFactory factory, EmulatorConfig config, RedshiftContainerManager manager,
                           AccountAwareStorageBackend<Cluster> clusters,
                           AccountAwareStorageBackend<Snapshot> snapshots,
                           AccountAwareStorageBackend<Snapshot> copies) {
        /** A service resolving every request to the given Region, over the same storage. */
        RedshiftService service(String region) {
            return new RedshiftService(factory, manager, config, new RegionResolver(region, ACCOUNT),
                    mock(RedshiftProxyManager.class), mock(DockerHostResolver.class), new RedshiftCredentialBroker());
        }
    }
}
