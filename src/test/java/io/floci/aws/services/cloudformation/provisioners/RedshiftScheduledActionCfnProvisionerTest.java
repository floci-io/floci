package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.model.ScheduledAction;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The scheduled action provisioner over a mocked Redshift scheduled action service. */
class RedshiftScheduledActionCfnProvisionerTest {

    private static final String TYPE = "AWS::Redshift::ScheduledAction";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/scheduler";
    private static final String NIGHTLY = "cron(0 22 * * ? *)";
    private static final String MORNING = "cron(0 6 * * ? *)";
    private static final String SNAPSHOT = RedshiftScheduledActionCfnProvisioner.SNAPSHOT_ATTR;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RedshiftScheduledActionService scheduledActions = mock(RedshiftScheduledActionService.class);
    private final RedshiftScheduledActionCfnProvisioner provisioner =
            new RedshiftScheduledActionCfnProvisioner(scheduledActions);

    RedshiftScheduledActionCfnProvisionerTest() {
        when(scheduledActions.createScheduledAction(any()))
                .thenAnswer(call -> new ScheduledAction(call.getArgument(0, ScheduledAction.class)));
        when(scheduledActions.restoreScheduledAction(any()))
                .thenAnswer(call -> new ScheduledAction(call.getArgument(0, ScheduledAction.class)));
        when(scheduledActions.upcomingInvocations(any(), eq(5)))
                .thenReturn(List.of(Instant.parse("2026-11-20T22:00:00Z"), Instant.parse("2026-11-21T22:00:00Z")));
    }

    @Test
    void createSetsRefAndEverySchemaAttribute() {
        StackResource resource = resource();

        provisioner.provision(resource, props("nightly", NIGHTLY), create());

        ScheduledAction request = created();
        assertEquals("nightly", request.getScheduledActionName());
        assertEquals(ROLE, request.getIamRole());
        assertEquals(NIGHTLY, request.getSchedule());
        assertEquals(ScheduledAction.PAUSE_CLUSTER, request.getTargetActionType());
        assertEquals("analytics", request.getClusterIdentifier());
        assertTrue(request.isEnabled());
        assertEquals("nightly", resource.getPhysicalId());
        assertEquals(Set.of("State", "NextInvocations"), resource.getAttributes().keySet());
        assertEquals("ACTIVE", resource.getAttributes().get("State"));
        assertEquals(json("[\"2026-11-20T22:00:00Z\", \"2026-11-21T22:00:00Z\"]"),
                provisioner.attributeValue(TYPE, "NextInvocations", resource.getAttributes().get("NextInvocations")));
    }

