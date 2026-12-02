package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.dashboards.model.Dashboard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::CloudWatch::Dashboard}: the name is the physical id and create-only, the body is
 * put on create and on every update, tags are driven to the template's set on update, and a
 * changed name is a replacement whose displaced dashboard is left to the cleanup record.
 */
class CloudWatchDashboardCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String STACK = "my-stack";
    private static final String TYPE = "AWS::CloudWatch::Dashboard";
    private static final String BODY = "{\"widgets\":[{\"type\":\"text\",\"properties\":{\"markdown\":\"hi\"}}]}";
    private static final String OLD_BODY = "{\"widgets\":[{\"type\":\"text\",\"properties\":{\"markdown\":\"was here\"}}]}";

    private CloudWatchDashboardsService dashboards;
    private CloudWatchDashboardCfnProvisioner provisioner;
    private CloudFormationTemplateEngine engine;

    @BeforeEach
    void setUp() {
        dashboards = mock(CloudWatchDashboardsService.class);
        provisioner = new CloudWatchDashboardCfnProvisioner(dashboards);
        engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(i -> i.getArgument(0));
        when(engine.resolveJsonAttribute(any())).thenAnswer(i -> {
            JsonNode node = i.getArgument(0);
            if (node == null || node.isMissingNode() || node.isNull()) {
                return null;
            }
            return node.isString() ? node.asString() : node.toString();
        });
        when(dashboards.putDashboard(anyString(), anyString(), anyMap(), eq(REGION))).thenAnswer(i ->
                new Dashboard(i.getArgument(0), arn(i.getArgument(0)), i.getArgument(1)));
        when(dashboards.listTagsForResource(anyString(), eq(REGION))).thenReturn(Map.of());
        // The service never answers null: a missing dashboard throws. Tests that care about the
        // dashboard before an update stub their own.
        when(dashboards.getDashboard(anyString(), eq(REGION))).thenAnswer(i ->
                new Dashboard(i.getArgument(0), arn(i.getArgument(0)), "{}"));
    }

    private static String arn(String name) {
        return "arn:aws:cloudwatch::" + ACCOUNT_ID + ":dashboard/" + name;
    }

    private static JsonNode props(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Dashboard");
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private StackResource provision(String json, String priorPhysicalId) {
        return provisionWithContext(json, namedContext(priorPhysicalId));
    }

    private ProvisionContext namedContext(String priorPhysicalId) {
        JsonNode previous = priorPhysicalId == null ? null
                : MAPPER.createObjectNode().put("DashboardName", priorPhysicalId).put("DashboardBody", "{}");
        return new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, priorPhysicalId, event -> {}, previous);
    }

    /** Provisions as a create (no prior id) or an update (prior id and template properties). */
    private StackResource provisionWithContext(String json, ProvisionContext context) {
        StackResource r = resource();
        r.setPhysicalId(context.priorPhysicalId());
        provisioner.provision(r, props(json), context);
        return r;
    }

    @Test
    void servesOnlyTheDashboardType() {
        assertEquals(Set.of(TYPE), provisioner.resourceTypes());
    }

    @Test
    void createPutsTheDashboardUnderTheExplicitName() {
        StackResource r = provision("""
                {"DashboardName": "ops", "DashboardBody": %s}
                """.formatted(MAPPER.valueToTree(BODY)), null);

        verify(dashboards).putDashboard("ops", BODY, Map.of(), REGION);
        assertEquals("ops", r.getPhysicalId(), "Ref is the dashboard name");
        assertEquals(Map.of(), r.getAttributes(), "the schema declares no Fn::GetAtt attributes");
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    /** CloudFormation takes the body as a string; a template can still write it as JSON. */
    @Test
    void aBodyGivenAsAnObjectIsSerialised() {
        StackResource r = provision("""
                {"DashboardName": "ops", "DashboardBody": {"widgets": []}}
                """, null);

        verify(dashboards).putDashboard("ops", "{\"widgets\":[]}", Map.of(), REGION);
        assertEquals("ops", r.getPhysicalId());
    }

    @Test
    void anUnnamedDashboardGetsAGeneratedNameThatLaterUpdatesKeep() {
        String previous = """
                {"DashboardBody": "{}"}
                """;
        StackResource created = provision(previous, null);
        String generated = created.getPhysicalId();
        assertTrue(generated.startsWith("my-stack-Dashboard-"), generated);
        ProvisionContext context = new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, generated,
                event -> {}, props(previous));

        StackResource updated = provisionWithContext("""
                {"DashboardBody": "{\\"widgets\\":[]}"}
                """, context);

        assertEquals(generated, updated.getPhysicalId(), "an unnamed dashboard keeps its name across updates");
        verify(dashboards).putDashboard(generated, "{\"widgets\":[]}", Map.of(), REGION);
        assertFalse(provisioner.hasReplacementUpdate(updated));
        assertEquals(Map.of(), created.getAttributes());
        assertFalse(updated.getAttributes().containsKey("FlociDashboardNameMode"));
    }

    @Test
    void dashboardBodyIsRequired() {
        AwsException e = assertThrows(AwsException.class, () -> provision("""
                {"DashboardName": "ops"}
                """, null));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("DashboardBody"), e.getMessage());
        verifyNoInteractions(dashboards);
    }

    @Test
    void aNameLongerThanTheSchemaAllowsIsRejected() {
        AwsException e = assertThrows(AwsException.class, () -> provision("""
                {"DashboardName": "%s", "DashboardBody": "{}"}
                """.formatted("n".repeat(256)), null));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("DashboardName"), e.getMessage());
        verifyNoInteractions(dashboards);
    }

    @Test
    void tagsAreAppliedOnCreate() {
        ArgumentCaptor<Map<String, String>> tags = ArgumentCaptor.captor();

        provision("""
                {"DashboardName": "ops", "DashboardBody": "{}",
                 "Tags": [{"Key": "team", "Value": "platform"}, {"Key": "env", "Value": "dev"}]}
                """, null);

        verify(dashboards).putDashboard(eq("ops"), eq("{}"), tags.capture(), eq(REGION));
        assertEquals(Map.of("team", "platform", "env", "dev"), tags.getValue());
        verify(dashboards, never()).tagResource(anyString(), anyMap(), anyString());
        verify(dashboards, never()).untagResource(anyString(), anyList(), anyString());
    }

    /** PutDashboard keeps a dashboard's tags when it replaces it, so the update reconciles them itself. */
    @Test
    void anUpdateDrivesTheTagsToTheTemplate() {
        when(dashboards.listTagsForResource(arn("ops"), REGION))
                .thenReturn(Map.of("team", "platform", "stale", "gone"));

        StackResource r = provision("""
                {"DashboardName": "ops", "DashboardBody": "{}",
                 "Tags": [{"Key": "team", "Value": "data"}, {"Key": "env", "Value": "dev"}]}
                """, "ops");

        verify(dashboards).putDashboard(eq("ops"), eq("{}"), anyMap(), eq(REGION));
        verify(dashboards).untagResource(arn("ops"), List.of("stale"), REGION);
        verify(dashboards).tagResource(arn("ops"), Map.of("team", "data", "env", "dev"), REGION);
        assertEquals("ops", r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void anUpdateWithNoTagsRemovesTheStoredOnes() {
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("team", "platform"));

        provision("""
                {"DashboardName": "ops", "DashboardBody": "{}"}
                """, "ops");

        verify(dashboards).untagResource(arn("ops"), List.of("team"), REGION);
        verify(dashboards, never()).tagResource(anyString(), anyMap(), anyString());
    }

    @Test
    void anUpdateWithUnchangedTagsRemovesNothing() {
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("team", "platform"));

        provision("""
                {"DashboardName": "ops", "DashboardBody": "{}",
                 "Tags": [{"Key": "team", "Value": "platform"}]}
                """, "ops");

        verify(dashboards, never()).untagResource(anyString(), anyList(), anyString());
        verify(dashboards).tagResource(arn("ops"), Map.of("team", "platform"), REGION);
    }

    /** DashboardName is create-only: a new name creates a second dashboard and leaves the first to the cleanup. */
    @Test
    void aRenameIsAReplacementThatLeavesThePriorToTheCleanup() {
        StackResource r = provision("""
                {"DashboardName": "ops-v2", "DashboardBody": "{}", "Tags": [{"Key": "team", "Value": "platform"}]}
                """, "ops");

        verify(dashboards).putDashboard("ops-v2", "{}", Map.of("team", "platform"), REGION);
        verify(dashboards, never()).deleteDashboards(anyList(), anyString());
        verify(dashboards, never()).listTagsForResource(anyString(), anyString());
        assertEquals("ops-v2", r.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("ops", provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void completingAReplacementDeletesTheDisplacedDashboard() {
        StackResource r = provision("""
                {"DashboardName": "ops-v2", "DashboardBody": "{}"}
                """, "ops");

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.applicable());
        assertTrue(result.complete());
        verify(dashboards).deleteDashboards(List.of("ops"), REGION);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void rollingBackAReplacementDeletesTheNewDashboardAndRestoresThePriorName() {
        StackResource r = provision("""
                {"DashboardName": "ops-v2", "DashboardBody": "{}"}
                """, "ops");

        assertTrue(provisioner.rollbackUpdate(r));

        verify(dashboards).deleteDashboards(List.of("ops-v2"), REGION);
        verify(dashboards, never()).deleteDashboards(List.of("ops"), REGION);
        assertEquals("ops", r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    /** Dropping an explicit name is a replacement on AWS: the dashboard gets a generated name. */
    @Test
    void droppingAnExplicitNameReplacesTheDashboardWithAGeneratedOne() {
        StackResource r = provision("""
                {"DashboardBody": "{}"}
                """, "ops");

        assertTrue(r.getPhysicalId().startsWith("my-stack-Dashboard-"), r.getPhysicalId());
        verify(dashboards).putDashboard(eq(r.getPhysicalId()), eq("{}"), anyMap(), eq(REGION));
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("ops", provisioner.updateCleanupPhysicalId(r));
        assertFalse(r.getAttributes().containsKey("FlociDashboardNameMode"));
        verify(dashboards, never()).deleteDashboards(anyList(), anyString());

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.applicable());
        assertTrue(result.complete());
        verify(dashboards).deleteDashboards(List.of("ops"), REGION);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aReplacingUpdateCannotKeepThePriorDashboardName() {
        StackResource r = resource();
        r.setPhysicalId("ops");
        JsonNode previous = props("""
                {"DashboardName": "previous", "DashboardBody": "{}"}
                """);
        ProvisionContext context = new ProvisionContext(engine, REGION, ACCOUNT_ID, STACK, "ops",
                event -> {}, previous);

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"DashboardName": "ops", "DashboardBody": "{}"}
                """), context));

        assertEquals("ValidationError", error.getErrorCode());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename ops and update the stack again.", error.getMessage());
        assertEquals("ops", r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
        verifyNoInteractions(dashboards);
    }

    /**
     * A stub migrated without a name keeps the stub's id as the dashboard's name, and the
     * dispatcher drops the stub Arn, so renaming it later deletes the real dashboard it displaced.
     */
    @Test
    void aDashboardMigratedFromAStubIsOwedItsDeleteWhenALaterUpdateRenamesIt() {
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(MAPPER,
                new CloudFormationResourceRegistry(List.of(provisioner)), null, null);
        StackResource migrated = dispatcher.provision("Dashboard", TYPE, props("""
                {"DashboardBody": "{}"}
                """), engine, REGION, ACCOUNT_ID, STACK, "Dashboard-1a2b3c4d",
                Map.of("Arn", "arn:aws:stub:::Dashboard"));
        assertEquals("CREATE_COMPLETE", migrated.getStatus(), migrated.getStatusReason());
        assertEquals("Dashboard-1a2b3c4d", migrated.getPhysicalId());
        dispatcher.clearUpdate(migrated);

        StackResource renamed = dispatcher.provision("Dashboard", TYPE, props("""
                {"DashboardName": "DashTwo", "DashboardBody": "{}"}
                """), engine, REGION, ACCOUNT_ID, STACK, migrated.getPhysicalId(), migrated.getAttributes());

        assertEquals("CREATE_COMPLETE", renamed.getStatus(), renamed.getStatusReason());
        assertEquals("DashTwo", renamed.getPhysicalId());
        assertEquals("Dashboard-1a2b3c4d", dispatcher.updateCleanupPhysicalId(renamed),
                "the migrated dashboard is real, so the rename owes its delete");
    }

    /**
     * An unnamed stub migration creates the dashboard under the stub's id, so a failed stack update
     * deletes it and puts the stub back.
     */
    @Test
    void rollingBackAnUnnamedStubMigrationDeletesTheDashboardItCreatedAndRestoresTheStub() {
        CfnResourceDispatcher dispatcher = new CfnResourceDispatcher(MAPPER,
                new CloudFormationResourceRegistry(List.of(provisioner)), null, null);
        when(dashboards.getDashboard("Dashboard-1a2b3c4d", REGION))
                .thenThrow(new AwsException("ResourceNotFound", "Dashboard does not exist: Dashboard-1a2b3c4d", 404));
        StackResource migrated = dispatcher.provision("Dashboard", TYPE, props("""
                {"DashboardBody": "{}"}
                """), engine, REGION, ACCOUNT_ID, STACK, "Dashboard-1a2b3c4d",
                Map.of("Arn", "arn:aws:stub:::Dashboard"));
        assertEquals("CREATE_COMPLETE", migrated.getStatus(), migrated.getStatusReason());
        assertEquals("Dashboard-1a2b3c4d", migrated.getPhysicalId());

        assertTrue(dispatcher.rollbackUpdate(migrated));

        verify(dashboards).deleteDashboards(List.of("Dashboard-1a2b3c4d"), REGION);
        assertEquals("Dashboard-1a2b3c4d", migrated.getPhysicalId());
        assertEquals("arn:aws:stub:::Dashboard", migrated.getAttributes().get("Arn"));
        assertFalse(migrated.getAttributes().containsKey("FlociDashboardNameMode"));
    }

    @Test
    void moreTagsThanTheSchemaAllowsAreRejected() {
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < 51; i++) {
            tags.append(i > 0 ? "," : "").append("{\"Key\": \"k").append(i).append("\", \"Value\": \"v\"}");
        }

        AwsException e = assertThrows(AwsException.class, () -> provision("""
                {"DashboardName": "ops", "DashboardBody": "{}", "Tags": [%s]}
                """.formatted(tags), "ops"));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("Tags"), e.getMessage());
        verify(dashboards, never()).putDashboard(anyString(), anyString(), anyMap(), anyString());
        verify(dashboards, never()).tagResource(anyString(), anyMap(), anyString());
    }

    /** The body and tags before an in-place update are kept, and a failed stack update puts them back. */
    @Test
    void anInPlaceUpdateIsRolledBackFromTheBodyAndTagsItReplaced() {
        Dashboard before = new Dashboard("ops", arn("ops"), "{\"widgets\":[{\"type\":\"text\"}]}");
        before.setTags(new LinkedHashMap<>(Map.of("team", "platform")));
        when(dashboards.getDashboard("ops", REGION)).thenReturn(before);
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("team", "platform"));

        StackResource r = provision("""
                {"DashboardName": "ops", "DashboardBody": "{}", "Tags": [{"Key": "env", "Value": "dev"}]}
                """, "ops");
        assertTrue(r.getAttributes().containsKey(CfnRollback.DASHBOARD_UPDATE_SNAPSHOT_ATTR));
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("env", "dev"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(dashboards).putDashboard("ops", "{\"widgets\":[{\"type\":\"text\"}]}", Map.of("team", "platform"), REGION);
        verify(dashboards).untagResource(arn("ops"), List.of("env"), REGION);
        verify(dashboards).tagResource(arn("ops"), Map.of("team", "platform"), REGION);
        assertFalse(r.getAttributes().containsKey(CfnRollback.DASHBOARD_UPDATE_SNAPSHOT_ATTR),
                "the snapshot is spent by the rollback");
    }

    /** A restore that fails keeps the snapshot, so the next rollback attempt still has it. */
    @Test
    void aFailedRestoreKeepsTheSnapshot() {
        StackResource r = provision("""
                {"DashboardName": "ops", "DashboardBody": "{}"}
                """, "ops");
        doThrow(new AwsException("InternalServiceError", "boom", 500))
                .when(dashboards).putDashboard(eq("ops"), eq("{}"), anyMap(), eq(REGION));

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(r.getAttributes().containsKey(CfnRollback.DASHBOARD_UPDATE_SNAPSHOT_ATTR));
    }

    /** A dashboard deleted outside the stack is recreated by the update; a rollback removes it again. */
    @Test
    void rollingBackAnUpdateThatRecreatedAMissingDashboardDeletesIt() {
        when(dashboards.getDashboard("ops", REGION))
                .thenThrow(new AwsException("ResourceNotFound", "Dashboard does not exist: ops", 404));

        StackResource r = provision("""
                {"DashboardName": "ops", "DashboardBody": "{}"}
                """, "ops");

        assertTrue(provisioner.rollbackUpdate(r));
        verify(dashboards).deleteDashboards(List.of("ops"), REGION);
    }

    /** A successful update clears the snapshot, so a later rollback cannot restore stale state. */
    @Test
    void aCommittedUpdateDropsTheSnapshot() {
        StackResource r = provision("""
                {"DashboardName": "ops", "DashboardBody": "{}"}
                """, "ops");

        provisioner.clearUpdate(r);

        assertFalse(r.getAttributes().containsKey(CfnRollback.DASHBOARD_UPDATE_SNAPSHOT_ATTR));
        assertNull(provisioner.updateCleanupPhysicalId(r));
        assertTrue(provisioner.rollbackUpdate(r), "nothing is left to undo");
        verify(dashboards, never()).deleteDashboards(anyList(), anyString());
    }

    /** A provision that failed before it changed anything has nothing to undo. */
    @Test
    void aProvisionThatFailedBeforeMutatingReportsRolledBack() {
        doThrow(new AwsException("InvalidParameterInput", "The dashboard body is invalid", 400))
                .when(dashboards).putDashboard(eq("ops-v2"), anyString(), anyMap(), eq(REGION));
        StackResource r = resource();
        r.setPhysicalId("ops");
        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"DashboardName": "ops-v2", "DashboardBody": "not json"}
                """), namedContext("ops")));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(dashboards, never()).deleteDashboards(anyList(), anyString());
    }

    /**
     * An in-place update that put the body and then failed on the tags unwinds itself. The stack
     * keeps the resource it had before the attempt, and that object never carried the snapshot, so
     * a rollback driven from it would skip this provisioner and leave the new body live.
     */
    @Test
    void anInPlaceUpdateThatFailedOnItsTagsPutsTheBodyBack() {
        Dashboard before = new Dashboard("ops", arn("ops"), OLD_BODY);
        before.setTags(new LinkedHashMap<>(Map.of("team", "platform")));
        when(dashboards.getDashboard("ops", REGION)).thenReturn(before);
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("team", "platform"));
        doThrow(new AwsException("InternalServiceError", "boom", 500))
                .when(dashboards).untagResource(arn("ops"), List.of("team"), REGION);

        assertThrows(AwsException.class, () -> provision("""
                {"DashboardName": "ops", "DashboardBody": "{}", "Tags": [{"Key": "env", "Value": "dev"}]}
                """, "ops"));

        verify(dashboards).putDashboard("ops", OLD_BODY, Map.of("team", "platform"), REGION);
    }

    /** The unwind reports the resource restored, so the stack does not call the rollback again. */
    @Test
    void anUnwoundInPlaceUpdateIsMarkedRestored() {
        Dashboard before = new Dashboard("ops", arn("ops"), OLD_BODY);
        before.setTags(new LinkedHashMap<>(Map.of("team", "platform")));
        when(dashboards.getDashboard("ops", REGION)).thenReturn(before);
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("team", "platform"));
        doThrow(new AwsException("InternalServiceError", "boom", 500))
                .when(dashboards).untagResource(arn("ops"), List.of("team"), REGION);

        StackResource r = resource();
        r.setPhysicalId("ops");
        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"DashboardName": "ops", "DashboardBody": "{}", "Tags": [{"Key": "env", "Value": "dev"}]}
                """), namedContext("ops")));

        assertEquals("true", r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.DASHBOARD_UPDATE_SNAPSHOT_ATTR),
                "the snapshot is spent by the unwind");
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    /**
     * A replacement whose rollback could not delete it stays owed. A later update reaches the
     * dashboard only once ContinueUpdateRollback skipped it, and that update's own unwind restores
     * its snapshot and leaves the orphan to the cleanup instead of retrying its delete.
     */
    @Test
    void anUnwindAfterASkippedRollbackRestoresTheBodyAndLeavesTheOrphanOwed() {
        StackResource r = provision("""
                {"DashboardName": "ops-v2", "DashboardBody": "{}"}
                """, "ops");
        doThrow(new AwsException("InternalServiceError", "delete unavailable", 500)).doNothing()
                .when(dashboards).deleteDashboards(List.of("ops-v2"), REGION);
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertEquals("ops", r.getPhysicalId());
        assertEquals("ops-v2", provisioner.updateCleanupPhysicalId(r));
        Dashboard before = new Dashboard("ops", arn("ops"), OLD_BODY);
        before.setTags(new HashMap<>(Map.of("team", "platform")));
        when(dashboards.getDashboard("ops", REGION)).thenReturn(before);
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("team", "platform"));
        doThrow(new AwsException("InternalServiceError", "boom", 500))
                .when(dashboards).untagResource(arn("ops"), List.of("team"), REGION);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"DashboardName": "ops", "DashboardBody": "{}", "Tags": [{"Key": "env", "Value": "dev"}]}
                """), namedContext("ops")));

        verify(dashboards).putDashboard(eq("ops"), eq(OLD_BODY), anyMap(), eq(REGION));
        assertEquals("true", r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        verify(dashboards, times(1)).deleteDashboards(List.of("ops-v2"), REGION);
        assertEquals("ops-v2", provisioner.updateCleanupPhysicalId(r));
    }

    /**
     * An unwind that cannot put the body back keeps the snapshot and records the failure, so the
     * stack ends in UPDATE_ROLLBACK_FAILED instead of claiming the prior dashboard is live.
     */
    @Test
    void anUnwindThatCannotRestoreIsReportedAsARollbackFailure() {
        Dashboard before = new Dashboard("ops", arn("ops"), OLD_BODY);
        before.setTags(new LinkedHashMap<>(Map.of("team", "platform")));
        when(dashboards.getDashboard("ops", REGION)).thenReturn(before);
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("team", "platform"));
        doThrow(new AwsException("InternalServiceError", "boom", 500))
                .when(dashboards).untagResource(arn("ops"), List.of("team"), REGION);
        doThrow(new AwsException("InternalServiceError", "still down", 500))
                .when(dashboards).putDashboard(eq("ops"), eq(OLD_BODY), anyMap(), eq(REGION));

        StackResource r = resource();
        r.setPhysicalId("ops");
        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"DashboardName": "ops", "DashboardBody": "{}", "Tags": [{"Key": "env", "Value": "dev"}]}
                """), namedContext("ops")));

        assertEquals("boom", thrown.getMessage(), "the original failure is what the stack reports");
        assertTrue(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertTrue(r.getAttributes().containsKey(CfnRollback.DASHBOARD_UPDATE_SNAPSHOT_ATTR),
                "the snapshot is kept for the next attempt");
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
    }

    /**
     * The unwind repeats the tag call the update just made, so a service that keeps failing hands
     * back the same exception instance. A throwable cannot suppress itself; the failure is still
     * recorded and the original one still reported.
     */
    @Test
    void anUnwindThatFailsWithTheUpdatesOwnExceptionIsStillRecorded() {
        Dashboard before = new Dashboard("ops", arn("ops"), OLD_BODY);
        before.setTags(new LinkedHashMap<>(Map.of("team", "platform")));
        when(dashboards.getDashboard("ops", REGION)).thenReturn(before);
        when(dashboards.listTagsForResource(arn("ops"), REGION)).thenReturn(Map.of("team", "platform"));
        when(dashboards.putDashboard(eq("ops"), anyString(), anyMap(), eq(REGION))).thenReturn(before);
        AwsException persistent = new AwsException("InternalServiceError", "tags down", 500);
        doThrow(persistent).when(dashboards).tagResource(eq(arn("ops")), anyMap(), eq(REGION));

        StackResource r = resource();
        r.setPhysicalId("ops");
        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"DashboardName": "ops", "DashboardBody": "{}", "Tags": [{"Key": "team", "Value": "data"}]}
                """), namedContext("ops")));

        assertSame(persistent, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        assertEquals("Could not roll back the update of dashboard ops: tags down",
                r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertTrue(r.getAttributes().containsKey(CfnRollback.DASHBOARD_UPDATE_SNAPSHOT_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
    }

    @Test
    void aRejectedBodyLeavesThePriorNameInPlace() {
        doThrow(new AwsException("InvalidParameterInput", "The dashboard body is invalid", 400))
                .when(dashboards).putDashboard(eq("ops-v2"), anyString(), anyMap(), eq(REGION));
        StackResource r = resource();
        r.setPhysicalId("ops");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"DashboardName": "ops-v2", "DashboardBody": "not json"}
                """), namedContext("ops")));

        assertEquals("ops", r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void deleteRemovesTheDashboard() {
        provisioner.delete(TYPE, "ops", REGION);

        verify(dashboards).deleteDashboards(List.of("ops"), REGION);
    }

    @Test
    void deleteToleratesADashboardThatIsAlreadyGone() {
        doThrow(new AwsException("ResourceNotFound", "Dashboard does not exist: ops", 404))
                .when(dashboards).deleteDashboards(List.of("ops"), REGION);

        provisioner.delete(TYPE, "ops", REGION);
    }

    @Test
    void deletePropagatesAnyOtherFailure() {
        doThrow(new AwsException("InternalServiceError", "boom", 500))
                .when(dashboards).deleteDashboards(List.of("ops"), REGION);

        assertThrows(AwsException.class, () -> provisioner.delete(TYPE, "ops", REGION));
    }

    @Test
    void deleteIgnoresAMissingId() {
        provisioner.delete(TYPE, null, REGION);
        provisioner.delete(TYPE, " ", REGION);

        verifyNoInteractions(dashboards);
    }
}
