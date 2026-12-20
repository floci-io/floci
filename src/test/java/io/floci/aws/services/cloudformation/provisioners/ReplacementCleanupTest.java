package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.FlowLogService;
import io.floci.aws.services.kms.KmsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/** The cleanup record's orphan handling in isolation: what a provisioner records and what the engine's merge carries. */
class ReplacementCleanupTest {

    private static StackResource resource(String physicalId) {
        StackResource r = new StackResource();
        r.setLogicalId("Subnet");
        r.setResourceType("AWS::EC2::Subnet");
        r.setPhysicalId(physicalId);
        r.setAttributes(new HashMap<>());
        return r;
    }

    @Test
    void anOrphanIsOwedADeleteAndLeavesTheRecordOnceDeleted() {
        StackResource r = resource("subnet-prior");
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.recordOrphan(r, "subnet-replacement", "AWS::EC2::Subnet", "us-east-1");

        assertTrue(ReplacementCleanup.hasReplacement(r));
        assertEquals("subnet-replacement", ReplacementCleanup.cleanupPhysicalId(r));
        UpdateCleanupResult result = ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(type + ":" + id + ":" + region));
        assertEquals(List.of("AWS::EC2::Subnet:subnet-replacement:us-east-1"), deleted);
        assertTrue(result.complete());
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "AWS::KMS::Key, 11111111-2222-4333-8444-555555555555",
        "AWS::EC2::FlowLog, fl-0123456789abcdef0",
        "AWS::EC2::SecurityGroup, sg-0123456789abcdef0"
    })
    void committedUpdateDeletesTheOrphanFromAFailedUpdate(String type, String orphanId) {
        KmsService kms = mock(KmsService.class);
        FlowLogService flowLogs = mock(FlowLogService.class);
        Ec2Service ec2 = mock(Ec2Service.class);
        CfnResourceProvisioner provisioner = switch (type) {
            case "AWS::KMS::Key" -> new KmsCfnProvisioner(kms);
            case "AWS::EC2::FlowLog" -> new Ec2FlowLogCfnProvisioner(flowLogs, ec2);
            case "AWS::EC2::SecurityGroup" -> new Ec2SecurityGroupCfnProvisioner(ec2);
            default -> throw new AssertionError(type);
        };
        StackResource restored = new StackResource();
        restored.setResourceType(type);
        restored.setPhysicalId("live-id");
        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(restored));
        verifyNoInteractions(kms, flowLogs, ec2);

        StackResource attempted = new StackResource();
        attempted.setLogicalId("Resource");
        attempted.setResourceType(type);
        attempted.setPhysicalId(orphanId);
        String region = "eu-west-2";
        ProvisionContext ctx = new ProvisionContext(null, region, "000000000000", "stack", restored.getPhysicalId());
        assertThrows(IllegalStateException.class, () -> CfnRollback.guarded(attempted, ctx, true,
                () -> { throw new IllegalStateException("Replacement delete failed"); },
                () -> { },
                () -> { throw new IllegalStateException("Update failed"); }));
        ReplacementCleanup.mergeDisplaced(restored, attempted);

        assertEquals(new UpdateCleanupResult(true, true, orphanId, 0, null), provisioner.completeUpdate(restored),
                "Committed cleanup for " + type);
        switch (type) {
            case "AWS::KMS::Key" -> verify(kms).scheduleKeyDeletion(orphanId, 7, region);
            case "AWS::EC2::FlowLog" -> verify(flowLogs).deleteFlowLogs(region, List.of(orphanId));
            case "AWS::EC2::SecurityGroup" -> verify(ec2).deleteSecurityGroup(region, orphanId);
            default -> throw new AssertionError(type);
        }
        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(restored));
        verifyNoMoreInteractions(kms, flowLogs, ec2);
    }

    @Test
    void anOrphanIsNeverRetained() {
        StackResource r = resource("subnet-prior");
        r.setUpdateReplacePolicy("Retain");

        ReplacementCleanup.recordOrphan(r, "subnet-replacement", "AWS::EC2::Subnet", "us-east-1");

        assertEquals("subnet-replacement", ReplacementCleanup.cleanupPhysicalId(r), "Retain keeps what a committed replacement displaced, not a failed update's leftovers");
    }

    @Test
    void aDispatcherStubIsNeverOwedADelete() {
        StackResource r = resource("subnet-replacement");
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet"));

        String announced = ReplacementCleanup.cleanupPhysicalId(r);
        ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id));

        assertEquals(List.of(), deleted, "a stub created nothing, so its id may name an entity the stack never owned");
        assertNull(announced);
    }

    @Test
    void aStubCarryingOnlyInternalAttributesBesideItsArnIsStillNeverOwedADelete() {
        StackResource r = resource("subnet-replacement");

        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet",
                CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true"));

        assertNull(ReplacementCleanup.cleanupPhysicalId(r));
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    /**
     * An older Floci migrated a stub without dropping the stub's Arn, so a real resource can still
     * carry it beside its own attributes. It names a real entity, so a rename owes its delete.
     */
    @Test
    void aRealResourceThatStillCarriesAStubArnIsOwedItsDelete() {
        StackResource r = resource("DashTwo");
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.record(r, new ProvisionContext(null, "us-east-1", "000000000000", "stack", "Dashboard-1a2b3c4d"),
                Map.of("Arn", "arn:aws:stub:::Dashboard", "FlociDashboardNameMode", "generated"));

        assertEquals("Dashboard-1a2b3c4d", ReplacementCleanup.cleanupPhysicalId(r));
        ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id));
        assertEquals(List.of("Dashboard-1a2b3c4d"), deleted);
    }

    /**
     * A group attachment keeps its state in internal attributes only, so one an older Floci migrated
     * from a stub carries nothing else beside the stub Arn. Its id is not a stub's, so a replacement
     * owes its delete.
     */
    @Test
    void aMigratedResourceWithOnlyInternalAttributesBesideAStubArnIsOwedItsDelete() {
        StackResource r = resource("pool|group|other-user");
        r.setLogicalId("Membership");
        r.setResourceType("AWS::Cognito::UserPoolUserToGroupAttachment");

        ReplacementCleanup.record(r, new ProvisionContext(null, "us-east-1", "000000000000", "stack", "pool|group|user"),
                Map.of("Arn", CfnResourceDispatcher.stubArn("us-east-1", "Membership"),
                        "__FlociCognitoMemberships", "{\"pool|group|user\":[\"pool\",\"group\",\"user\"]}"));

        assertTrue(ReplacementCleanup.hasReplacement(r));
        assertEquals("pool|group|user", ReplacementCleanup.cleanupPhysicalId(r));
    }

    @Test
    void rollingBackAStubMigrationRestoresTheStubAndDeletesTheReplacement() {
        StackResource r = resource("subnet-replacement");
        List<String> deleted = new ArrayList<>();
        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet"));

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));

        assertEquals("Subnet-1a2b3c4d", r.getPhysicalId());
        assertEquals("arn:aws:stub:::Subnet", r.getAttributes().get("Arn"));
        assertEquals(List.of("subnet-replacement"), deleted);
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    @Test
    void rollingBackAReplacedEcrRepositoryPutsItsEmptyOnDeleteBack() {
        StackResource r = resource("app-new");
        r.getAttributes().put(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR, "true");
        ReplacementCleanup.record(r, update("app-old"), Map.of(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR, "false"));

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> { }));

        assertEquals("app-old", r.getPhysicalId());
        assertEquals("false", r.getAttributes().get(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR));
    }

    private static ProvisionContext stubUpdate() {
        return new ProvisionContext(null, "us-east-1", "000000000000", "stack", "Subnet-1a2b3c4d");
    }

    /** A stub migrated under the stub's own id created that entity, so a rollback deletes it and puts the stub back. */
    @Test
    void rollingBackAStubMigrationThatKeptTheStubIdDeletesWhatItCreated() {
        StackResource r = resource("Subnet-1a2b3c4d");
        r.getAttributes().put("VpcId", "vpc-1a2b3c4d");
        List<String> deleted = new ArrayList<>();
        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet"));
        assertNull(ReplacementCleanup.cleanupPhysicalId(r), "the commit path must never delete what the migration created");

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));

        assertEquals("Subnet-1a2b3c4d", r.getPhysicalId());
        assertEquals(Map.of("Arn", "arn:aws:stub:::Subnet"), r.getAttributes());
        assertEquals(List.of("Subnet-1a2b3c4d"), deleted);
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    /** The restored stub has no live entity, so the entity its rollback could not delete is owed under the stub's own id. */
    @Test
    void aSameIdStubRollbackWhoseDeleteFailedIsRetriedByTheNextCleanup() {
        StackResource r = resource("Subnet-1a2b3c4d");
        r.getAttributes().put("VpcId", "vpc-1a2b3c4d");
        List<String> deleted = new ArrayList<>();
        ReplacementCleanup.record(r, stubUpdate(), Map.of("Arn", "arn:aws:stub:::Subnet"));

        assertThrows(IllegalStateException.class, () -> ReplacementCleanup.rollback(r, (type, id, region) -> {
            throw new IllegalStateException("DependencyViolation");
        }));

        assertEquals("Subnet-1a2b3c4d", ReplacementCleanup.cleanupPhysicalId(r));
        UpdateCleanupResult result = ReplacementCleanup.complete(r, (type, id, region) -> deleted.add(id));
        assertEquals(List.of("Subnet-1a2b3c4d"), deleted);
        assertTrue(result.complete());
        assertFalse(ReplacementCleanup.hasReplacement(r));
    }

    @Test
    void mergingCarriesUnknownOrphansWithTheirAttemptsAndSkipsKnownOrOwnIds() {
        // The attempt's own id is left out of the record on purpose (complete/cleanupPhysicalId skip
        // it), which is why the engine merges the record onto the restored previous resource.
        StackResource attempted = resource("subnet-attempt");
        ReplacementCleanup.recordOrphan(attempted, "subnet-replacement", "AWS::EC2::Subnet", "us-east-1");
        ReplacementCleanup.recordOrphan(attempted, "subnet-old-orphan", "AWS::EC2::Subnet", "us-east-1");
        // one failed attempt already counted on both
        ReplacementCleanup.complete(attempted, (type, id, region) -> { throw new IllegalStateException("still in use"); });
        StackResource previous = resource("subnet-prior");
        ReplacementCleanup.recordOrphan(previous, "subnet-old-orphan", "AWS::EC2::Subnet", "us-east-1");

        ReplacementCleanup.mergeDisplaced(previous, attempted);

        String record = previous.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR);
        assertTrue(record.indexOf("subnet-old-orphan") == record.lastIndexOf("subnet-old-orphan"), "the known orphan is listed once: " + record);
        assertTrue(record.contains("\"physicalId\":\"subnet-replacement\",\"resourceType\":\"AWS::EC2::Subnet\",\"region\":\"us-east-1\",\"retainable\":false,\"cleanupAttempts\":1"),
                "the new orphan keeps its attempt count: " + record);
        List<String> owed = new ArrayList<>();
        ReplacementCleanup.complete(previous, (type, id, region) -> owed.add(id));
        assertEquals(List.of("subnet-old-orphan", "subnet-replacement"), owed);
        assertFalse(ReplacementCleanup.hasReplacement(previous));
    }

    @Test
    void committedUpdateStillStopsAfterThreeFailuresAndAbandonsTheExhaustedEntity() {
        StackResource r = resource("subnet-prior");
        List<String> attempted = new ArrayList<>();
        ReplacementCleanup.recordOrphan(r, "subnet-replacement", r.getResourceType(), "us-east-1");
        ReplacementCleanup.Deleter unavailable = (type, id, region) -> {
            attempted.add(id);
            throw new IllegalStateException("still in use");
        };

        for (int attempt = 1; attempt <= 4; attempt++) {
            UpdateCleanupResult result = ReplacementCleanup.complete(r, unavailable);
            assertFalse(result.complete());
            assertEquals(Math.min(attempt, 3), result.attempts());
        }
        assertEquals(3, attempted.size());
        ReplacementCleanup.clear(r);
        assertFalse(ReplacementCleanup.hasReplacement(r));
        assertFalse(ReplacementCleanup.complete(r, unavailable).applicable());
    }

    @Test
    void mergingNothingLeavesTheTargetUntouched() {
        StackResource previous = resource("subnet-prior");

        ReplacementCleanup.mergeDisplaced(previous, resource("subnet-replacement"));

        assertNull(previous.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
    }

    @Test
    void aReplacementThatKeptItsPhysicalIdRollsBackWithoutADeleteAndDisplacesNothing() {
        StackResource r = resource("subnet-1");
        r.getAttributes().put("VpcId", "vpc-new");
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"), true);

        assertFalse(ReplacementCleanup.hasReplacement(r));
        assertNull(ReplacementCleanup.cleanupPhysicalId(r));
        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));
        assertEquals("subnet-1", r.getPhysicalId());
        assertEquals("vpc-old", r.getAttributes().get("VpcId"));
        assertEquals(List.of(), deleted);
        assertNull(r.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
    }

    @Test
    void theThreeArgumentRecordStillKeysTheReplacementOnAChangedPhysicalId() {
        StackResource inPlace = resource("subnet-1");
        ReplacementCleanup.record(inPlace, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        assertNull(inPlace.getAttributes().get(CfnRollback.REPLACEMENT_CLEANUP_ATTR));
        assertFalse(ReplacementCleanup.rollback(inPlace, (type, id, region) -> { }));

        StackResource replaced = resource("subnet-2");
        List<String> deleted = new ArrayList<>();
        ReplacementCleanup.record(replaced, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        assertTrue(ReplacementCleanup.hasReplacement(replaced));
        assertEquals("subnet-1", ReplacementCleanup.cleanupPhysicalId(replaced));
        assertTrue(ReplacementCleanup.rollback(replaced, (type, id, region) -> deleted.add(id)));
        assertEquals("subnet-1", replaced.getPhysicalId());
        assertEquals(List.of("subnet-2"), deleted);
    }

    /** A retried rollback (ContinueUpdateRollback) re-attempts the delete that failed, then has nothing left to do. */
    @Test
    void rollback_afterTheReplacementDeleteFailed_retriesThatDeleteOnTheNextRollback() {
        StackResource r = failedReplacementRollback();
        List<String> deleted = new ArrayList<>();

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(type + ":" + id + ":" + region)));

        assertEquals(List.of("AWS::EC2::Subnet:subnet-2:us-east-1"), deleted);
        assertEquals("subnet-1", r.getPhysicalId());
        assertFalse(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
        assertFalse(ReplacementCleanup.hasReplacement(r));
        List<String> deletedAgain = new ArrayList<>();
        assertFalse(ReplacementCleanup.rollback(r, (type, id, region) -> deletedAgain.add(id)));
        assertEquals(List.of(), deletedAgain);
    }

    @Test
    void rollback_retryThatFailsAgain_keepsTheReplacementOwed() {
        StackResource r = failedReplacementRollback();

        assertThrows(IllegalStateException.class, () -> ReplacementCleanup.rollback(r, (type, id, region) -> {
            throw new IllegalStateException("DependencyViolation");
        }));

        assertTrue(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
        List<String> deleted = new ArrayList<>();
        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));
        assertEquals(List.of("subnet-2"), deleted);
    }

    /**
     * A revert puts back what the prior entity uses, as it does its public attributes, while other
     * hidden keys, rollback bookkeeping, stay as they are.
     */
    @Test
    void rollback_restoresThePriorUsesAttributesAndKeepsOtherHiddenKeys() {
        StackResource r = resource("subnet-1");
        r.getAttributes().put("VpcId", "vpc-new");
        r.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "PublicIp", "203.0.113.2");
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        Map<String, String> before = Map.of("VpcId", "vpc-old",
                CfnRollback.USES_ATTR_PREFIX + "PublicIp", "203.0.113.1", CfnRollback.ROLLBACK_OWNED_ATTR, "false");
        r.setPhysicalId("subnet-2");
        ReplacementCleanup.record(r, update("subnet-1"), before);

        assertTrue(ReplacementCleanup.rollback(r, (type, id, region) -> { }));

        assertEquals("subnet-1", r.getPhysicalId());
        assertEquals("vpc-old", r.getAttributes().get("VpcId"));
        assertEquals("203.0.113.1", r.getAttributes().get(CfnRollback.USES_ATTR_PREFIX + "PublicIp"));
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    /** A new provision supersedes the failed rollback; the replacement stays owed to the next cleanup instead. */
    @Test
    void record_afterAFailedRollbackDelete_doesNotRetryThatDeleteOnTheNextRollback() {
        StackResource r = failedReplacementRollback();
        List<String> deleted = new ArrayList<>();

        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"));

        assertFalse(ReplacementCleanup.rollback(r, (type, id, region) -> deleted.add(id)));
        assertEquals(List.of(), deleted);
        assertTrue(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
    }

    /** Replaces subnet-1 with subnet-2, then rolls back with a delete of subnet-2 that fails. */
    private static StackResource failedReplacementRollback() {
        StackResource r = resource("subnet-2");
        ReplacementCleanup.record(r, update("subnet-1"), Map.of("VpcId", "vpc-old"));
        assertThrows(IllegalStateException.class, () -> ReplacementCleanup.rollback(r, (type, id, region) -> {
            throw new IllegalStateException("DependencyViolation");
        }));
        assertEquals("subnet-1", r.getPhysicalId());
        assertTrue(ReplacementCleanup.owedPhysicalIds(r).contains("subnet-2"));
        return r;
    }

    private static ProvisionContext update(String priorPhysicalId) {
        return new ProvisionContext(null, "us-east-1", "000000000000", "my-stack", priorPhysicalId);
    }
}
