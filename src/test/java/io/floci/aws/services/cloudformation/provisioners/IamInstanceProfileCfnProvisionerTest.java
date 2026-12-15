package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.InstanceProfile;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::IAM::InstanceProfile} in isolation: Ref is the name, Fn::GetAtt Arn is the arn, Path
 * and Roles are applied, a role swap reconciles in place, a createOnly change (name, or path on an
 * auto-named profile, or a dropped name) replaces the profile and marks the old one for cleanup, a
 * path change that keeps an explicit name is refused by CloudFormation, a missing Roles is
 * rejected, and delete detaches roles before removing the profile, tolerating a pairing another
 * caller detached first while still stopping where the profile itself has gone.
 */
class IamInstanceProfileCfnProvisionerTest {

    private static final String TYPE = "AWS::IAM::InstanceProfile";
    private static final String AUTO_NAMED = "{\"Roles\": [\"app-role\"]}";
    private static final String NAMED_WEB = "{\"InstanceProfileName\": \"web\", \"Roles\": [\"app-role\"]}";
    private static final String NAMED_OLD = "{\"InstanceProfileName\": \"old\", \"Roles\": [\"app-role\"]}";
    private static final String NAMED_NEW = "{\"InstanceProfileName\": \"new\", \"Roles\": [\"app-role\"]}";
    private static final String OLD_ROLE = "{\"InstanceProfileName\": \"web\", \"Roles\": [\"old-role\"]}";
    private static final String NEW_ROLE = "{\"InstanceProfileName\": \"web\", \"Roles\": [\"new-role\"]}";

    private final IamService iam = mock(IamService.class);
    private final IamInstanceProfileCfnProvisioner provisioner = new IamInstanceProfileCfnProvisioner(iam);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void publishesNameArnAndAttachesTheRole() throws Exception {
        when(iam.createInstanceProfile("web", "/")).thenReturn(profile("web", "/"));

        StackResource r = resource();
        provisioner.provision(r, props(NAMED_WEB), ctx());

        assertEquals("web", r.getPhysicalId());
        assertEquals(Set.of("Arn"), r.getAttributes().keySet());
        assertEquals("arn:aws:iam::000000000000:instance-profile/web", r.getAttributes().get("Arn"));
        verify(iam).addRoleToInstanceProfile("web", "app-role");
    }

    @Test
    void appliesTheDeclaredPath() throws Exception {
        when(iam.createInstanceProfile("web", "/team/")).thenReturn(profile("web", "/team/"));

        StackResource r = resource();
        provisioner.provision(r, props("""
                {"InstanceProfileName": "web", "Path": "/team/", "Roles": ["app-role"]}
                """), ctx());

        verify(iam).createInstanceProfile("web", "/team/");
        verify(iam).addRoleToInstanceProfile("web", "app-role");
    }

    @Test
    void absentNameIsGeneratedFromStackAndLogicalId() throws Exception {
        when(iam.createInstanceProfile(anyString(), eq("/"))).thenReturn(profile("generated", "/"));

        StackResource r = resource();
        provisioner.provision(r, props(AUTO_NAMED), ctx());

        assertTrue(r.getPhysicalId().matches("my-stack-Profile-[0-9a-f]{12}"), r.getPhysicalId());
    }

