package io.floci.aws.services.mwaa;

import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.IdentityCenterConfiguration;
import io.floci.aws.services.mwaa.model.TeamConfig;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.DeviceCode;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.Role;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.SignInException;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssooidc.SsoOidcService;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

    private Environment environment(String storeId, Map<String, String> options) {
        Environment environment = new Environment();
        environment.setName("sso-env");
        environment.setAccountId(ACCOUNT);
        environment.setIdentityCenterConfiguration(new IdentityCenterConfiguration(START_URL, storeId));
        environment.setAirflowConfigurationOptions(new HashMap<>(options));
        return environment;
    }

    private IdentityCenterSignIn signIn(String storeId, String region, Map<String, String> options) {
        return identityCenter.signInTo(environment(storeId, options), region);
    }

    private IdentityCenterSignIn signIn() {
        return signIn(ssoAdmin.getIdentityStoreId(), region(), Map.of());
    }

    private IdentityCenterUsers users() {
        return new IdentityCenterUsers(ssoAdmin, identityStore);
    }

    private String user(String name) {
        return users().user(name + "-" + suffix);
    }

    private String groupOf(String userId, String name) {
        return users().groupOf(userId, name + "-" + suffix);
    }

    private void assign(String permissionSet, String session, String account, String principalId, String type) {
        users().assign(permissionSet, session, account, principalId, type);
    }

    @Test
    void aConfirmedCodeGivesTheUsersPermissionSetsForTheEnvironmentsAccount() {
        String userId = user("mary");
        assign("Direct" + suffix, "PT2H", ACCOUNT, userId, "USER");
        assign("Group" + suffix, "PT12H", ACCOUNT, groupOf(userId, "mwaa"), "GROUP");
        assign("Other" + suffix, "PT1H", "444444444444", userId, "USER");
        IdentityCenterSignIn signIn = signIn(ssoAdmin.getIdentityStoreId(), region(),
                Map.of("aws_mwaa.session_duration_minutes", "180"));

        DeviceCode code = signIn.start();
        assertTrue(code.verificationUri().endsWith("/device?user_code=" + code.userCode()), code.verificationUri());
        assertEquals(Optional.empty(), signIn.user(code));
        assertEquals(Optional.empty(), signIn.user(code));
        oidc.authorizeDevice(code.userCode(), userId);

        // Each lasts as long as the shorter of its own session and the environment's option.
        List<Role> roles = signIn.user(code).orElseThrow().roles();
        assertEquals(Map.of("Direct" + suffix, Duration.ofHours(2), "Group" + suffix, Duration.ofHours(3)),
                Map.of(roles.get(0).name(), roles.get(0).session(), roles.get(1).name(), roles.get(1).session()));
        assertEquals(2, roles.size());
        assertThrows(SignInException.class, () -> signIn.user(code));
    }

    @Test
    void aUserIsInTheTeamsNamedExactlyAsTheirGroups() {
        String userId = user("ana");
        assign("Teams" + suffix, "PT1H", ACCOUNT, userId, "USER");
        groupOf(userId, "ml-ops");
        groupOf(userId, "Analytics");
        groupOf(userId, "no-team");
        groupOf(user("other"), "finance");
        TeamConfig folder = new TeamConfig("arn:aws:s3:::teams", "dags/");
        Environment environment = environment(ssoAdmin.getIdentityStoreId(), Map.of());
        environment.setTeams(Map.of("ml-ops-" + suffix, folder, "analytics-" + suffix, folder,
                "finance-" + suffix, folder));
        IdentityCenterSignIn signIn = identityCenter.signInTo(environment, region());

        DeviceCode code = signIn.start();
        oidc.authorizeDevice(code.userCode(), userId);

        assertEquals(Set.of("ml-ops-" + suffix), signIn.user(code).orElseThrow().teams());
    }

    @Test
    void aUserWithoutAPermissionSetForTheAccountOrThatIsUnknownIsRefused() {
        IdentityCenterSignIn signIn = signIn();
        DeviceCode unassigned = signIn.start();
        oidc.authorizeDevice(unassigned.userCode(), user("john"));
        DeviceCode nobody = signIn.start();
        oidc.authorizeDevice(nobody.userCode(), null);

        assertEquals("Your account does not have access to this Airflow environment. Contact your administrator.",
                assertThrows(SignInException.class, () -> signIn.user(unassigned)).getMessage());
        assertEquals("Could not look up your user information from IAM Identity Center.",
                assertThrows(SignInException.class, () -> signIn.user(nobody)).getMessage());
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
