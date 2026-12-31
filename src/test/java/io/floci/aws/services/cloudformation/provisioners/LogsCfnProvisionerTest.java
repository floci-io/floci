package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::Logs::LogGroup}, whose provision body is also its update path: it decides between
 * reconciling in place and replacing, from the prior physical id and the recorded name mode.
 */
class LogsCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String STACK = "my-stack";

    private CloudWatchLogsService logs;
    private LogsCfnProvisioner provisioner;
    private CloudFormationTemplateEngine engine;

    @BeforeEach
    void setUp() {
        logs = mock(CloudWatchLogsService.class);
        provisioner = new LogsCfnProvisioner(logs);
        engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        when(logs.listTagsLogGroup(anyString(), anyString())).thenReturn(Map.of());
    }

    private static JsonNode props(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** Provisions as a create (no prior physical id) or an update (prior id and attributes). */
    private StackResource provision(String json, String priorPhysicalId, Map<String, String> attrs) {
        return provision(json, priorPhysicalId, attrs, null);
    }

    private StackResource provision(String json, String priorPhysicalId, Map<String, String> attrs,
                                    String priorJson) {
        StackResource r = resource(priorPhysicalId, attrs);
        provisioner.provision(r, props(json), new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK,
                priorPhysicalId, event -> { }, priorJson == null ? null : props(priorJson)));
        return r;
    }

    /** An update through the dispatcher, which records the replacement. */
    private StackResource provisionUpdate(String json, String id, Map<String, String> attrs, String priorJson) {
        return ProvisionContexts.provisionUpdate(provisioner, resource(id, attrs), props(json),
                new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, id, event -> { }, props(priorJson)));
    }

    private LogGroup existing(String name) {
        LogGroup group = new LogGroup();
        group.setLogGroupName(name);
        when(logs.describeLogGroups(name, REGION)).thenReturn(List.of(group));
        return group;
    }

    private StackResource resource(String physicalId, Map<String, String> attrs) {
        StackResource r = new StackResource();
        r.setLogicalId("LogGroup");
        r.setResourceType("AWS::Logs::LogGroup");
        r.setPhysicalId(physicalId);
        r.setAttributes(new HashMap<>(attrs));
        return r;
    }

    @Test
    void createUsesTheExplicitNameAndSetsTheArn() {
        StackResource r = provision("""
                {"LogGroupName": "/aws/app"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("/aws/app"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
        assertEquals("/aws/app", r.getPhysicalId(), "Ref is the log group name");
        assertEquals("arn:aws:logs:us-east-1:000000000000:log-group:/aws/app:*",
                r.getAttributes().get("Arn"));
    }

    @Test
    void anUnnamedGroupGetsAGeneratedName() {
        StackResource r = provision("{}", null, Map.of());

        assertTrue(r.getPhysicalId().startsWith("my-stack-LogGroup-"), r.getPhysicalId());
    }

    @Test
    void retentionAndTagsReachTheService() {
        ArgumentCaptor<Map<String, String>> tags = ArgumentCaptor.forClass(Map.class);

        provision("""
                {"LogGroupName": "g", "RetentionInDays": "14",
                 "Tags": [{"Key": "env", "Value": "dev"}]}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), eq(14), tags.capture(), eq(false), isNull(), isNull(), eq(REGION));
        assertEquals(Map.of("env", "dev"), tags.getValue());
    }

    /** A non-numeric RetentionInDays leaves retention unset rather than failing the resource. */
    @Test
    void anUnparseableRetentionIsIgnored() {
        provision("""
                {"LogGroupName": "g", "RetentionInDays": "forever"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
    }

    @Test
    void theDeclaredLogGroupClassReachesTheService() {
        provision("""
                {"LogGroupName": "g", "LogGroupClass": "INFREQUENT_ACCESS"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false), isNull(), eq("INFREQUENT_ACCESS"),
                eq(REGION));
    }

    @Test
    void theDeclaredKmsKeyReachesTheService() {
        provision("""
                {"LogGroupName": "g", "KmsKeyId": "arn:aws:kms:us-east-1:000000000000:key/abc"}
                """, null, Map.of());

        verify(logs).createLogGroup(eq("g"), isNull(), anyMap(), eq(false),
                eq("arn:aws:kms:us-east-1:000000000000:key/abc"), isNull(), eq(REGION));
    }

    @Test
    void anUpdateAssociatesTheDeclaredKmsKeyInPlace() {
        existing("g");

        provision("""
                {"LogGroupName": "g", "KmsKeyId": "arn:aws:kms:us-east-1:000000000000:key/abc"}
                """, "g", Map.of());

        verify(logs).associateKmsKey("g", "arn:aws:kms:us-east-1:000000000000:key/abc", REGION);
        verify(logs, never()).disassociateKmsKey(anyString(), anyString());
    }

    @Test
    void anUpdateDisassociatesTheKmsKeyTheTemplateDrops() {
        existing("g");

        provision("""
                {"LogGroupName": "g"}
                """, "g", Map.of(), """
                {"LogGroupName": "g", "KmsKeyId": "arn:aws:kms:us-east-1:000000000000:key/abc"}
                """);

        verify(logs).disassociateKmsKey("g", REGION);
        verify(logs, never()).associateKmsKey(anyString(), anyString(), anyString());
    }

    @Test
    void anUpdateKeepsAKmsKeyTheStackNeverDeclared() {
        existing("g");

        provision("""
                {"LogGroupName": "g", "RetentionInDays": 7}
                """, "g", Map.of(), """
                {"LogGroupName": "g"}
                """);

        verify(logs, never()).disassociateKmsKey(anyString(), anyString());
        verify(logs, never()).associateKmsKey(anyString(), anyString(), anyString());
    }

    @Test
    void anUpdateKeepsADeletionProtectionTheStackNeverDeclared() {
        existing("g");

        provision("""
                {"LogGroupName": "g", "RetentionInDays": 7}
                """, "g", Map.of(), """
                {"LogGroupName": "g"}
                """);

        verify(logs, never()).putLogGroupDeletionProtection(anyString(), anyBoolean(), anyString());
    }

    @Test
    void aBlankLogGroupClassIsRejected() {
        AwsException e = assertThrows(AwsException.class, () -> provision("""
                {"LogGroupName": "g", "LogGroupClass": ""}
                """, null, Map.of()));

        assertEquals("InvalidParameterException", e.getErrorCode());
        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
    }

    @Test
    void anUnchangedNameReconcilesInPlaceInsteadOfRecreating() {
        existing("g");
        when(logs.listTagsLogGroup("g", REGION)).thenReturn(Map.of("stale", "1"));

        provision("""
                {"LogGroupName": "g", "RetentionInDays": "7"}
                """, "g", Map.of("FlociLogGroupNameMode", "explicit"));

        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
        verify(logs).putRetentionPolicy("g", 7, REGION);
        // A tag dropped from the template is removed from the live group, not just left behind.
        verify(logs).untagLogGroup("g", List.of("stale"), REGION);
    }

    @Test
    void reconcileClearsRetentionWhenTheTemplateDropsIt() {
        existing("g");

        provision("""
                {"LogGroupName": "g"}
                """, "g", Map.of("FlociLogGroupNameMode", "explicit"));

        verify(logs).deleteRetentionPolicy("g", REGION);
        verify(logs, never()).putRetentionPolicy(anyString(), anyInt(), anyString());
    }

    /** The old group is not deleted inline: the engine deletes it on commit, via the recorded cleanup. */
    @Test
    void aRenameCreatesTheNewGroupAndLeavesTheOldForTheEngineToDelete() {
        existing("old");

        StackResource r = provisionUpdate("""
                {"LogGroupName": "new"}
                """, "old", Map.of(), """
                {"LogGroupName": "old"}
                """);

        assertEquals("new", r.getPhysicalId());
        verify(logs).createLogGroup(eq("new"), isNull(), anyMap(), eq(false), isNull(), isNull(), eq(REGION));
        verify(logs, never()).deleteLogGroup("old", REGION);
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("old", provisioner.updateCleanupPhysicalId(r));
    }

    /** If creating the replacement fails, the original is untouched and the failure propagates. */
    @Test
    void aFailedRenameLeavesTheOriginalAndThrows() {
        existing("old");
        doThrow(new RuntimeException("name taken"))
                .when(logs).createLogGroup(eq("new"), any(), anyMap(), anyBoolean(), any(), any(), anyString());

        assertThrows(RuntimeException.class, () -> provision("""
                {"LogGroupName": "new"}
                """, "old", Map.of(), """
                {"LogGroupName": "old"}
                """));

        verify(logs, never()).deleteLogGroup("old", REGION);
    }

    /** Dropping an explicit LogGroupName is a replacement on real AWS. */
    @Test
    void removingAnExplicitNameReplacesTheGroup() {
        existing("chosen");

        StackResource r = provisionUpdate("{}", "chosen", Map.of(), """
                {"LogGroupName": "chosen"}
                """);

        assertTrue(r.getPhysicalId().startsWith("my-stack-LogGroup-"), r.getPhysicalId());
        verify(logs, never()).deleteLogGroup("chosen", REGION);
        assertEquals("chosen", provisioner.updateCleanupPhysicalId(r));
    }

    /** A generated name is kept across updates so a no-op update does not churn the group. */
    @Test
    void aGeneratedNameIsKeptAcrossUpdates() {
        String generated = "my-stack-LogGroup-abc123def456";
        existing(generated);

        StackResource r = provision("{}", generated, Map.of("FlociLogGroupNameMode", "generated"));

        assertEquals(generated, r.getPhysicalId());
        verify(logs, never()).createLogGroup(anyString(), any(), anyMap(), anyBoolean(), any(), any(), anyString());
    }

    @Test
    void aRolledBackUpdatePutsThePriorValuesBack() {
        existingWithEveryValue("g");
        StackResource r = provision("""
                {"LogGroupName": "g", "RetentionInDays": 14, "KmsKeyId": "new-key",
                 "DeletionProtectionEnabled": false, "Tags": [{"Key": "new", "Value": "1"}]}
                """, "g", Map.of());
        clearInvocations(logs);
        when(logs.listTagsLogGroup("g", REGION)).thenReturn(Map.of("new", "1"));

        assertTrue(provisioner.rollbackUpdate(r));

        verifyPriorValuesAreBack();
        verify(logs).untagLogGroup("g", List.of("new"), REGION);
        assertNull(r.getAttributes().get(LogsCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void aRolledBackUpdateClearsWhatTheGroupDidNotHave() {
        existing("g");
        StackResource r = provision("""
                {"LogGroupName": "g", "RetentionInDays": 14, "KmsKeyId": "new-key", "DeletionProtectionEnabled": true}
                """, "g", Map.of());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).deleteRetentionPolicy("g", REGION);
        verify(logs).disassociateKmsKey("g", REGION);
        verify(logs).putLogGroupDeletionProtection("g", false, REGION);
    }

    @Test
    void anUpdateThatFailsHalfwayPutsThePriorValuesBack() {
        existingWithEveryValue("g");
        doThrow(new RuntimeException("no such key")).when(logs).associateKmsKey("g", "new-key", REGION);

        assertThrows(RuntimeException.class, () -> provision("""
                {"LogGroupName": "g", "RetentionInDays": 14, "KmsKeyId": "new-key"}
                """, "g", Map.of()));

        verifyPriorValuesAreBack();
    }

    @Test
    void anUndoThatFailedKeepsItsSnapshotForARetry() {
        existingWithEveryValue("g");
        doThrow(new RuntimeException("unavailable")).when(logs).associateKmsKey(anyString(), anyString(), anyString());
        StackResource attempted = resource("g", Map.of());
        assertThrows(RuntimeException.class, () -> provisioner.provision(attempted, props("""
                {"LogGroupName": "g", "KmsKeyId": "new-key"}
                """), new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, "g", event -> { }, null)));
        StackResource previous = resource("g", Map.of());

        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        clearInvocations(logs);
        doNothing().when(logs).associateKmsKey(anyString(), anyString(), anyString());

        assertTrue(provisioner.rollbackUpdate(previous));
        verifyPriorValuesAreBack();
    }

    @Test
    void aGroupTheUpdateRecreatedIsDeletedOnRollback() {
        StackResource r = provision("""
                {"LogGroupName": "g"}
                """, "g", Map.of());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(logs).deleteLogGroup("g", REGION);
        assertEquals("g", r.getPhysicalId());
    }

    private void existingWithEveryValue(String name) {
        LogGroup group = existing(name);
        group.setRetentionInDays(7);
        group.setKmsKeyId("old-key");
        group.setDeletionProtectionEnabled(true);
        group.setTags(Map.of("old", "1"));
    }

    private void verifyPriorValuesAreBack() {
        verify(logs).putRetentionPolicy("g", 7, REGION);
        verify(logs).associateKmsKey("g", "old-key", REGION);
        verify(logs).tagLogGroup("g", Map.of("old", "1"), REGION);
        verify(logs).putLogGroupDeletionProtection("g", true, REGION);
    }

    @Test
    void deleteReachesTheService() {
        provisioner.delete("AWS::Logs::LogGroup", "g", REGION);
        verify(logs).deleteLogGroup("g", REGION);
    }
}