    @Test
    void missingRolesIsRejected() {
        StackResource r = resource();
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props("{\"InstanceProfileName\": \"web\"}"), ctx()));
        assertEquals("ValidationError", failure.getErrorCode());
        verify(iam, never()).createInstanceProfile(anyString(), anyString());
    }

    @Test
    void changingTheRoleOnUpdateSwapsItInPlace() throws Exception {
        InstanceProfile existing = profile("web", "/");
        existing.getRoleNames().add("old-role");
        when(iam.createInstanceProfile("web", "/"))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getInstanceProfile("web")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("web");
        provisioner.provision(r, props(NEW_ROLE), standalone("web", props(OLD_ROLE)));

        assertEquals("web", r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertNull(provisioner.updateCleanupPhysicalId(r));
        InOrder order = inOrder(iam);
        order.verify(iam).removeRoleFromInstanceProfile("web", "old-role");
        order.verify(iam).addRoleToInstanceProfile("web", "new-role");
    }

    @Test
    void changingThePathOnANamedProfileIsRefusedBeforeModifyingIam() throws Exception {
        when(iam.getInstanceProfile("web")).thenReturn(profile("web", "/"));

        StackResource r = resource();
        r.setPhysicalId("web");
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props("""
                        {"InstanceProfileName": "web", "Path": "/team/", "Roles": ["app-role"]}
                        """), standalone("web", props(NAMED_WEB))));
        assertAll(
                () -> assertEquals("ValidationError", failure.getErrorCode()),
                () -> assertEquals("CloudFormation cannot update a stack when a custom-named resource requires "
                        + "replacing. Rename web and update the stack again.", failure.getMessage()),
                () -> verify(iam, never()).createInstanceProfile(anyString(), anyString()),
                () -> verify(iam, never()).addRoleToInstanceProfile(anyString(), anyString()),
                () -> verify(iam, never()).removeRoleFromInstanceProfile(anyString(), anyString()),
                () -> verify(iam, never()).deleteInstanceProfile(anyString()));
    }

    @Test
    void droppingTheExplicitNameReplacesWithAGeneratedName() throws Exception {
        when(iam.getInstanceProfile("web")).thenReturn(profile("web", "/"));
        when(iam.createInstanceProfile(anyString(), eq("/")))
                .thenAnswer(inv -> profile(inv.getArgument(0), "/"));
        StackResource r = resource();
        JsonNode previous = props(NAMED_WEB);
        provisioner.provision(r, previous, ctx());
        assertEquals("web", r.getPhysicalId());

        provisioner.provision(r, props(AUTO_NAMED), standalone("web", previous));

        assertTrue(r.getPhysicalId().matches("my-stack-Profile-[0-9a-f]{12}"), r.getPhysicalId());
        verify(iam).createInstanceProfile(r.getPhysicalId(), "/");
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("web", provisioner.updateCleanupPhysicalId(r));
    }

    /**
     * The generated-name shape is not a reliable "was it explicit" signal: past 128 characters the
     * {@code <stack>-<logicalId>-} prefix is truncated and only the suffix survives, so an
     * auto-named profile in a long-named stack must still read as auto-named on a no-op update, or
     * every UpdateStack would replace it.
     */
    @Test
    void anAutoNamedProfileInALongNamedStackIsNotReplacedOnANoOpUpdate() throws Exception {
        String stackName = "a".repeat(120);
        when(iam.createInstanceProfile(anyString(), eq("/")))
                .thenAnswer(inv -> profile(inv.getArgument(0), "/"));
        StackResource r = resource();
        JsonNode properties = props(AUTO_NAMED);
        provisioner.provision(r, properties, ctx(stackName, null, null));
        String generated = r.getPhysicalId();
        assertEquals(128, generated.length());
        assertTrue(generated.matches("a{115}-[0-9a-f]{12}"), generated);
        when(iam.getInstanceProfile(generated)).thenReturn(profile(generated, "/"));

        provisioner.provision(r, properties, ctx(stackName, generated, properties));

        assertEquals(generated, r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertNull(provisioner.updateCleanupPhysicalId(r));
        verify(iam, never()).deleteInstanceProfile(anyString());
    }

    @Test
    void aPriorProfileKeepsItsNameWhenNeitherTemplateDeclaresOne() throws Exception {
        when(iam.getInstanceProfile("web")).thenReturn(profile("web", "/"));
        when(iam.createInstanceProfile("web", "/")).thenReturn(profile("web", "/"));
        StackResource r = resource();
        r.setPhysicalId("web");

        JsonNode properties = props(AUTO_NAMED);
        provisioner.provision(r, properties, standalone("web", properties));

        assertEquals("web", r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertNull(provisioner.updateCleanupPhysicalId(r));
        verify(iam, never()).deleteInstanceProfile(anyString());
    }

    @Test
    void anUnchangedUpdateRecreatesADeletedProfileUnderItsPriorName() throws Exception {
        String priorName = "my-stack-Profile-0123456789ab";
        when(iam.getInstanceProfile(priorName)).thenThrow(new AwsException("NoSuchEntity", "gone", 404));
        when(iam.createInstanceProfile(priorName, "/")).thenReturn(profile(priorName, "/"));
        StackResource r = resource();
        r.setPhysicalId(priorName);
        JsonNode properties = props(AUTO_NAMED);

        provisioner.provision(r, properties, standalone(priorName, properties));

        assertEquals(priorName, r.getPhysicalId());
        verify(iam).createInstanceProfile(priorName, "/");
        verify(iam).addRoleToInstanceProfile(priorName, "app-role");
        assertNull(provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void changingTheNameOnUpdateReplacesTheProfileAndMarksTheOldForCleanup() throws Exception {
        when(iam.getInstanceProfile("old")).thenReturn(profile("old", "/"));
        when(iam.createInstanceProfile("new", "/")).thenReturn(profile("new", "/"));

        StackResource r = resource();
        r.setPhysicalId("old");
        r.getAttributes().put("Arn", "arn:aws:iam::000000000000:instance-profile/old");
        provisioner.provision(r, props(NAMED_NEW), standalone("old", props(NAMED_OLD)));

        assertEquals("new", r.getPhysicalId());
        assertEquals("arn:aws:iam::000000000000:instance-profile/new", r.getAttributes().get("Arn"));
        verify(iam).createInstanceProfile("new", "/");
        verify(iam).addRoleToInstanceProfile("new", "app-role");
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("old", provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void changingThePathOnAnAutoNamedProfileReplacesWithAFreshName() throws Exception {
        String priorName = "my-stack-Profile-0123456789ab";
        when(iam.getInstanceProfile(priorName)).thenReturn(profile(priorName, "/"));
        when(iam.createInstanceProfile(anyString(), eq("/team/")))
                .thenAnswer(inv -> profile(inv.getArgument(0), "/team/"));

        StackResource r = resource();
        r.setPhysicalId(priorName);
        provisioner.provision(r, props("{\"Path\": \"/team/\", \"Roles\": [\"app-role\"]}"),
                standalone(priorName, props(AUTO_NAMED)));

        assertTrue(r.getPhysicalId().matches("my-stack-Profile-[0-9a-f]{12}"), r.getPhysicalId());
        assertNotEquals(priorName, r.getPhysicalId());
        verify(iam).createInstanceProfile(r.getPhysicalId(), "/team/");
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(priorName, provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void completingAReplacingUpdateDeletesTheDisplacedProfile() throws Exception {
        when(iam.getInstanceProfile("old")).thenReturn(profile("old", "/"));
        when(iam.createInstanceProfile("new", "/")).thenReturn(profile("new", "/"));
        StackResource r = resource();
        r.setPhysicalId("old");
        provisioner.provision(r, props(NAMED_NEW), standalone("old", props(NAMED_OLD)));
        verify(iam, never()).deleteInstanceProfile(anyString());

        UpdateCleanupResult result = provisioner.completeUpdate(r);

        assertTrue(result.applicable() && result.complete());
        verify(iam).deleteInstanceProfile("old");
        verify(iam, never()).deleteInstanceProfile("new");
    }

    @Test
    void aCreateCollisionOutsideAnUpdatePropagates() throws Exception {
        when(iam.createInstanceProfile("web", "/"))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));

        StackResource r = resource();
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props("""
                        {"InstanceProfileName": "web", "Roles": ["app-role"]}
                        """), ctx()));
        assertEquals("EntityAlreadyExists", failure.getErrorCode());
    }

    @Test
    void deleteDetachesRolesThenRemovesTheProfile() {
        InstanceProfile withRole = profile("web", "/");
        withRole.getRoleNames().add("app-role");
        when(iam.getInstanceProfile("web")).thenReturn(withRole);

        provisioner.delete(TYPE, "web", "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).removeRoleFromInstanceProfile("web", "app-role");
        order.verify(iam).deleteInstanceProfile("web");
    }

    @Test
    void deleteToleratesAProfileAlreadyGone() {
        when(iam.getInstanceProfile("web")).thenThrow(new AwsException("NoSuchEntity", "gone", 404));

        assertDoesNotThrow(() -> provisioner.delete(TYPE, "web", "us-east-1"));
    }

    @Test
    void deletePropagatesADeleteConflict() {
        when(iam.getInstanceProfile("web")).thenReturn(profile("web", "/"));
        doThrow(new AwsException("DeleteConflict", "roles attached", 409))
                .when(iam).deleteInstanceProfile("web");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(TYPE, "web", "us-east-1"));
        assertEquals("DeleteConflict", failure.getErrorCode());
    }

    @Test
    void deleteToleratesAPairingDetachedWhileTheProfileStands() {
        InstanceProfile withRole = profile("web", "/");
        withRole.getRoleNames().add("app-role");
        when(iam.getInstanceProfile("web")).thenReturn(withRole);
        doThrow(new AwsException("NoSuchEntity",
                "Role app-role in Instance Profile web cannot be found.", 404))
                .when(iam).removeRoleFromInstanceProfile("web", "app-role");

        assertDoesNotThrow(() -> provisioner.delete(TYPE, "web", "us-east-1"));

        verify(iam).deleteInstanceProfile("web");
    }

    @Test
    void deleteStopsWhereTheProfileWentWithThePairing() {
        InstanceProfile withRole = profile("web", "/");
        withRole.getRoleNames().add("app-role");
        when(iam.getInstanceProfile("web")).thenReturn(withRole)
                .thenThrow(new AwsException("NoSuchEntity", "gone", 404));
        doThrow(new AwsException("NoSuchEntity", "gone", 404))
                .when(iam).removeRoleFromInstanceProfile("web", "app-role");

        assertDoesNotThrow(() -> provisioner.delete(TYPE, "web", "us-east-1"));

        verify(iam, never()).deleteInstanceProfile("web");
    }

    @Test
    void aPairingDetachedDuringAnUpdateDoesNotStopTheReconcile() throws Exception {
        InstanceProfile existing = profile("web", "/");
        existing.getRoleNames().add("old-role");
        when(iam.createInstanceProfile("web", "/"))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getInstanceProfile("web")).thenReturn(existing);
        doThrow(new AwsException("NoSuchEntity",
                "Role old-role in Instance Profile web cannot be found.", 404))
                .when(iam).removeRoleFromInstanceProfile("web", "old-role");

        StackResource r = resource();
        r.setPhysicalId("web");
        provisioner.provision(r, props(NEW_ROLE), standalone("web", props(OLD_ROLE)));

        verify(iam).addRoleToInstanceProfile("web", "new-role");
    }

    private ProvisionContext ctx() {
        return standalone(null, null);
    }

    private ProvisionContext ctx(String stackName, String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine =
                CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", stackName, mapper, null);
        return new ProvisionContext(engine, "us-east-1", "000000000000", stackName, priorPhysicalId,
                event -> {}, priorProperties);
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
    }

    private static InstanceProfile profile(String name, String path) {
        InstanceProfile profile = new InstanceProfile();
        profile.setInstanceProfileName(name);
        profile.setPath(path);
        profile.setArn("arn:aws:iam::000000000000:instance-profile/" + name);
        profile.setRoleNames(new ArrayList<>());
        return profile;
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Profile");
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>());
        return r;
    }
}
