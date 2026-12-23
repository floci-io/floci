package io.floci.aws.services.mwaa;

import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.IdentityCenterConfiguration;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.DeviceCode;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.Role;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.SignInException;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssooidc.SsoOidcService;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An environment's sign-in against Floci's IAM Identity Center: its users, groups, Permission Sets and codes. */
@QuarkusTest
class MwaaIdentityCenterIntegrationTest {

    private static final String ACCOUNT = "333333333333";
    private static final String START_URL = "https://example.awsapps.com/start";

    @Inject
    ObjectMapper mapper;

    @Inject
    MwaaIdentityCenter identityCenter;

    @Inject
    SsoAdminService ssoAdmin;

    @Inject
    IdentityStoreService identityStore;

    @Inject
    SsoOidcService oidc;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);

    private String region() {
        return ssoAdmin.instanceOfIdentityStore(ssoAdmin.getIdentityStoreId()).orElseThrow().primaryRegion();
    }

    private IdentityCenterSignIn signIn(String storeId, String region, Map<String, String> options) {
        Environment environment = new Environment();
        environment.setName("sso-env");
        environment.setAccountId(ACCOUNT);
        environment.setIdentityCenterConfiguration(new IdentityCenterConfiguration(START_URL, storeId));
        environment.setAirflowConfigurationOptions(new HashMap<>(options));
        return identityCenter.signInTo(environment, region);
    }

    private IdentityCenterSignIn signIn() {
        return signIn(ssoAdmin.getIdentityStoreId(), region(), Map.of());
    }

    private String user(String name) {
        ObjectNode request = mapper.createObjectNode();
        request.put("IdentityStoreId", ssoAdmin.getIdentityStoreId());
        request.put("UserName", name + "-" + suffix);
        return identityStore.createUser(request).userId();
    }

    private String groupOf(String userId) {
        ObjectNode group = mapper.createObjectNode();
        group.put("IdentityStoreId", ssoAdmin.getIdentityStoreId());
        group.put("DisplayName", "mwaa-" + suffix);
        String groupId = identityStore.createGroup(group).groupId();
        ObjectNode membership = mapper.createObjectNode();
        membership.put("IdentityStoreId", ssoAdmin.getIdentityStoreId());
        membership.put("GroupId", groupId);
        membership.putObject("MemberId").put("UserId", userId);
        identityStore.createMembership(membership);
        return groupId;
    }

    private void assign(String permissionSet, String session, String account, String principalId, String type) {
        ObjectNode request = mapper.createObjectNode();
        request.put("InstanceArn", ssoAdmin.getInstanceArn());
        request.put("Name", permissionSet);
        request.put("SessionDuration", session);
        ObjectNode assignment = mapper.createObjectNode();
        assignment.put("InstanceArn", ssoAdmin.getInstanceArn());
        assignment.put("PermissionSetArn", ssoAdmin.createPermissionSet(request).arn());
        assignment.put("TargetId", account);
        assignment.put("TargetType", "AWS_ACCOUNT");
        assignment.put("PrincipalId", principalId);
        assignment.put("PrincipalType", type);
        ssoAdmin.createAssignment(assignment);
    }

    @Test
    void aConfirmedCodeGivesTheUsersPermissionSetsForTheEnvironmentsAccount() {
        String userId = user("mary");
        assign("Direct" + suffix, "PT2H", ACCOUNT, userId, "USER");
        assign("Group" + suffix, "PT12H", ACCOUNT, groupOf(userId), "GROUP");
        assign("Other" + suffix, "PT1H", "444444444444", userId, "USER");
        IdentityCenterSignIn signIn = signIn(ssoAdmin.getIdentityStoreId(), region(),
                Map.of("aws_mwaa.session_duration_minutes", "180"));

        DeviceCode code = signIn.start();
        assertTrue(code.verificationUri().endsWith("/device?user_code=" + code.userCode()), code.verificationUri());
        assertEquals(Optional.empty(), signIn.roles(code));
        assertEquals(Optional.empty(), signIn.roles(code));
        oidc.authorizeDevice(code.userCode(), userId);

        // Each lasts as long as the shorter of its own session and the environment's option.
        List<Role> roles = signIn.roles(code).orElseThrow();
        assertEquals(Map.of("Direct" + suffix, Duration.ofHours(2), "Group" + suffix, Duration.ofHours(3)),
                Map.of(roles.get(0).name(), roles.get(0).session(), roles.get(1).name(), roles.get(1).session()));
        assertEquals(2, roles.size());
        assertThrows(SignInException.class, () -> signIn.roles(code));
    }

    @Test
    void aUserWithoutAPermissionSetForTheAccountOrThatIsUnknownIsRefused() {
        IdentityCenterSignIn signIn = signIn();
        DeviceCode unassigned = signIn.start();
        oidc.authorizeDevice(unassigned.userCode(), user("john"));
        DeviceCode nobody = signIn.start();
        oidc.authorizeDevice(nobody.userCode(), null);

        assertEquals("Your account does not have access to this Airflow environment. Contact your administrator.",
                assertThrows(SignInException.class, () -> signIn.roles(unassigned)).getMessage());
        assertEquals("Could not look up your user information from IAM Identity Center.",
                assertThrows(SignInException.class, () -> signIn.roles(nobody)).getMessage());
    }

    @Test
    void aSignInNeedsTheInstanceOfTheIdentityStoreInTheEnvironmentsRegion() {
        IdentityCenterSignIn otherStore = signIn("d-0000000000", region(), Map.of());
        IdentityCenterSignIn otherRegion = signIn(ssoAdmin.getIdentityStoreId(), "ap-southeast-3", Map.of());

        assertEquals("Unable to start sign-in",
                assertThrows(SignInException.class, otherStore::start).getMessage());
        assertEquals("Could not connect to AWS IAM Identity Center. This is likely a temporary issue. "
                + "Please try again.", assertThrows(SignInException.class, otherRegion::start).getMessage());
    }
}