    @Test
    void createPassesTheDescriptionTheWindowAndADisabledState() {
        ObjectNode props = props("morning", MORNING)
                .put("ScheduledActionDescription", "resume before work")
                .put("StartTime", "2026-12-01T00:00:00Z")
                .put("EndTime", "2027-01-01T00:00:00Z")
                .put("Enable", false);
        props.putObject("TargetAction").putObject("ResumeCluster").put("ClusterIdentifier", "analytics");
        StackResource resource = resource();

        provisioner.provision(resource, props, create());

        ScheduledAction request = created();
        assertEquals("resume before work", request.getDescription());
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), request.getStartTime());
        assertEquals(Instant.parse("2027-01-01T00:00:00Z"), request.getEndTime());
        assertEquals(ScheduledAction.RESUME_CLUSTER, request.getTargetActionType());
        assertFalse(request.isEnabled());
        assertEquals("DISABLED", resource.getAttributes().get("State"));
    }

    @Test
    void aTemplateTheServiceCannotTakeIsRefusedBeforeItIsCalled() {
        ObjectNode both = props("both", NIGHTLY);
        both.withObject("TargetAction").putObject("ResumeCluster").put("ClusterIdentifier", "analytics");
        ObjectNode noCluster = props("no-cluster", NIGHTLY);
        noCluster.putObject("TargetAction").putObject("PauseCluster");
        ObjectNode unnamed = props("unnamed", NIGHTLY);
        unnamed.remove("ScheduledActionName");

        assertEquals("InvalidScheduledAction", refusal(both));
        assertEquals("ValidationError", refusal(noCluster));
        assertEquals("ValidationError", refusal(props("late", NIGHTLY).put("StartTime", "tomorrow")));
        assertEquals("ValidationError", refusal(unnamed));
        verify(scheduledActions, never()).createScheduledAction(any());
    }

    @Test
    void resizeTargetForwardsSchemaPropertiesAndRejectsExtraneousProperties() {
        ObjectNode props = props("resize", NIGHTLY);
        ObjectNode resize = props.putObject("TargetAction").putObject("ResizeCluster");
        resize.put("ClusterIdentifier", "analytics");
        resize.put("ClusterType", "multi-node");
        resize.put("NodeType", "ra3.xlplus");
        resize.put("NumberOfNodes", 4);
        resize.put("Classic", false);

        StackResource resource = resource();
        provisioner.provision(resource, props, create());

        ScheduledAction sent = created();
        assertEquals("ResizeCluster", sent.getTargetActionType());
        assertEquals("analytics", sent.getClusterIdentifier());
        assertEquals("multi-node", sent.getResizeClusterType());
        assertEquals("ra3.xlplus", sent.getResizeNodeType());
        assertEquals(4, sent.getResizeNumberOfNodes());
        assertEquals(Boolean.FALSE, sent.getResizeClassic());
        assertNull(sent.getResizeReservedNodeId());
        assertNull(sent.getResizeTargetReservedNodeOfferingId());

        ObjectNode extraResize = props.deepCopy();
        extraResize.withObject("TargetAction").withObject("ResizeCluster").put("ReservedNodeId", "res-1");
        assertEquals("ValidationError", refusal(extraResize));

        ObjectNode extraPause = props("pause-extra", NIGHTLY);
        extraPause.withObject("TargetAction").withObject("PauseCluster").put("ClusterType", "single-node");
        assertEquals("ValidationError", refusal(extraPause));
    }

    @Test
    void resizeTargetOmitsOptionalMembersResolvedToAwsNoValue() {
        ObjectNode props = props("resize-novalue", NIGHTLY);
        ObjectNode resize = props.putObject("TargetAction").putObject("ResizeCluster");
        resize.put("ClusterIdentifier", "analytics");
        resize.put("ClusterType", "single-node");
        resize.putObject("NumberOfNodes").put("Ref", "AWS::NoValue");
        resize.putObject("Classic").put("Ref", "AWS::NoValue");
        StackResource resource = resource();

        provisioner.provision(resource, props, ProvisionContexts.standalone(null, null));

        ScheduledAction sent = created();
        assertEquals("ResizeCluster", sent.getTargetActionType());
        assertEquals("single-node", sent.getResizeClusterType());
        assertNull(sent.getResizeNumberOfNodes());
        assertNull(sent.getResizeClassic());
    }

    @Test
    void aRolledBackResizeUpdateRestoresThePriorResizeMembers() throws Exception {
        ScheduledAction prior = action("resize", NIGHTLY, true);
        prior.setTargetActionType(ScheduledAction.RESIZE_CLUSTER);
        prior.setResizeClusterType("multi-node");
        prior.setResizeNodeType("ra3.xlplus");
        prior.setResizeNumberOfNodes(4);
        prior.setResizeClassic(Boolean.FALSE);
        stored(prior);

        ScheduledAction updatedReturn = action("resize", NIGHTLY, true);
        updatedReturn.setTargetActionType(ScheduledAction.RESIZE_CLUSTER);
        updatedReturn.setResizeClusterType("single-node");
        updatedReturn.setResizeNodeType("ra3.large");
        updatedReturn.setResizeNumberOfNodes(1);
        updatedReturn.setResizeClassic(Boolean.TRUE);
        when(scheduledActions.modifyScheduledAction(any(), isNull())).thenReturn(updatedReturn);

        ObjectNode oldProps = props("resize", NIGHTLY);
        oldProps.putObject("TargetAction").putObject("ResizeCluster")
                .put("ClusterIdentifier", "analytics").put("ClusterType", "multi-node")
                .put("NodeType", "ra3.xlplus").put("NumberOfNodes", 4).put("Classic", false);
        ObjectNode newProps = props("resize", NIGHTLY);
        newProps.putObject("TargetAction").putObject("ResizeCluster")
                .put("ClusterIdentifier", "analytics").put("ClusterType", "single-node")
                .put("NodeType", "ra3.large").put("NumberOfNodes", 1).put("Classic", true);

        StackResource resource = resource();
        resource.setPhysicalId("resize");
        provisioner.provision(resource, newProps, update("resize", oldProps));
        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<ScheduledAction> restored = ArgumentCaptor.forClass(ScheduledAction.class);
        verify(scheduledActions).restoreScheduledAction(restored.capture());
        assertEquals(ScheduledAction.RESIZE_CLUSTER, restored.getValue().getTargetActionType());
        assertEquals("multi-node", restored.getValue().getResizeClusterType());
        assertEquals("ra3.xlplus", restored.getValue().getResizeNodeType());
        assertEquals(4, restored.getValue().getResizeNumberOfNodes());
        assertEquals(Boolean.FALSE, restored.getValue().getResizeClassic());
    }

    @Test
    void whichTargetIsSupportedIsLeftForTheServiceToSay() {
        doThrow(new AwsException("InvalidScheduledAction", "unsupported", 400))
                .when(scheduledActions).createScheduledAction(any());
        ObjectNode custom = props("custom", NIGHTLY);
        custom.putObject("TargetAction").putObject("RebootCluster").put("ClusterIdentifier", "analytics");

        assertEquals("InvalidScheduledAction", refusal(custom));
        assertEquals("RebootCluster", created().getTargetActionType());
    }

    @Test
    void anUpdateModifiesTheActionInPlaceWithoutResendingAnUnchangedSchedule() throws Exception {
        stored(action("nightly", NIGHTLY, true));
        when(scheduledActions.modifyScheduledAction(any(), eq(false))).thenReturn(action("nightly", NIGHTLY, false));
        StackResource resource = resource();
        resource.setPhysicalId("nightly");

        provisioner.provision(resource, props("nightly", NIGHTLY).put("Enable", false),
                update("nightly", props("nightly", NIGHTLY)));

        ScheduledAction changes = modified(false);
        assertEquals("nightly", changes.getScheduledActionName());
        assertNull(changes.getSchedule());
        assertEquals(ROLE, changes.getIamRole());
        assertEquals(ScheduledAction.PAUSE_CLUSTER, changes.getTargetActionType());
        verify(scheduledActions, never()).createScheduledAction(any());
        assertEquals("nightly", resource.getPhysicalId());
        assertEquals("DISABLED", resource.getAttributes().get("State"));
    }

    @Test
    void aRolledBackInPlaceUpdateRestoresThePriorActionAndItsAttributes() throws Exception {
        ScheduledAction prior = action("nightly", NIGHTLY, true);
        prior.setDescription("pause at night");
        stored(prior);
        when(scheduledActions.modifyScheduledAction(any(), eq(false))).thenReturn(action("nightly", MORNING, false));
        StackResource resource = resource();
        resource.setPhysicalId("nightly");
        provisioner.provision(resource, props("nightly", MORNING).put("Enable", false),
                update("nightly", props("nightly", NIGHTLY)));
        assertEquals(MORNING, modified(false).getSchedule());
        assertEquals("DISABLED", resource.getAttributes().get("State"));

        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<ScheduledAction> restored = ArgumentCaptor.forClass(ScheduledAction.class);
        verify(scheduledActions).restoreScheduledAction(restored.capture());
        assertEquals("nightly", restored.getValue().getScheduledActionName());
        assertEquals(NIGHTLY, restored.getValue().getSchedule());
        assertEquals("pause at night", restored.getValue().getDescription());
        assertEquals("analytics", restored.getValue().getClusterIdentifier());
        assertTrue(restored.getValue().isEnabled());
        assertEquals("ACTIVE", resource.getAttributes().get("State"));
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void anUpdateOfAnActionDeletedOutsideTheStackFailsAsNotFound() throws Exception {
        when(scheduledActions.describeScheduledActions(eq("nightly"), isNull(), isNull(), isNull(), isNull(),
                eq(List.of()), eq(List.of()), isNull(), isNull()))
                .thenThrow(new AwsException("ScheduledActionNotFound", "gone", 400));
        StackResource resource = resource();
        resource.setPhysicalId("nightly");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("nightly", MORNING), update("nightly", props("nightly", NIGHTLY))));

        assertEquals("ScheduledActionNotFound", failure.getErrorCode());
        assertFalse(resource.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void aNewNameReplacesTheActionAndTheCommittedUpdateDeletesTheOldOne() throws Exception {
        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, provisioned("nightly"),
                props("renamed", NIGHTLY), update("nightly", props("nightly", NIGHTLY)));

        assertEquals("renamed", created().getScheduledActionName());
        verify(scheduledActions, never()).modifyScheduledAction(any(), any());
        assertEquals("renamed", replaced.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(replaced));
        assertEquals("nightly", provisioner.updateCleanupPhysicalId(replaced));
        verify(scheduledActions, never()).deleteScheduledAction(any());

        provisioner.completeUpdate(replaced);

        verify(scheduledActions).deleteScheduledAction("nightly");
    }

    @Test
    void aRolledBackReplacementDeletesTheNewActionAndNamesTheOldOneAgain() throws Exception {
        StackResource replaced = ProvisionContexts.provisionUpdate(provisioner, provisioned("nightly"),
                props("renamed", NIGHTLY).put("Enable", false), update("nightly", props("nightly", NIGHTLY)));
        assertEquals("DISABLED", replaced.getAttributes().get("State"));

        assertTrue(provisioner.rollbackUpdate(replaced));

        assertEquals("nightly", replaced.getPhysicalId());
        assertEquals("ACTIVE", replaced.getAttributes().get("State"));
        verify(scheduledActions).deleteScheduledAction("renamed");
        verify(scheduledActions, never()).deleteScheduledAction("nightly");
    }

    @Test
    void aStubFromBeforeTheProvisionerExistedBecomesARealAction() throws Exception {
        StackResource stub = resource();
        stub.setPhysicalId("Nightly-0a1b2c3d");
        stub.getAttributes().put("Arn", CfnResourceDispatcher.stubArn(REGION, "Nightly"));

        provisioner.provision(stub, props("nightly", NIGHTLY), update("Nightly-0a1b2c3d", props("nightly", NIGHTLY)));

        assertEquals("nightly", created().getScheduledActionName());
        verify(scheduledActions, never()).modifyScheduledAction(any(), any());
        assertEquals("nightly", stub.getPhysicalId());
    }

    @Test
    void rollbackOfAnUpdateThatRecordedNothingIsNotHandled() {
        assertFalse(provisioner.rollbackUpdate(provisioned("nightly")));
    }

    @Test
    void deleteToleratesOnlyAMissingAction() {
        doThrow(new AwsException("ScheduledActionNotFound", "gone", 400))
                .when(scheduledActions).deleteScheduledAction("gone");
        doThrow(new AwsException("InternalFailure", "broken", 500))
                .when(scheduledActions).deleteScheduledAction("broken");

        assertDoesNotThrow(() -> provisioner.delete(TYPE, "gone", REGION));
        assertThrows(AwsException.class, () -> provisioner.delete(TYPE, "broken", REGION));
    }

    private String refusal(ObjectNode props) {
        return assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, create())).getErrorCode();
    }

    private ScheduledAction created() {
        ArgumentCaptor<ScheduledAction> request = ArgumentCaptor.forClass(ScheduledAction.class);
        verify(scheduledActions).createScheduledAction(request.capture());
        return request.getValue();
    }

    private ScheduledAction modified(Boolean enable) {
        ArgumentCaptor<ScheduledAction> changes = ArgumentCaptor.forClass(ScheduledAction.class);
        verify(scheduledActions).modifyScheduledAction(changes.capture(), eq(enable));
        return changes.getValue();
    }

    /** The action DescribeScheduledActions answers with when the provisioner reads the one it is about to modify. */
    private void stored(ScheduledAction action) {
        when(scheduledActions.describeScheduledActions(eq(action.getScheduledActionName()), isNull(), isNull(),
                isNull(), isNull(), eq(List.of()), eq(List.of()), isNull(), isNull()))
                .thenReturn(new PaginatedResult<>(List.of(action), null));
    }

    private static ScheduledAction action(String name, String schedule, boolean enabled) {
        ScheduledAction action = new ScheduledAction();
        action.setScheduledActionName(name);
        action.setIamRole(ROLE);
        action.setSchedule(schedule);
        action.setTargetActionType(ScheduledAction.PAUSE_CLUSTER);
        action.setClusterIdentifier("analytics");
        action.setEnabled(enabled);
        return action;
    }

    /** A template's properties: a pause of the {@code analytics} cluster on {@code schedule}. */
    private ObjectNode props(String name, String schedule) {
        ObjectNode props = mapper.createObjectNode()
                .put("ScheduledActionName", name)
                .put("IamRole", ROLE)
                .put("Schedule", schedule);
        props.putObject("TargetAction").putObject("PauseCluster").put("ClusterIdentifier", "analytics");
        return props;
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Nightly");
        resource.setResourceType(TYPE);
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    /** The resource as an earlier create left it. */
    private static StackResource provisioned(String name) {
        StackResource resource = resource();
        resource.setPhysicalId(name);
        resource.getAttributes().put("State", "ACTIVE");
        resource.getAttributes().put("NextInvocations", "[]");
        return resource;
    }

    private static ProvisionContext create() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, "my-stack", null);
    }

    private static ProvisionContext update(String priorPhysicalId, ObjectNode priorProperties) throws Exception {
        return ProvisionContexts.update(REGION, ACCOUNT, "my-stack", priorPhysicalId, priorProperties.toString());
    }
}
