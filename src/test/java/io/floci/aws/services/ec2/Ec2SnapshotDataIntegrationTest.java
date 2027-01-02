package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.ThreadStates;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Instance;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Snapshots that hold their volume's data, with volume block devices on: the copies into a snapshot and back run in
 * the background, and the states, refusals and deletions around them. The block device manager is mocked, so this
 * covers what EC2 asks of it; Ec2VolumeBlockDeviceManagerTest runs its scripts and the Docker nightly test moves real
 * data.
 */
@QuarkusTest
class Ec2SnapshotDataIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(882200000000L);
    private static final String REGION = "us-east-1";
    private static final Region COPY_REGION = Region.US_WEST_2;

    @InjectMock
    Ec2VolumeBlockDeviceManager blockDevices;

    @Inject
    Ec2Service ec2Service;

    @BeforeEach
    void blockDevicesOn() {
        when(blockDevices.isAvailable()).thenReturn(true);
        when(blockDevices.copiesSnapshotData()).thenReturn(true);
        when(blockDevices.snapshotVolume(anyString(), any(), anyString(), anyInt())).thenReturn(true);
        when(blockDevices.restoreVolume(anyString(), anyString(), anyInt(), anyBoolean())).thenReturn(true);
        when(blockDevices.copySnapshotData(anyString(), anyString(), anyInt())).thenReturn(true);
        when(blockDevices.linkSnapshotData(anyString(), anyString())).thenReturn(true);
        when(blockDevices.deleteSnapshotData(anyString())).thenReturn(true);
        when(blockDevices.deleteVolume(anyString())).thenReturn(true);
        when(blockDevices.resizeVolume(anyString(), anyInt())).thenReturn(true);
        when(blockDevices.pinForSnapshot(anyString(), any(), anyString())).thenReturn(true);
        when(blockDevices.pinForRestore(anyString(), anyString())).thenReturn(true);
        when(blockDevices.pinForRestores(anyMap())).thenReturn(true);
    }

    @Test
    void aSnapshotIsPendingUntilItsVolumesDataIsCopied() throws Exception {
        CountDownLatch copying = holdSnapshotCopies();
        try (Ec2Client ec2 = client()) {
            String volumeId = createVolume(ec2, 2);
            String snapshotId;
            try {
                snapshotId = ec2.createSnapshot(r -> r.volumeId(volumeId)).snapshotId();
                software.amazon.awssdk.services.ec2.model.Snapshot pending = describeSnapshot(ec2, snapshotId);
                assertEquals("pending", pending.stateAsString());
                assertEquals("0%", pending.progress());
            } finally {
                copying.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            software.amazon.awssdk.services.ec2.model.Snapshot completed = describeSnapshot(ec2, snapshotId);
            assertEquals("completed", completed.stateAsString());
            assertEquals("100%", completed.progress());
            verify(blockDevices).pinForSnapshot(volumeId, null, snapshotId);
            verify(blockDevices).snapshotVolume(volumeId, null, snapshotId, 2);
        }
    }

    @Test
    void aSnapshotTakenWithAHelperWithoutZstdHoldsNoData() throws Exception {
        when(blockDevices.copiesSnapshotData()).thenReturn(false);
        try (Ec2Client ec2 = client()) {
            String volumeId = createVolume(ec2, 1);
            String snapshotId = ec2.createSnapshot(r -> r.volumeId(volumeId)).snapshotId();

            assertEquals("completed", describeSnapshot(ec2, snapshotId).stateAsString());
            String restoredId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId))
                    .volumeId();
            assertEquals("available", ec2.describeVolumes(r -> r.volumeIds(restoredId)).volumes().getFirst()
                    .stateAsString());
            verify(blockDevices, never()).pinForSnapshot(anyString(), any(), anyString());
            verify(blockDevices, never()).snapshotVolume(anyString(), any(), anyString(), anyInt());
            verify(blockDevices, never()).restoreVolume(anyString(), anyString(), anyInt(), anyBoolean());
        }
    }

    @Test
    void aSnapshotWhoseCopyFailsIsInErrorWithTheReason() throws Exception {
        when(blockDevices.snapshotVolume(anyString(), any(), anyString(), anyInt())).thenReturn(false);
        try (Ec2Client ec2 = client()) {
            String snapshotId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();
            ec2Service.awaitEbsDataCopies();

            software.amazon.awssdk.services.ec2.model.Snapshot failed = describeSnapshot(ec2, snapshotId);
            assertEquals("error", failed.stateAsString());
            assertEquals("Floci could not copy the volume's data into the snapshot", failed.stateMessage());
        }
    }

    @Test
    void aSnapshotDeletedWhileItsCopyRunsHasItsDataDeletedOnceTheCopyEnds() throws Exception {
        CountDownLatch copying = holdSnapshotCopies();
        try (Ec2Client ec2 = client()) {
            String snapshotId;
            try {
                snapshotId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();
                ec2.deleteSnapshot(r -> r.snapshotId(snapshotId));
                verify(blockDevices).deleteSnapshotData(snapshotId);
            } finally {
                copying.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices, times(2)).deleteSnapshotData(snapshotId);
            assertTrue(ec2.describeSnapshots(r -> r.ownerIds("self")).snapshots().stream()
                    .noneMatch(snapshot -> snapshotId.equals(snapshot.snapshotId())));
        }
    }

    @Test
    void aSnapshotOfARootVolumeHoldsNoData() throws Exception {
        try (Ec2Client ec2 = client()) {
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)).instances().getFirst();
            try {
                String rootVolumeId = ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.instance-id")
                        .values(instance.instanceId()))).volumes().getFirst().volumeId();

                String snapshotId = ec2.createSnapshot(r -> r.volumeId(rootVolumeId)).snapshotId();
                ec2Service.awaitEbsDataCopies();

                assertEquals("completed", describeSnapshot(ec2, snapshotId).stateAsString());
                verify(blockDevices, never()).snapshotVolume(eq(rootVolumeId), any(), anyString(), anyInt());
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aSnapshotOfALaunchVolumeYetToGetItsDataCopiesTheSnapshotTheVolumeIsMadeFrom() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)
                    .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(sourceId))))
                    .instances().getFirst();
            try {
                String volumeId = ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.device")
                        .values("/dev/sdf"), f -> f.name("attachment.instance-id").values(instance.instanceId())))
                        .volumes().getFirst().volumeId();
                verify(blockDevices).pinForRestores(Map.of(volumeId, sourceId));

                String snapshotId = ec2.createSnapshot(r -> r.volumeId(volumeId)).snapshotId();
                ec2Service.awaitEbsDataCopies();

                verify(blockDevices).pinForSnapshot(volumeId, sourceId, snapshotId);
                verify(blockDevices).snapshotVolume(volumeId, sourceId, snapshotId, 1);

                // Grown once its data is in, not now: a file made now would keep the data out.
                ec2.modifyVolume(r -> r.volumeId(volumeId).size(2));
                verify(blockDevices, never()).resizeVolume(eq(volumeId), anyInt());
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aLaunchVolumeDeletedBeforeItsSnapshotDataWasPinnedLeavesNoPin() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            AtomicReference<String> deleted = new AtomicReference<>();
            // The volume is deleted between the launch storing it and pinning its data.
            doAnswer(invocation -> {
                Map<String, String> pins = invocation.getArgument(0);
                pins.keySet().forEach(volumeId -> {
                    ec2Service.deleteVolumeForTest(REGION, volumeId);
                    deleted.set(volumeId);
                });
                return true;
            }).when(blockDevices).pinForRestores(anyMap());
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)
                    .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(sourceId))))
                    .instances().getFirst();
            try {
                verify(blockDevices).deleteVolume(deleted.get());
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aLaunchVolumeAttachedElsewhereBeforeItsInstanceFirstStartsGetsItsSnapshotsDataFirst() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)
                    .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(sourceId))))
                    .instances().getFirst();
            Instance other = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)).instances().getFirst();
            try {
                String volumeId = ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.device")
                        .values("/dev/sdf"), f -> f.name("attachment.instance-id").values(instance.instanceId())))
                        .volumes().getFirst().volumeId();
                ec2.detachVolume(r -> r.volumeId(volumeId));
                await().atMost(Duration.ofSeconds(10)).until(() -> "available".equals(describeVolume(ec2, volumeId)
                        .stateAsString()));

                await().atMost(Duration.ofSeconds(30)).until(() -> "running".equals(ec2.describeInstances(r -> r
                        .instanceIds(other.instanceId())).reservations().getFirst().instances().getFirst()
                        .state().nameAsString()));
                ec2.attachVolume(r -> r.volumeId(volumeId).instanceId(other.instanceId()).device("/dev/sdg"));

                verify(blockDevices).restoreVolume(sourceId, volumeId, 1, true);
                // It holds its own data now: a snapshot of it reads its file, not the snapshot it was made from.
                String snapshotId = ec2.createSnapshot(r -> r.volumeId(volumeId)).snapshotId();
                ec2Service.awaitEbsDataCopies();
                verify(blockDevices).pinForSnapshot(volumeId, null, snapshotId);
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId(), other.instanceId()));
            }
        }
    }

    @Test
    void aSnapshotCannotBeDeletedBetweenAVolumeLookingItUpAndPinningItsData() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            Thread deleter = deleter(lastAccount(), snapshotId);
            // A DeleteSnapshot that arrives while the volume is being made waits until the data is pinned.
            doAnswer(invocation -> {
                deleter.start();
                ThreadStates.awaitBlockedIn(deleter, Ec2Service.class, "deleteSnapshot", Duration.ofSeconds(10));
                return true;
            }).when(blockDevices).pinForRestore(eq(snapshotId), anyString());

            String volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId))
                    .volumeId();
            deleter.join(Duration.ofSeconds(30));
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices).pinForRestore(snapshotId, volumeId);
            assertEquals("available", describeVolume(ec2, volumeId).stateAsString());
            assertTrue(ec2.describeSnapshots(r -> r.ownerIds("self")).snapshots().stream()
                    .noneMatch(snapshot -> snapshotId.equals(snapshot.snapshotId())));
        }
    }

    @Test
    void aLaunchVolumeWhoseCopyTheShutdownCutShortGetsItsDataAfterTheRestart() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            // The shutdown removes the helper while the copy runs, so the copy fails.
            when(blockDevices.restoreVolume(anyString(), anyString(), anyInt(), eq(true))).thenAnswer(invocation -> {
                ec2Service.beginShutdown();
                return false;
            });
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)
                    .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(sourceId))))
                    .instances().getFirst();
            String volumeId = ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.device")
                    .values("/dev/sdf"), f -> f.name("attachment.instance-id").values(instance.instanceId())))
                    .volumes().getFirst().volumeId();
            try {
                ec2Service.restoreLaunchVolumeDataForTest(lastAccount(), REGION, volumeId);
            } finally {
                ec2Service.endShutdownForTest();
            }
            try {
                verify(blockDevices, never()).resizeVolume(eq(volumeId), anyInt());
                when(blockDevices.restoreVolume(anyString(), anyString(), anyInt(), eq(true))).thenReturn(true);
                ec2Service.restoreLaunchVolumeDataForTest(lastAccount(), REGION, volumeId);

                verify(blockDevices, times(2)).restoreVolume(sourceId, volumeId, 1, true);
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aLaunchVolumeGrownBeforeItsCopyFailedIsStillGrown() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            when(blockDevices.restoreVolume(anyString(), anyString(), anyInt(), eq(true))).thenReturn(false);
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)
                    .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(sourceId))))
                    .instances().getFirst();
            try {
                String volumeId = ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.device")
                        .values("/dev/sdf"), f -> f.name("attachment.instance-id").values(instance.instanceId())))
                        .volumes().getFirst().volumeId();
                ec2.modifyVolume(r -> r.volumeId(volumeId).size(3));
                verify(blockDevices, never()).resizeVolume(eq(volumeId), anyInt());

                ec2Service.restoreLaunchVolumeDataForTest(lastAccount(), REGION, volumeId);

                verify(blockDevices).restoreVolume(sourceId, volumeId, 3, true);
                verify(blockDevices).resizeVolume(volumeId, 3);
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aVolumeFromASnapshotIsCreatingUntilTheSnapshotsDataIsCopiedIntoIt() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 2);
            CountDownLatch restoring = holdRestores();
            String volumeId;
            try {
                volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId).size(3))
                        .volumeId();
                assertEquals("creating", describeVolume(ec2, volumeId).stateAsString());
            } finally {
                restoring.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            assertEquals("available", describeVolume(ec2, volumeId).stateAsString());
            verify(blockDevices).pinForRestore(snapshotId, volumeId);
            verify(blockDevices).restoreVolume(snapshotId, volumeId, 3, false);
            verify(blockDevices, never()).createVolume(eq(volumeId), anyInt());
        }
    }

    /**
     * An AttachVolume of a volume CreateVolume has stored but whose copy has yet to start (its data is being pinned)
     * waits for that copy, rather than finding none and refusing the volume as creating.
     */
    @Test
    void aVolumeAttachedBeforeItsCopyStartsWaitsForIt() throws Exception {
        try (Ec2Client ec2 = client()) {
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)).instances().getFirst();
            try {
                String snapshotId = completedSnapshot(ec2, 1);
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals("running",
                        ec2.describeInstances(r -> r.instanceIds(instance.instanceId())).reservations().getFirst()
                                .instances().getFirst().state().nameAsString()));
                String account = lastAccount();
                CompletableFuture<String> attach = new CompletableFuture<>();
                doAnswer(invocation -> {
                    String volumeId = invocation.getArgument(1);
                    Thread attacher = new Thread(() -> attach.complete(RequestScopes.callAs(account, REGION,
                            () -> ec2Service.attachVolume(REGION, volumeId, instance.instanceId(), "/dev/xvdf"))
                            .getVolumeId()));
                    attacher.start();
                    ThreadStates.awaitWaitingIn(attacher, Ec2Service.class, "awaitVolumeRestore",
                            Duration.ofSeconds(10));
                    return true;
                }).when(blockDevices).pinForRestore(eq(snapshotId), anyString());

                String volumeId = ec2.createVolume(r -> r.availabilityZone(instance.placement().availabilityZone())
                        .snapshotId(snapshotId)).volumeId();

                assertEquals(volumeId, attach.get(30, TimeUnit.SECONDS));
                InOrder order = inOrder(blockDevices);
                order.verify(blockDevices).restoreVolume(snapshotId, volumeId, 1, false);
                order.verify(blockDevices).attachVolume(any(), any(), eq("/dev/xvdf"));
            } finally {
                ec2Service.awaitEbsDataCopies();
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aVolumeStillCreatingIsAttachedOnceItsDataIsCopied() throws Exception {
        try (Ec2Client ec2 = client()) {
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)).instances().getFirst();
            String snapshotId = completedSnapshot(ec2, 1);
            CountDownLatch restoring = holdRestores();
            try {
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals("running",
                        ec2.describeInstances(r -> r.instanceIds(instance.instanceId())).reservations().getFirst()
                                .instances().getFirst().state().nameAsString()));
                String volumeId = ec2.createVolume(r -> r.availabilityZone(instance.placement().availabilityZone())
                        .snapshotId(snapshotId)).volumeId();

                // Accepted, a dry run as well (measured); the device is made only once the data is in.
                Ec2Exception dryRun = assertThrows(Ec2Exception.class, () -> ec2.attachVolume(r -> r.dryRun(true)
                        .volumeId(volumeId).instanceId(instance.instanceId()).device("/dev/xvdf")));
                assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
                String account = lastAccount();
                CompletableFuture<String> attach = new CompletableFuture<>();
                Thread attacher = new Thread(() -> attach.complete(RequestScopes.callAs(account, REGION,
                        () -> ec2Service.attachVolume(REGION, volumeId, instance.instanceId(), "/dev/xvdf"))
                        .getVolumeId()));
                attacher.start();
                // The attach waits for the copy, which the held latch keeps running.
                ThreadStates.awaitWaitingIn(attacher, Ec2Service.class, "awaitVolumeRestore", Duration.ofSeconds(10));
                verify(blockDevices, never()).attachVolume(any(), any(), anyString());
                restoring.countDown();

                assertEquals(volumeId, attach.get(30, TimeUnit.SECONDS));
                InOrder order = inOrder(blockDevices);
                order.verify(blockDevices).restoreVolume(snapshotId, volumeId, 1, false);
                order.verify(blockDevices).attachVolume(any(), any(), eq("/dev/xvdf"));
                assertEquals("in-use", describeVolume(ec2, volumeId).stateAsString());
            } finally {
                restoring.countDown();
                ec2Service.awaitEbsDataCopies();
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aSnapshotOfAVolumeStillCreatingTakesTheDataOfTheSnapshotItIsMadeFrom() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            CountDownLatch restoring = holdRestores();
            String volumeId;
            String snapshotId;
            try {
                volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(sourceId)).volumeId();

                // Accepted, a dry run as well (the dry run measured).
                Ec2Exception dryRun = assertThrows(Ec2Exception.class,
                        () -> ec2.createSnapshot(r -> r.dryRun(true).volumeId(volumeId)));
                assertEquals("DryRunOperation", dryRun.awsErrorDetails().errorCode());
                snapshotId = ec2.createSnapshot(r -> r.volumeId(volumeId)).snapshotId();
            } finally {
                restoring.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices).pinForSnapshot(volumeId, sourceId, snapshotId);
            verify(blockDevices).snapshotVolume(volumeId, sourceId, snapshotId, 1);
            assertEquals("completed", describeSnapshot(ec2, snapshotId).stateAsString());
        }
    }

    @Test
    void aLaunchFromASnapshotStillPendingIsRefused() throws Exception {
        CountDownLatch copying = holdSnapshotCopies();
        try (Ec2Client ec2 = client()) {
            try {
                String snapshotId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();

                Ec2Exception refused = assertThrows(Ec2Exception.class, () -> ec2.runInstances(r -> r
                        .imageId("ami-1234567890abcdef0").instanceType("t3.micro").minCount(1).maxCount(1)
                        .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(snapshotId)))));
                assertEquals("IncorrectState", refused.awsErrorDetails().errorCode());
            } finally {
                copying.countDown();
            }
            ec2Service.awaitEbsDataCopies();
        }
    }

    @Test
    void aVolumeGrownWhileItWasCreatingIsGrownOnceItsDataIsCopied() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            CountDownLatch restoring = holdRestores();
            String volumeId;
            try {
                volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId)).volumeId();
                ec2.modifyVolume(r -> r.volumeId(volumeId).size(4));
            } finally {
                restoring.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices).restoreVolume(snapshotId, volumeId, 1, false);
            // Once the copy is in, not before: the copy would replace the file.
            verify(blockDevices, times(1)).resizeVolume(volumeId, 4);
            assertEquals(4, describeVolume(ec2, volumeId).size());
        }
    }

    @Test
    void aVolumeDeletedWhileItWasCreatingHasItsBackingFileDeletedOnceTheCopyEnds() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            CountDownLatch restoring = holdRestores();
            String volumeId;
            try {
                volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId)).volumeId();
                ec2.deleteVolume(r -> r.volumeId(volumeId));
                verify(blockDevices).deleteVolume(volumeId);
            } finally {
                restoring.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices, times(2)).deleteVolume(volumeId);
        }
    }

    @Test
    void aVolumeFromASnapshotWhoseCopyFailsIsInError() throws Exception {
        when(blockDevices.restoreVolume(anyString(), anyString(), anyInt(), anyBoolean())).thenReturn(false);
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            String volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId))
                    .volumeId();
            ec2Service.awaitEbsDataCopies();

            assertEquals("error", describeVolume(ec2, volumeId).stateAsString());
        }
    }

    @Test
    void aSnapshotStillPendingIsNotTheSourceOfAVolume() throws Exception {
        CountDownLatch copying = holdSnapshotCopies();
        try (Ec2Client ec2 = client()) {
            try {
                String snapshotId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();

                // Measured, a dry run included.
                for (boolean dryRun : List.of(true, false)) {
                    Ec2Exception volume = assertThrows(Ec2Exception.class, () -> ec2.createVolume(r -> r
                            .dryRun(dryRun).availabilityZone(REGION + "a").snapshotId(snapshotId)));
                    assertEquals("IncorrectState", volume.awsErrorDetails().errorCode());
                    assertEquals("Snapshot is in invalid state - pending", volume.awsErrorDetails().errorMessage());
                }
            } finally {
                copying.countDown();
            }
            ec2Service.awaitEbsDataCopies();
        }
    }

    @Test
    void aCopyOfASnapshotStillPendingGetsItsDataOnceTheSourceIsComplete() throws Exception {
        CountDownLatch copying = holdSnapshotCopies();
        try (Ec2Client ec2 = client()) {
            String sourceId;
            String copyId;
            try {
                sourceId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 2))).snapshotId();

                // Accepted, a dry run as well (measured).
                copySnapshot(lastAccount(), sourceId, true).then().statusCode(412)
                        .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
                copyId = copySnapshot(lastAccount(), sourceId).then().statusCode(200)
                        .extract().xmlPath().getString("CopySnapshotResponse.snapshotId");
                try (Ec2Client copies = client(lastAccount(), COPY_REGION)) {
                    assertEquals("pending", describeSnapshot(copies, copyId).stateAsString());
                }
                verify(blockDevices, never()).copySnapshotData(anyString(), anyString(), anyInt());
            } finally {
                copying.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices).copySnapshotData(sourceId, copyId, 2);
            try (Ec2Client copies = client(lastAccount(), COPY_REGION)) {
                assertEquals("completed", describeSnapshot(copies, copyId).stateAsString());
            }
        }
    }

    @Test
    void aCopyOfASnapshotWhoseOwnCopyFailsIsInError() throws Exception {
        CountDownLatch copying = new CountDownLatch(1);
        when(blockDevices.snapshotVolume(anyString(), any(), anyString(), anyInt())).thenAnswer(invocation -> {
            copying.await(60, TimeUnit.SECONDS);
            return false;
        });
        try (Ec2Client ec2 = client()) {
            String sourceId;
            String copyId;
            try {
                sourceId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();
                copyId = copySnapshot(lastAccount(), sourceId).then().statusCode(200)
                        .extract().xmlPath().getString("CopySnapshotResponse.snapshotId");
            } finally {
                copying.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices, never()).copySnapshotData(anyString(), anyString(), anyInt());
            try (Ec2Client copies = client(lastAccount(), COPY_REGION)) {
                software.amazon.awssdk.services.ec2.model.Snapshot failed = describeSnapshot(copies, copyId);
                assertEquals("error", failed.stateAsString());
                assertEquals("Floci could not copy the data of snapshot " + sourceId, failed.stateMessage());
            }
        }
    }

    @Test
    void aCopyOfASnapshotHoldsItsData() throws Exception {
        String account = nextAccount();
        try (Ec2Client ec2 = client(account, Region.US_EAST_1); Ec2Client elsewhere = client(account, COPY_REGION)) {
            String sourceId = completedSnapshot(ec2, 3);

            String copyId = copySnapshot(account, sourceId).then().statusCode(200)
                    .extract().xmlPath().getString("CopySnapshotResponse.snapshotId");

            verify(blockDevices).linkSnapshotData(sourceId, copyId);
            String volumeId = elsewhere.createVolume(r -> r.availabilityZone(COPY_REGION.id() + "a")
                    .snapshotId(copyId)).volumeId();
            ec2Service.awaitEbsDataCopies();
            verify(blockDevices).restoreVolume(copyId, volumeId, 3, false);
        }
    }

    @Test
    void deregisteringAnImageWithItsSnapshotsDeletesTheirData() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            String imageId = ec2.registerImage(r -> r.name("snapshot-data-" + snapshotId).rootDeviceName("/dev/xvda")
                    .blockDeviceMappings(m -> m.deviceName("/dev/xvda").ebs(ebs -> ebs.snapshotId(snapshotId))))
                    .imageId();

            ec2.deregisterImage(r -> r.imageId(imageId).deleteAssociatedSnapshots(true));

            verify(blockDevices).deleteSnapshotData(snapshotId);
        }
    }

    /** The block device manager keeps their files for the next reset, since their records are gone. */
    @Test
    void aVolumeAndASnapshotDeletedWhileDockerIsAwayAreHandedOn() throws Exception {
        try (Ec2Client ec2 = client()) {
            String volumeId = createVolume(ec2, 1);
            String snapshotId = completedSnapshot(ec2, 1);
            when(blockDevices.isAvailable()).thenReturn(false);
            when(blockDevices.deleteVolume(anyString())).thenReturn(false);

            ec2.deleteVolume(r -> r.volumeId(volumeId));
            ec2.deleteSnapshot(r -> r.snapshotId(snapshotId));

            verify(blockDevices).deleteVolume(volumeId);
            verify(blockDevices).deleteSnapshotData(snapshotId);
        }
    }

    /**
     * A restart holds the snapshot files volumes still wait for again, the holds being in memory: the file of a snapshot
     * deleted before the restart goes once its volume has read it, and one whose snapshot is kept stays.
     */
    @Test
    void aRestartDeletesTheFileOfASnapshotDeletedWhileAVolumeWaitedForIt() throws Exception {
        String region = "ap-southeast-5";
        Snapshot kept = new Snapshot();
        kept.setSnapshotId("snap-0" + Long.toHexString(System.nanoTime()));
        kept.setVolumeId("vol-0123456789abcdef0");
        kept.setVolumeSize(1);
        kept.setState("completed");
        kept.setProgress("100%");
        kept.setHoldsData(true);
        kept.setStartTime(Instant.now());
        kept.setRegion(region);
        ec2Service.putSnapshotForTest(kept);
        String deletedId = "snap-0" + Long.toHexString(System.nanoTime() + 1);
        Volume fromDeleted = creatingVolume(region, deletedId);
        Volume fromKept = creatingVolume(region, kept.getSnapshotId());

        ec2Service.settleInterruptedEbsDataCopies();
        ec2Service.awaitEbsDataCopies();

        InOrder order = inOrder(blockDevices);
        order.verify(blockDevices).restoreVolume(deletedId, fromDeleted.getVolumeId(), 1, false);
        order.verify(blockDevices).deleteSnapshotData(deletedId);
        verify(blockDevices).restoreVolume(kept.getSnapshotId(), fromKept.getVolumeId(), 1, false);
        verify(blockDevices, never()).deleteSnapshotData(kept.getSnapshotId());
    }

    private Volume creatingVolume(String region, String snapshotId) {
        Volume volume = new Volume();
        volume.setVolumeId("vol-0" + Long.toHexString(System.nanoTime()));
        volume.setSize(1);
        volume.setState("creating");
        volume.setRestoreSnapshotId(snapshotId);
        volume.setRegion(region);
        volume.setAvailabilityZone(region + "a");
        ec2Service.putVolumeForTest(volume);
        return volume;
    }

    @Test
    void aRestartFailsTheSnapshotsStillPendingAndRestartsTheVolumesStillCreating() throws Exception {
        String region = "ap-southeast-5";
        Snapshot pending = new Snapshot();
        pending.setSnapshotId("snap-0" + Long.toHexString(System.nanoTime()));
        pending.setVolumeId("vol-0123456789abcdef0");
        pending.setVolumeSize(1);
        pending.setState("pending");
        pending.setProgress("0%");
        pending.setHoldsData(true);
        pending.setStartTime(Instant.now());
        pending.setRegion(region);
        ec2Service.putSnapshotForTest(pending);
        Volume creating = new Volume();
        creating.setVolumeId("vol-0" + Long.toHexString(System.nanoTime()));
        creating.setSize(2);
        creating.setState("creating");
        creating.setRestoreSnapshotId("snap-0aaaaaaaaaaaaaaaa");
        creating.setRegion(region);
        creating.setAvailabilityZone(region + "a");
        ec2Service.putVolumeForTest(creating);

        ec2Service.settleInterruptedEbsDataCopies();
        ec2Service.awaitEbsDataCopies();

        Snapshot failed = ec2Service.requireVolumeSnapshot(region, pending.getSnapshotId(), null);
        assertEquals("error", failed.getState());
        assertEquals("Floci stopped before the volume's data was copied into the snapshot", failed.getStateMessage());
        verify(blockDevices).deleteSnapshotData(pending.getSnapshotId());
        verify(blockDevices).restoreVolume("snap-0aaaaaaaaaaaaaaaa", creating.getVolumeId(), 2, false);
        Volume restored = ec2Service.describeVolumes(region, List.of(creating.getVolumeId()), Map.of()).getFirst();
        assertEquals("available", restored.getState());
        assertNull(restored.getRestoreSnapshotId());
    }

    /** A copy whose helper exec throws ends its snapshot in error, rather than pending until a restart. */
    @Test
    void aSnapshotWhoseCopyThrowsIsInError() throws Exception {
        when(blockDevices.snapshotVolume(anyString(), any(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("exec failed"));
        try (Ec2Client ec2 = client()) {
            String snapshotId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();
            ec2Service.awaitEbsDataCopies();

            software.amazon.awssdk.services.ec2.model.Snapshot failed = describeSnapshot(ec2, snapshotId);
            assertEquals("error", failed.stateAsString());
            assertEquals("Floci could not copy the volume's data into the snapshot", failed.stateMessage());
        }
    }

    /** As above for a volume made from a snapshot, which ends in error rather than creating until a restart. */
    @Test
    void aVolumeWhoseCopyThrowsIsInError() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            when(blockDevices.restoreVolume(anyString(), anyString(), anyInt(), eq(false)))
                    .thenThrow(new IllegalStateException("exec failed"));

            String volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId))
                    .volumeId();
            ec2Service.awaitEbsDataCopies();

            assertEquals("error", describeVolume(ec2, volumeId).stateAsString());
        }
    }

    /**
     * A snapshot whose source could not be pinned (storage that allows no hard link) fails at once: a DeleteVolume
     * before its copy started would otherwise leave the copy nothing to read, and it would record zeros.
     */
    @Test
    void aSnapshotWhoseDataCannotBeHeldFailsAtOnce() throws Exception {
        when(blockDevices.pinForSnapshot(anyString(), any(), anyString())).thenReturn(false);
        try (Ec2Client ec2 = client()) {
            String snapshotId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();

            software.amazon.awssdk.services.ec2.model.Snapshot failed = describeSnapshot(ec2, snapshotId);
            assertEquals("error", failed.stateAsString());
            assertEquals("Floci could not hold the volume's data for the snapshot", failed.stateMessage());
            ec2Service.awaitEbsDataCopies();
            verify(blockDevices, never()).snapshotVolume(anyString(), any(), anyString(), anyInt());
        }
    }

    /**
     * A CopySnapshot of a snapshot CreateSnapshot has stored but not yet started copying into (its pin is being made)
     * waits for that copy, rather than finding none, reading the source still pending and failing.
     */
    @Test
    void aCopyOfASnapshotAskedForBeforeItsCopyStartedGetsItsData() throws Exception {
        String account = nextAccount();
        String[] copyId = new String[1];
        doAnswer(invocation -> {
            copyId[0] = copySnapshot(account, invocation.getArgument(2)).then().statusCode(200)
                    .extract().xmlPath().getString("CopySnapshotResponse.snapshotId");
            return true;
        }).when(blockDevices).pinForSnapshot(anyString(), any(), anyString());
        try (Ec2Client ec2 = client(account, Region.US_EAST_1); Ec2Client elsewhere = client(account, COPY_REGION)) {
            String sourceId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();
            ec2Service.awaitEbsDataCopies();

            assertEquals("completed", describeSnapshot(elsewhere, copyId[0]).stateAsString());
            InOrder order = inOrder(blockDevices);
            order.verify(blockDevices).snapshotVolume(anyString(), any(), eq(sourceId), eq(1));
            order.verify(blockDevices).copySnapshotData(sourceId, copyId[0], 1);
            order.verify(blockDevices).snapshotCopyEnded(copyId[0]);
        }
    }

    /** A DeleteSnapshot that arrives while CopySnapshot links the source's file waits until it is linked. */
    @Test
    void aSnapshotCannotBeDeletedWhileACopyLinksItsData() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            Thread deleter = deleter(lastAccount(), sourceId);
            doAnswer(invocation -> {
                deleter.start();
                ThreadStates.awaitBlockedIn(deleter, Ec2Service.class, "deleteSnapshot", Duration.ofSeconds(10));
                return true;
            }).when(blockDevices).linkSnapshotData(eq(sourceId), anyString());

            copySnapshot(lastAccount(), sourceId).then().statusCode(200);
            deleter.join(Duration.ofSeconds(30));

            InOrder order = inOrder(blockDevices);
            order.verify(blockDevices).linkSnapshotData(eq(sourceId), anyString());
            order.verify(blockDevices).deleteSnapshotData(sourceId);
            verify(blockDevices, never()).copySnapshotData(anyString(), anyString(), anyInt());
        }
    }

    /**
     * Where the storage allows no hard link, CopySnapshot copies the source's file once the image lock is released: a
     * DeleteSnapshot of the source meanwhile does not wait for the copy, and leaves the file to it to delete.
     */
    @Test
    void aCopyWithoutAHardLinkCopiesOutsideTheImageLock() throws Exception {
        String account = nextAccount();
        try (Ec2Client ec2 = client(account, Region.US_EAST_1); Ec2Client elsewhere = client(account, COPY_REGION)) {
            String sourceId = completedSnapshot(ec2, 1);
            when(blockDevices.linkSnapshotData(eq(sourceId), anyString())).thenReturn(false);
            Thread deleter = deleter(account, sourceId);
            doAnswer(invocation -> {
                deleter.start();
                deleter.join(Duration.ofSeconds(10));
                assertFalse(deleter.isAlive());
                verify(blockDevices, never()).deleteSnapshotData(sourceId);
                return true;
            }).when(blockDevices).copySnapshotData(eq(sourceId), anyString(), anyInt());

            String copyId = copySnapshot(account, sourceId).then().statusCode(200)
                    .extract().xmlPath().getString("CopySnapshotResponse.snapshotId");

            assertEquals("completed", describeSnapshot(elsewhere, copyId).stateAsString());
            InOrder order = inOrder(blockDevices);
            order.verify(blockDevices).copySnapshotData(sourceId, copyId, 1);
            order.verify(blockDevices).deleteSnapshotData(sourceId);
        }
    }

    /**
     * CopySnapshot starts the helper container, which can mean building its image, before it takes the lock
     * DeleteSnapshot takes: a DeleteSnapshot of another snapshot meanwhile does not wait for it.
     */
    @Test
    void aCopyStartsTheHelperOutsideTheImageLock() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            String otherId = completedSnapshot(ec2, 1);
            Thread deleter = deleter(lastAccount(), otherId);
            doAnswer(invocation -> {
                deleter.start();
                deleter.join(Duration.ofSeconds(10));
                return null;
            }).when(blockDevices).prepareHelper();

            copySnapshot(lastAccount(), sourceId).then().statusCode(200);

            assertFalse(deleter.isAlive());
            verify(blockDevices).deleteSnapshotData(otherId);
            InOrder order = inOrder(blockDevices);
            order.verify(blockDevices).prepareHelper();
            order.verify(blockDevices).linkSnapshotData(eq(sourceId), anyString());
        }
    }

    /**
     * Where the storage allows no pin, a volume made from a snapshot holds the snapshot's file until its copy has read
     * it: a DeleteSnapshot while the copy waits its turn leaves the file to the copy, which deletes it once done.
     */
    @Test
    void aVolumeMadeWithoutAPinHoldsItsSnapshotsFileUntilItsCopyReadsIt() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            when(blockDevices.pinForRestore(eq(snapshotId), anyString())).thenReturn(false);
            CountDownLatch restoring = holdRestores();
            String volumeId;
            try {
                volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId)).volumeId();
                ec2.deleteSnapshot(r -> r.snapshotId(snapshotId));
                verify(blockDevices, never()).deleteSnapshotData(snapshotId);
            } finally {
                restoring.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            assertEquals("available", describeVolume(ec2, volumeId).stateAsString());
            InOrder order = inOrder(blockDevices);
            order.verify(blockDevices).restoreVolume(snapshotId, volumeId, 1, false);
            order.verify(blockDevices).deleteSnapshotData(snapshotId);
        }
    }

    /** A DeleteVolume whose file cannot be deleted keeps the volume, and with it the volume's hold on the file. */
    @Test
    void aVolumeWhoseFileCouldNotBeDeletedKeepsItsHold() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            when(blockDevices.pinForRestore(eq(snapshotId), anyString())).thenReturn(false);
            CountDownLatch restoring = holdRestores();
            String volumeId;
            try {
                volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId)).volumeId();
                when(blockDevices.deleteVolume(volumeId)).thenReturn(false);
                Ec2Exception refused = assertThrows(Ec2Exception.class,
                        () -> ec2.deleteVolume(r -> r.volumeId(volumeId)));
                assertEquals(500, refused.statusCode());
                ec2.deleteSnapshot(r -> r.snapshotId(snapshotId));
                verify(blockDevices, never()).deleteSnapshotData(snapshotId);
            } finally {
                restoring.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            InOrder order = inOrder(blockDevices);
            order.verify(blockDevices).restoreVolume(snapshotId, volumeId, 1, false);
            order.verify(blockDevices).deleteSnapshotData(snapshotId);
        }
    }

    /**
     * A copy the shutdown cut short keeps its hold: the snapshot deleted meanwhile keeps its file for the copy the
     * restart starts again.
     */
    @Test
    void aVolumeWhoseCopyTheShutdownCutShortKeepsItsHold() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            when(blockDevices.pinForRestore(eq(snapshotId), anyString())).thenReturn(false);
            String account = lastAccount();
            when(blockDevices.restoreVolume(eq(snapshotId), anyString(), anyInt(), eq(false))).thenAnswer(invocation -> {
                RequestScopes.runAs(account, REGION, () -> ec2Service.deleteSnapshot(REGION, snapshotId, false));
                ec2Service.beginShutdown();
                return false;
            });
            try {
                String volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId))
                        .volumeId();
                ec2Service.awaitEbsDataCopies();

                verify(blockDevices).restoreVolume(snapshotId, volumeId, 1, false);
                verify(blockDevices, never()).deleteSnapshotData(snapshotId);
            } finally {
                ec2Service.endShutdownForTest();
            }
        }
    }

    /**
     * As above for a launch volume, whose copy runs when its instance starts; one deleted before then ends its hold, so
     * the snapshot's file goes with the last of them.
     */
    @Test
    void aLaunchVolumeMadeWithoutAPinHoldsItsSnapshotsFileUntilItsCopyReadsIt() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            when(blockDevices.pinForRestores(anyMap())).thenReturn(false);
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)
                    .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(snapshotId)
                                    .deleteOnTermination(false)),
                            m -> m.deviceName("/dev/sdg").ebs(ebs -> ebs.snapshotId(snapshotId)
                                    .deleteOnTermination(true))))
                    .instances().getFirst();
            try {
                String restoredId = attachedVolume(ec2, instance, "/dev/sdf");
                String deletedId = attachedVolume(ec2, instance, "/dev/sdg");
                ec2.deleteSnapshot(r -> r.snapshotId(snapshotId));
                verify(blockDevices, never()).deleteSnapshotData(snapshotId);

                ec2Service.restoreLaunchVolumeDataForTest(lastAccount(), REGION, restoredId);
                verify(blockDevices, never()).deleteSnapshotData(snapshotId);
                // Terminating the instance deletes the volume never restored, its DeleteOnTermination set.
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));

                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                    InOrder order = inOrder(blockDevices);
                    order.verify(blockDevices).restoreVolume(snapshotId, restoredId, 1, true);
                    order.verify(blockDevices).deleteVolume(deletedId);
                    order.verify(blockDevices).deleteSnapshotData(snapshotId);
                });
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    /**
     * A launch volume's copy a reset cut short settles nothing once it ends: the reset removed the helper and the
     * volume, and a cleanup would start the helper again.
     */
    @Test
    void aLaunchVolumeCopyAResetCutShortSettlesNothing() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            when(blockDevices.restoreVolume(eq(sourceId), anyString(), anyInt(), eq(true))).thenAnswer(invocation -> {
                // The reset: its teardown first, then the store it clears.
                ec2Service.stopManagedContainers();
                ec2Service.deleteVolumeForTest(REGION, invocation.getArgument(1));
                return false;
            });
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)
                    .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(sourceId))))
                    .instances().getFirst();
            try {
                String volumeId = attachedVolume(ec2, instance, "/dev/sdf");

                ec2Service.restoreLaunchVolumeDataForTest(lastAccount(), REGION, volumeId);

                verify(blockDevices).restoreVolume(sourceId, volumeId, 1, true);
                verify(blockDevices, never()).deleteVolume(volumeId);
                verify(blockDevices, never()).resizeVolume(eq(volumeId), anyInt());
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    /**
     * A launch volume grown while its copy runs is grown once the copy ends. In memory mode its record is the object
     * the copy was started with, so the size it was copied at is what tells.
     */
    @Test
    void aLaunchVolumeGrownWhileItsCopyRunsIsGrownOnceItEnds() throws Exception {
        try (Ec2Client ec2 = client()) {
            String sourceId = completedSnapshot(ec2, 1);
            when(blockDevices.restoreVolume(eq(sourceId), anyString(), anyInt(), eq(true))).thenAnswer(invocation -> {
                String volumeId = invocation.getArgument(1);
                ec2.modifyVolume(r -> r.volumeId(volumeId).size(3));
                return true;
            });
            Instance instance = ec2.runInstances(r -> r.imageId("ami-1234567890abcdef0").instanceType("t3.micro")
                    .minCount(1).maxCount(1)
                    .blockDeviceMappings(m -> m.deviceName("/dev/sdf").ebs(ebs -> ebs.snapshotId(sourceId))))
                    .instances().getFirst();
            try {
                String volumeId = ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.device")
                        .values("/dev/sdf"), f -> f.name("attachment.instance-id").values(instance.instanceId())))
                        .volumes().getFirst().volumeId();

                ec2Service.restoreLaunchVolumeDataForTest(lastAccount(), REGION, volumeId);

                verify(blockDevices).restoreVolume(sourceId, volumeId, 1, true);
                verify(blockDevices).resizeVolume(volumeId, 3);
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    /** A volume grown while it was creating whose file then cannot be grown ends in error, not at a size it lacks. */
    @Test
    void aVolumeGrownWhileItWasCreatingWhoseFileCannotBeGrownIsInError() throws Exception {
        try (Ec2Client ec2 = client()) {
            String snapshotId = completedSnapshot(ec2, 1);
            when(blockDevices.resizeVolume(anyString(), anyInt())).thenReturn(false);
            CountDownLatch restoring = holdRestores();
            String volumeId;
            try {
                volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId)).volumeId();
                ec2.modifyVolume(r -> r.volumeId(volumeId).size(4));
            } finally {
                restoring.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices).resizeVolume(volumeId, 4);
            assertEquals("error", describeVolume(ec2, volumeId).stateAsString());
        }
    }

    /**
     * A reset cuts short the copies started before it: one running records nothing once it ends, and one queued does
     * not run, so neither writes into the state the reset left.
     */
    @Test
    void copiesStartedBeforeAResetNeitherRunNorRecordTheirEnd() throws Exception {
        CountDownLatch copying = holdSnapshotCopies();
        try (Ec2Client ec2 = client()) {
            List<String> snapshotIds = new ArrayList<>();
            try {
                // Two copies run, one per worker, and the third waits for one of them.
                for (int i = 0; i < 3; i++) {
                    String volumeId = createVolume(ec2, 1);
                    snapshotIds.add(ec2.createSnapshot(r -> r.volumeId(volumeId)).snapshotId());
                }
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> verify(blockDevices, times(2))
                        .snapshotVolume(anyString(), any(), anyString(), anyInt()));
                ec2Service.stopManagedContainers();
            } finally {
                copying.countDown();
            }
            ec2Service.awaitEbsDataCopies();

            verify(blockDevices, times(2)).snapshotVolume(anyString(), any(), anyString(), anyInt());
            for (String snapshotId : snapshotIds) {
                assertEquals("pending", describeSnapshot(ec2, snapshotId).stateAsString());
            }
        }
    }

    /** CreateVolume from a snapshot makes the volume's file once the image lock is released: no DeleteSnapshot waits. */
    @Test
    void aVolumeFromASnapshotGetsItsFileOutsideTheImageLock() throws Exception {
        when(blockDevices.copiesSnapshotData()).thenReturn(false);
        try (Ec2Client ec2 = client()) {
            String snapshotId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();
            String otherId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, 1))).snapshotId();
            CompletableFuture<?>[] delete = new CompletableFuture<?>[1];
            doAnswer(invocation -> {
                delete[0] = CompletableFuture.runAsync(() -> ec2.deleteSnapshot(r -> r.snapshotId(otherId)));
                delete[0].get(10, TimeUnit.SECONDS);
                return null;
            }).when(blockDevices).createVolume(anyString(), anyInt());

            String volumeId = ec2.createVolume(r -> r.availabilityZone(REGION + "a").snapshotId(snapshotId))
                    .volumeId();

            verify(blockDevices).createVolume(volumeId, 1);
            assertTrue(delete[0].isDone());
        }
    }

    /** A thread, not started, that deletes {@code snapshotId} straight through the service, for a test to watch. */
    private Thread deleter(String account, String snapshotId) {
        return new Thread(() -> RequestScopes.runAs(account, REGION,
                () -> ec2Service.deleteSnapshot(REGION, snapshotId, false)), "delete-" + snapshotId);
    }

    private CountDownLatch holdSnapshotCopies() {
        return holdCopies(() -> blockDevices.snapshotVolume(anyString(), any(), anyString(), anyInt()));
    }

    private CountDownLatch holdRestores() {
        return holdCopies(() -> blockDevices.restoreVolume(anyString(), anyString(), anyInt(), anyBoolean()));
    }

    /** Makes the copy {@code call} stubs wait, succeeding, until the returned latch is counted down. */
    private CountDownLatch holdCopies(Supplier<Boolean> call) {
        CountDownLatch release = new CountDownLatch(1);
        when(call.get()).thenAnswer(invocation -> release.await(60, TimeUnit.SECONDS));
        return release;
    }

    private String completedSnapshot(Ec2Client ec2, int size) throws Exception {
        String snapshotId = ec2.createSnapshot(r -> r.volumeId(createVolume(ec2, size))).snapshotId();
        ec2Service.awaitEbsDataCopies();
        assertEquals("completed", describeSnapshot(ec2, snapshotId).stateAsString());
        return snapshotId;
    }

    private static Ec2Client client() {
        return client(nextAccount(), Region.US_EAST_1);
    }

    private static Ec2Client client(String account, Region region) {
        return AwsTestClients.create(Ec2Client.builder().overrideConfiguration(c -> c
                .retryStrategy(s -> s.maxAttempts(1))), account, region);
    }

    private static String nextAccount() {
        return Long.toString(ACCOUNTS.incrementAndGet());
    }

    private static String lastAccount() {
        return Long.toString(ACCOUNTS.get());
    }

    /**
     * CopySnapshot into {@link #COPY_REGION} as a raw request: the SDK presigns a cross-Region copy against the source
     * Region's endpoint, which it cannot derive from a localhost endpoint override.
     */
    private static Response copySnapshot(String account, String sourceSnapshotId) {
        return copySnapshot(account, sourceSnapshotId, false);
    }

    private static Response copySnapshot(String account, String sourceSnapshotId, boolean dryRun) {
        return Ec2Requests.ec2("CopySnapshot", account, COPY_REGION.id())
                .formParam("SourceRegion", REGION)
                .formParam("SourceSnapshotId", sourceSnapshotId)
                .formParam("DryRun", String.valueOf(dryRun))
                .post("/");
    }

    private static String createVolume(Ec2Client ec2, int size) {
        return ec2.createVolume(r -> r.availabilityZone(REGION + "a").size(size)).volumeId();
    }

    private static String attachedVolume(Ec2Client ec2, Instance instance, String device) {
        return ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.device").values(device),
                f -> f.name("attachment.instance-id").values(instance.instanceId()))).volumes().getFirst().volumeId();
    }

    private static software.amazon.awssdk.services.ec2.model.Snapshot describeSnapshot(Ec2Client ec2,
                                                                                       String snapshotId) {
        return ec2.describeSnapshots(r -> r.snapshotIds(snapshotId)).snapshots().getFirst();
    }

    private static software.amazon.awssdk.services.ec2.model.Volume describeVolume(Ec2Client ec2, String volumeId) {
        return ec2.describeVolumes(r -> r.volumeIds(volumeId)).volumes().getFirst();
    }
}
