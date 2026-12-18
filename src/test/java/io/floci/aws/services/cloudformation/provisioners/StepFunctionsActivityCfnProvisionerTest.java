package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.model.Activity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::StepFunctions::Activity} in isolation, with only {@link StepFunctionsService} mocked. */
class StepFunctionsActivityCfnProvisionerTest {

    private static final String ARN = "arn:aws:states:us-east-1:000000000000:activity:worker";

    private final StepFunctionsService stepFunctions = mock(StepFunctionsService.class);
    private final StepFunctionsActivityCfnProvisioner provisioner = new StepFunctionsActivityCfnProvisioner(stepFunctions);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1", "000000000000", "my-stack",
                priorPhysicalId, event -> { }, priorProperties);
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Worker");
        r.setResourceType("AWS::StepFunctions::Activity");
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** The activity a previous deployment created, whose tag keys {@code ownedKeys} the stack set. */
    private static StackResource provisioned(String ownedKeys) {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("Arn", ARN);
        r.getAttributes().put("Name", "worker");
        r.getAttributes().put(StepFunctionsActivityCfnProvisioner.TAG_KEYS_ATTR, ownedKeys);
        return r;
    }

    private static Activity activity(String arn, String name, Map<String, String> tags) {
        Activity activity = new Activity();
        activity.setActivityArn(arn);
        activity.setName(name);
        activity.setTags(new HashMap<>(tags));
        return activity;
    }

    private ObjectNode props(String name, Map<String, String> tags) {
        ObjectNode props = mapper.createObjectNode().put("Name", name);
        if (!tags.isEmpty()) {
            ArrayNode list = props.putArray("Tags");
            tags.forEach((key, value) -> list.add(mapper.createObjectNode().put("Key", key).put("Value", value)));
        }
        return props;
    }

    @Test
    void createsTheActivityWithItsTagsAndEncryption() {
        when(stepFunctions.createActivity(eq("worker"), eq("us-east-1"), anyMap(), any()))
                .thenReturn(activity(ARN, "worker", Map.of()));
        ObjectNode props = props("worker", Map.of("team", "core"));
        props.putObject("EncryptionConfiguration").put("Type", "CUSTOMER_MANAGED_KMS_KEY")
                .put("KmsKeyId", "alias/activities").put("KmsDataKeyReusePeriodSeconds", 300);
        StackResource r = resource();

        provisioner.provision(r, props, ctx(null, null));

        ObjectNode encryption = mapper.createObjectNode().put("type", "CUSTOMER_MANAGED_KMS_KEY")
                .put("kmsKeyId", "alias/activities").put("kmsDataKeyReusePeriodSeconds", 300);
        verify(stepFunctions).createActivity("worker", "us-east-1", Map.of("team", "core"), encryption);
        assertEquals(ARN, r.getPhysicalId());
        assertEquals(ARN, r.getAttributes().get("Arn"));
        assertEquals("worker", r.getAttributes().get("Name"));
    }

    @Test
    void aMissingNameIsRefusedBeforeAnythingIsCreated() {
        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), mapper.createObjectNode(), ctx(null, null)));

        assertEquals("InvalidRequest", refused.getErrorCode());
        verifyNoInteractions(stepFunctions);
    }

    @Test
    void aTagUpdateKeepsTheActivityAndTagsAddedOutsideTheStack() {
        when(stepFunctions.describeActivity(ARN))
                .thenReturn(activity(ARN, "worker", Map.of("stage", "v1", "owner", "ops")));
        StackResource r = provisioned("[\"stage\"]");

        provisioner.provision(r, props("worker", Map.of("stage", "v2")),
                ctx(ARN, props("worker", Map.of("stage", "v1"))));

        verify(stepFunctions).tagResource(ARN, Map.of("stage", "v2"));
        verify(stepFunctions, never()).untagResource(anyString(), any());
        verify(stepFunctions, never()).createActivity(anyString(), anyString(), anyMap(), any());
        assertEquals(ARN, r.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(r));
        verify(stepFunctions).tagResource(ARN, Map.of("stage", "v1"));
    }

    @Test
    void aTagTheTemplateDropsIsRemovedOnlyWhenTheStackSetIt() {
        when(stepFunctions.describeActivity(ARN))
                .thenReturn(activity(ARN, "worker", Map.of("stage", "v1", "team", "core", "owner", "ops")));
        StackResource r = provisioned("[\"stage\",\"team\"]");

        provisioner.provision(r, props("worker", Map.of("stage", "v1")),
                ctx(ARN, props("worker", Map.of("stage", "v1", "team", "core"))));

        verify(stepFunctions).untagResource(ARN, List.of("team"));
    }

    @Test
    void aNewNameReplacesTheActivity() {
        String renamedArn = "arn:aws:states:us-east-1:000000000000:activity:worker-2";
        when(stepFunctions.createActivity(eq("worker-2"), eq("us-east-1"), anyMap(), any()))
                .thenReturn(activity(renamedArn, "worker-2", Map.of()));
        StackResource r = ProvisionContexts.provisionUpdate(provisioner, provisioned("[]"), props("worker-2", Map.of()),
                ctx(ARN, props("worker", Map.of())));

        assertEquals(renamedArn, r.getPhysicalId());
        assertEquals("worker-2", r.getAttributes().get("Name"));
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(ARN, provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void aCreateOnlyChangeUnderTheSameNameIsRefused() {
        StackResource r = provisioned("[]");
        ObjectNode encrypted = props("worker", Map.of());
        encrypted.putObject("EncryptionConfiguration").put("Type", "CUSTOMER_MANAGED_KMS_KEY")
                .put("KmsKeyId", "alias/activities");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, encrypted, ctx(ARN, props("worker", Map.of()))));

        assertEquals("ValidationError", refused.getErrorCode());
        verify(stepFunctions, never()).createActivity(anyString(), anyString(), anyMap(), any());
    }

    @Test
    void anActivityDeletedOutsideTheStackIsCreatedAgainAndUndoneOnRollback() {
        when(stepFunctions.describeActivity(ARN))
                .thenThrow(new AwsException("ActivityDoesNotExist", "Activity does not exist: " + ARN, 400));
        when(stepFunctions.createActivity(eq("worker"), eq("us-east-1"), anyMap(), any()))
                .thenReturn(activity(ARN, "worker", Map.of()));
        StackResource r = provisioned("[]");

        provisioner.provision(r, props("worker", Map.of()), ctx(ARN, props("worker", Map.of())));

        verify(stepFunctions).createActivity("worker", "us-east-1", Map.of(), null);
        assertTrue(provisioner.rollbackUpdate(r));
        verify(stepFunctions).deleteActivity(ARN);
    }

    /**
     * The engine puts the previous resource back over an attempt whose tag undo failed too; that resource then
     * carries the attempt's snapshot, so a ContinueUpdateRollback puts the tags the update started from back.
     */
    @Test
    void aTagUndoThatFailedLeavesItsSnapshotOnTheRestoredResource() {
        when(stepFunctions.describeActivity(ARN)).thenReturn(activity(ARN, "worker", Map.of("stage", "v1")));
        StackResource committed = provisioned("[\"stage\"]");
        StackResource attempted = provisioned("[\"stage\"]");
        doThrow(new AwsException("ServiceUnavailable", "tagging failed", 503))
                .when(stepFunctions).tagResource(eq(ARN), anyMap());

        assertThrows(AwsException.class, () -> provisioner.provision(attempted, props("worker", Map.of("stage", "v2")),
                ctx(ARN, props("worker", Map.of("stage", "v1")))));
        assertTrue(attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR),
                "precondition: the undo failed too");

        provisioner.mergeFailedUpdateResourceTracking(committed, attempted);
        doNothing().when(stepFunctions).tagResource(eq(ARN), anyMap());

        assertTrue(provisioner.rollbackUpdate(committed));
        verify(stepFunctions, atLeastOnce()).tagResource(ARN, Map.of("stage", "v1"));
        assertNull(committed.getAttributes().get(StepFunctionsActivityCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void aTagUndoThatCompletedLeavesTheRestoredResourceAlone() {
        when(stepFunctions.describeActivity(ARN)).thenReturn(activity(ARN, "worker", Map.of("stage", "v1")));
        StackResource committed = provisioned("[\"stage\"]");
        StackResource attempted = provisioned("[\"stage\"]");
        Map<String, String> before = new HashMap<>(committed.getAttributes());
        provisioner.provision(attempted, props("worker", Map.of("stage", "v2")),
                ctx(ARN, props("worker", Map.of("stage", "v1"))));

        provisioner.mergeFailedUpdateResourceTracking(committed, attempted);

        assertEquals(before, committed.getAttributes());
    }

    /** Replacement, rollback, collision and delete cases on a second account and Region. */
    @Nested
    class Replacements {
        private static final String REGION = "us-west-2";
        private static final String ACCOUNT = "867530900003";
        private static final String TYPE = "AWS::StepFunctions::Activity";
        private static final String OLD_ARN = "arn:aws:states:us-west-2:867530900003:activity:old";
        private static final String NEW_ARN = "arn:aws:states:us-west-2:867530900003:activity:new";

        private final StepFunctionsService service = mock(StepFunctionsService.class);
        private final StepFunctionsActivityCfnProvisioner activities = new StepFunctionsActivityCfnProvisioner(service);
        private final StackResource resource = new StackResource();

        @BeforeEach
        void setUp() {
            resource.setResourceType(TYPE);
            resource.setLogicalId("Worker");
            resource.setAttributes(new HashMap<>());
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"Name\":\"\"}", "{\"Name\":\" \"}"})
        void aMissingOrBlankNameDoesNotCreateAnything(String properties) throws Exception {
            assertThrows(AwsException.class, () ->
                    activities.provision(resource, mapper.readTree(properties), context(null, null)));
            verifyNoInteractions(service);
        }

        @Test
        void aNameTheServiceRefusesFailsBeforeAnythingIsRecorded() throws Exception {
            when(service.createActivity(eq("bad:name"), eq(REGION), anyMap(), any()))
                    .thenThrow(new AwsException("InvalidName", "Invalid activity name: 'bad:name'", 400));

            AwsException failure = assertThrows(AwsException.class, () ->
                    activities.provision(resource, props("bad:name"), context(null, null)));

            assertEquals("InvalidName", failure.getErrorCode());
            assertNull(resource.getPhysicalId());
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void aRenameDefersTheOldActivitysDeletionUntilCommitAndHonorsRetain(boolean retain) throws Exception {
            existing();
            when(service.createActivity(eq("new"), eq(REGION), anyMap(), any())).thenReturn(activity("new", NEW_ARN));

            StackResource updated = ProvisionContexts.provisionUpdate(activities, resource, props("new"),
                    context(OLD_ARN, props("old")));
            updated.setUpdateReplacePolicy(retain ? "Retain" : "Delete");

            assertEquals(NEW_ARN, updated.getPhysicalId());
            assertTrue(activities.hasReplacementUpdate(updated));
            verify(service, never()).deleteActivity(OLD_ARN);
            activities.completeUpdate(updated);
            if (retain) {
                verify(service, never()).deleteActivity(OLD_ARN);
            } else {
                verify(service).deleteActivity(OLD_ARN);
            }
        }

        @Test
        void aReplacementRollbackRestoresTheReferencesAndRemovesOnlyTheNewActivity() throws Exception {
            existing();
            when(service.createActivity(eq("new"), eq(REGION), anyMap(), any())).thenReturn(activity("new", NEW_ARN));
            StackResource updated = ProvisionContexts.provisionUpdate(activities, resource, props("new"),
                    context(OLD_ARN, props("old")));

            assertTrue(activities.rollbackUpdate(updated));

            assertEquals(OLD_ARN, updated.getPhysicalId());
            assertEquals(OLD_ARN, updated.getAttributes().get("Arn"));
            assertEquals("old", updated.getAttributes().get("Name"));
            verify(service).deleteActivity(NEW_ARN);
            verify(service, never()).deleteActivity(OLD_ARN);
        }

        @Test
        void aCollidingNameNeitherDeletesNorAdoptsAnotherActivity() throws Exception {
            existing();
            AwsException collision = new AwsException("ActivityAlreadyExists", "already owned", 400);
            when(service.createActivity(eq("new"), eq(REGION), anyMap(), any())).thenThrow(collision);

            assertSame(collision, assertThrows(AwsException.class,
                    () -> activities.provision(resource, props("new"), context(OLD_ARN, props("old")))));

            assertEquals(OLD_ARN, resource.getPhysicalId());
            assertEquals("true", resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR),
                    "the activity the update started from is untouched, so the rollback owes it nothing");
            verify(service, never()).deleteActivity(any());
        }

        @Test
        void aDeleteToleratesOnlyAnAlreadyMissingActivity() {
            doThrow(new AwsException("ActivityDoesNotExist", "gone", 400)).when(service).deleteActivity(OLD_ARN);
            activities.delete(TYPE, OLD_ARN, REGION);
            AwsException denied = new AwsException("AccessDeniedException", "denied", 403);
            doThrow(denied).when(service).deleteActivity(NEW_ARN);
            assertSame(denied, assertThrows(AwsException.class, () -> activities.delete(TYPE, NEW_ARN, REGION)));
        }

        private void existing() {
            resource.setPhysicalId(OLD_ARN);
            resource.getAttributes().put("Arn", OLD_ARN);
            resource.getAttributes().put("Name", "old");
            when(service.describeActivity(OLD_ARN)).thenReturn(activity("old", OLD_ARN));
        }

        private Activity activity(String name, String arn) {
            return StepFunctionsActivityCfnProvisionerTest.activity(arn, name, Map.of("marker", "old"));
        }

        private JsonNode props(String name) throws Exception {
            return mapper.readTree("""
                    {"Name":"%s","Tags":[{"Key":"marker","Value":"new"}]}
                    """.formatted(name));
        }

        private ProvisionContext context(String priorArn, JsonNode priorProperties) {
            return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, "stack", priorArn,
                    event -> { }, priorProperties);
        }
    }
}
