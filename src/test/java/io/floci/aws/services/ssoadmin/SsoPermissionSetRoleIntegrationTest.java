package io.floci.aws.services.ssoadmin;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.ssoadmin.model.PermissionSetProvisioning;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import io.floci.aws.services.ssooidc.SsoOidcService;
import io.floci.aws.services.ssooidc.model.DeviceAuthorization;
import io.floci.aws.services.ssooidc.model.RegisteredClient;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.IamException;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.SsmException;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityResponse;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Permission-set provisioning must produce the IAM identity used by portal credentials (#8219). */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsoPermissionSetRoleIntegrationTest {

    private static final String TARGET = "000000008219";
    private static final String OTHER = "000000008220";
    private static final String AWS_POLICY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String OTHER_AWS_POLICY = "arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess";
    private static final String ROLE_PATH = "/aws-reserved/sso.amazonaws.com/";
    private static final String ALLOW_GET = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Action":"ssm:GetParameter","Resource":"*"}]}""";
    private static final String ALLOW_ALL = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";

    @Inject
    ObjectMapper mapper;

    @Inject
    SsoAdminService admin;

    @Inject
    IdentityStoreService identityStore;

    @Inject
    SsoOidcService oidc;

    @Inject
    IamService iamService;

    @Inject
    StorageFactory storageFactory;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void provisionCreatesTargetAccountRoleAndSynchronizesPoliciesWithoutReplacingItsIdentity() throws Exception {
        String name = "Provision" + suffix();
        String permissionSet = permissionSet(name);
        IamClient target = iam(TARGET);
        IamClient management = iam("test");
        String customerName = "Customer" + suffix();
        String customer = policy(target, customerName, "/team/");
        policy(management, customerName, "/team/");
        String boundaryName = "Boundary" + suffix();
        String boundary = policy(target, boundaryName, "/team/");
        String replacement = policy(target, "Replacement" + suffix(), "/team/");
        trackRoles(target, name);

        managedPolicy("AttachManagedPolicyToPermissionSet", permissionSet, AWS_POLICY);
        customerPolicy("AttachCustomerManagedPolicyReferenceToPermissionSet", permissionSet,
                customerName.toLowerCase(Locale.ROOT), "/team/");
        inlinePolicy(permissionSet, ALLOW_GET);
        customerBoundary(permissionSet, boundaryName, "/team/");

        provision(permissionSet, TARGET);
        Role first = provisionedRole(target, name);
        assertEquals(ROLE_PATH, first.path());
        assertEquals("arn:aws:iam::" + TARGET + ":role" + ROLE_PATH + first.roleName(), first.arn());
        assertEquals(Set.of(AWS_POLICY, customer), attachedPolicies(target, first));
        assertEquals(boundary, first.permissionsBoundary().permissionsBoundaryArn());
        List<String> inlineNames = target.listRolePolicies(r -> r.roleName(first.roleName())).policyNames();
        assertEquals(1, inlineNames.size());
        assertEquals(mapper.readTree(ALLOW_GET), mapper.readTree(URLDecoder.decode(
                target.getRolePolicy(r -> r.roleName(first.roleName()).policyName(inlineNames.getFirst()))
                        .policyDocument(), StandardCharsets.UTF_8)));
        assertTrue(roles(management, name).isEmpty(), "Provisioning must not create the role in the management account");
        assertTrue(roles(iam(OTHER), name).isEmpty(), "Provisioning must not leak into another target account");

        managedPolicy("DetachManagedPolicyFromPermissionSet", permissionSet, AWS_POLICY);
        managedPolicy("AttachManagedPolicyToPermissionSet", permissionSet, OTHER_AWS_POLICY);
        customerPolicy("DetachCustomerManagedPolicyReferenceFromPermissionSet", permissionSet,
                customerName.toLowerCase(Locale.ROOT), "/team/");
        customerPolicy("AttachCustomerManagedPolicyReferenceToPermissionSet", permissionSet,
                replacement.substring(replacement.lastIndexOf('/') + 1), "/team/");
        successful("DeleteInlinePolicyFromPermissionSet", request(permissionSet));
        successful("DeletePermissionsBoundaryFromPermissionSet", request(permissionSet));
        provision(permissionSet, TARGET);

        Role updated = provisionedRole(target, name);
        assertEquals(first.roleName(), updated.roleName());
        assertEquals(first.roleId(), updated.roleId());
        assertEquals(first.arn(), updated.arn());
        assertEquals(Set.of(OTHER_AWS_POLICY, replacement), attachedPolicies(target, updated));
        assertTrue(target.listRolePolicies(r -> r.roleName(updated.roleName())).policyNames().isEmpty());
        assertNull(updated.permissionsBoundary());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingTargetCustomerPolicyFailsRatherThanCopyingManagementPolicy(boolean wrongTargetPath) {
        String name = "Missing" + suffix();
        String permissionSet = permissionSet(name);
        String customerName = "ManagementOnly" + suffix();
        IamClient target = iam(TARGET);
        policy(iam("test"), customerName, "/required/");
        if (wrongTargetPath) {
            policy(target, customerName, "/different/");
        }
        trackRoles(target, name);
        customerPolicy("AttachCustomerManagedPolicyReferenceToPermissionSet", permissionSet,
                customerName, "/required/");

        failedProvision(permissionSet, TARGET);

        assertTrue(roles(target, name).isEmpty());
        assertFalse(target.listPolicies().policies().stream().anyMatch(p ->
                p.policyName().equalsIgnoreCase(customerName) && p.path().equals("/required/")),
                "Identity Center must require an existing target policy, not copy the management policy");
        ObjectNode list = request(permissionSet);
        list.put("AccountId", TARGET);
        sso("ListPermissionSetsProvisionedToAccount", list).then().statusCode(200)
                .body("PermissionSets", not(hasItem(permissionSet)));

        String principal = UUID.randomUUID().toString();
        ObjectNode assignment = request(permissionSet).put("TargetId", TARGET).put("TargetType", "AWS_ACCOUNT")
                .put("PrincipalType", "USER").put("PrincipalId", principal);
        sso("CreateAccountAssignment", assignment).then().statusCode(200)
                .body("AccountAssignmentCreationStatus.Status", equalTo("FAILED"))
                .body("AccountAssignmentCreationStatus.FailureReason", not(emptyOrNullString()));
        sso("ListAccountAssignments", request(permissionSet).put("AccountId", TARGET)).then().statusCode(200)
                .body("AccountAssignments.PrincipalId", not(hasItem(principal)));
    }

    @Test
    void missingCustomerManagedBoundaryFailsBeforeCreatingTheRole() {
        String name = "MissingBoundary" + suffix();
        String permissionSet = permissionSet(name);
        String boundaryName = "ManagementBoundary" + suffix();
        policy(iam("test"), boundaryName, "/boundaries/");
        IamClient target = iam(TARGET);
        trackRoles(target, name);
        customerBoundary(permissionSet, boundaryName, "/boundaries/");

        failedProvision(permissionSet, TARGET);

        assertTrue(roles(target, name).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Version\":\"2012-10-17\",\"Statement\":[", " \n\t"})
    void malformedInlinePolicyReprovisionRetainsThePreviouslyProvisionedRoleAndPolicies(String invalidInline)
            throws Exception {
        String name = "Rollback" + suffix();
        String permissionSet = permissionSet(name);
        IamClient target = iam(TARGET);
        trackRoles(target, name);
        managedPolicy("AttachManagedPolicyToPermissionSet", permissionSet, AWS_POLICY);
        inlinePolicy(permissionSet, ALLOW_GET);
        provision(permissionSet, TARGET);
        Role first = provisionedRole(target, name);
        List<String> inlineNames = target.listRolePolicies(r -> r.roleName(first.roleName())).policyNames();
        assertEquals(1, inlineNames.size());

        managedPolicy("DetachManagedPolicyFromPermissionSet", permissionSet, AWS_POLICY);
        managedPolicy("AttachManagedPolicyToPermissionSet", permissionSet, OTHER_AWS_POLICY);
        if (invalidInline.isBlank()) {
            sso("PutInlinePolicyToPermissionSet", request(permissionSet).put("InlinePolicy", invalidInline))
                    .then().statusCode(400).body("__type", equalTo("ValidationException"));
        } else {
            inlinePolicy(permissionSet, invalidInline);
            failedProvision(permissionSet, TARGET);
        }

        Role retained = provisionedRole(target, name);
        assertEquals(first.arn(), retained.arn());
        assertEquals(first.roleId(), retained.roleId());
        assertEquals(Set.of(AWS_POLICY), attachedPolicies(target, retained));
        assertEquals(inlineNames, target.listRolePolicies(r -> r.roleName(retained.roleName())).policyNames());
        assertEquals(mapper.readTree(ALLOW_GET), mapper.readTree(URLDecoder.decode(
                target.getRolePolicy(r -> r.roleName(retained.roleName()).policyName(inlineNames.getFirst()))
                        .policyDocument(), StandardCharsets.UTF_8)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void managedPoliciesFromAnotherPartitionCannotBeProvisionedIntoACommercialAccount(boolean boundary) {
        String name = "WrongPartition" + suffix();
        String permissionSet = permissionSet(name);
        IamClient target = iam(TARGET);
        trackRoles(target, name);
        String chinaPolicy = "arn:aws-cn:iam::aws:policy/AdministratorAccess";
        if (boundary) {
            ObjectNode body = request(permissionSet);
            body.putObject("PermissionsBoundary").put("ManagedPolicyArn", chinaPolicy);
            successful("PutPermissionsBoundaryToPermissionSet", body);
        } else {
            managedPolicy("AttachManagedPolicyToPermissionSet", permissionSet, chinaPolicy);
        }

        failedProvision(permissionSet, TARGET);

        assertTrue(roles(target, name).isEmpty(), "A policy from another partition must not produce a target role");
    }

    @Test
    void deletingTheLastAssignmentRemovesTheRoleAndReassignmentGeneratesANewIdentity() {
        String name = "Reassign" + suffix();
        String permissionSet = permissionSet(name);
        IamClient target = iam(TARGET);
        trackRoles(target, name);
        ObjectNode firstAssignment = assignment(permissionSet, UUID.randomUUID().toString());
        ObjectNode secondAssignment = assignment(permissionSet, UUID.randomUUID().toString());
        sso("CreateAccountAssignment", firstAssignment).then().statusCode(200)
                .body("AccountAssignmentCreationStatus.Status", equalTo("SUCCEEDED"));
        sso("CreateAccountAssignment", secondAssignment).then().statusCode(200)
                .body("AccountAssignmentCreationStatus.Status", equalTo("SUCCEEDED"));
        Role first = provisionedRole(target, name);

        sso("DeleteAccountAssignment", firstAssignment).then().statusCode(200)
                .body("AccountAssignmentDeletionStatus.Status", equalTo("SUCCEEDED"));
        assertEquals(first.roleId(), provisionedRole(target, name).roleId());
        sso("DeleteAccountAssignment", secondAssignment).then().statusCode(200)
                .body("AccountAssignmentDeletionStatus.Status", equalTo("SUCCEEDED"));
        assertTrue(roles(target, name).isEmpty(), "The last assignment must remove the generated IAM role");

        sso("CreateAccountAssignment", firstAssignment).then().statusCode(200)
                .body("AccountAssignmentCreationStatus.Status", equalTo("SUCCEEDED"));
        cleanup.register(() -> successful("DeleteAccountAssignment", firstAssignment));
        Role recreated = provisionedRole(target, name);
        assertNotEquals(first.roleName(), recreated.roleName());
        assertNotEquals(first.roleId(), recreated.roleId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theAccountCannotChangeAnAssignmentsRoleAndDeletingTheSsoRecordsRemovesIt(boolean deletePermissionSet) {
        String name = "ProtectedRole" + suffix();
        String permissionSet = permissionSet(name);
        IamClient target = iam(TARGET);
        trackRoles(target, name);
        ObjectNode assignment = assignment(permissionSet, UUID.randomUUID().toString());
        sso("CreateAccountAssignment", assignment).then().statusCode(200)
                .body("AccountAssignmentCreationStatus.Status", equalTo("SUCCEEDED"));
        Role original = provisionedRole(target, name);
        String protectedRole = "Cannot perform the operation on the protected role '" + original.roleName()
                + "' - this role is only modifiable by AWS";
        IamException delete = assertThrows(IamException.class,
                () -> target.deleteRole(r -> r.roleName(original.roleName())));
        assertEquals("UnmodifiableEntity", delete.awsErrorDetails().errorCode());
        assertEquals(protectedRole, delete.awsErrorDetails().errorMessage());
        IamException attach = assertThrows(IamException.class,
                () -> target.attachRolePolicy(r -> r.roleName(original.roleName()).policyArn(AWS_POLICY)));
        assertEquals("UnmodifiableEntity", attach.awsErrorDetails().errorCode());
        assertEquals(protectedRole, attach.awsErrorDetails().errorMessage());
        assertEquals(original.roleId(), provisionedRole(target, name).roleId());

        if (deletePermissionSet) {
            successful("DeletePermissionSet", request(permissionSet));
            sso("DescribePermissionSet", request(permissionSet)).then().statusCode(400)
                    .body("__type", equalTo("ResourceNotFoundException"));
        } else {
            sso("DeleteAccountAssignment", assignment).then().statusCode(200)
                    .body("AccountAssignmentDeletionStatus.Status", equalTo("SUCCEEDED"));
            sso("ListAccountAssignments", request(permissionSet).put("AccountId", TARGET)).then().statusCode(200)
                    .body("AccountAssignments.size()", equalTo(0));
        }

        assertTrue(roles(target, name).isEmpty());
    }

    @Test
    void stalePermissionSetRemainsUsableInPortalWithItsPreviouslyProvisionedSessionDuration() {
        String name = "StalePortal" + suffix();
        String permissionSet = permissionSet(name);
        IamClient target = iam(TARGET);
        trackRoles(target, name);
        inlinePolicy(permissionSet, ALLOW_GET);
        successful("UpdatePermissionSet", request(permissionSet).put("SessionDuration", "PT1H"));
        String userId = portalUser();
        ObjectNode assignment = assignment(permissionSet, userId);
        sso("CreateAccountAssignment", assignment).then().statusCode(200)
                .body("AccountAssignmentCreationStatus.Status", equalTo("SUCCEEDED"));
        cleanup.register(() -> successful("DeleteAccountAssignment", assignment));
        Role role = provisionedRole(target, name);

        successful("UpdatePermissionSet", request(permissionSet).put("SessionDuration", "PT2H"));
        inlinePolicy(permissionSet, ALLOW_ALL);
        ObjectNode list = mapper.createObjectNode().put("InstanceArn", admin.getInstanceArn())
                .put("AccountId", TARGET).put("ProvisioningStatus", "LATEST_PERMISSION_SET_NOT_PROVISIONED");
        sso("ListPermissionSetsProvisionedToAccount", list).then().statusCode(200)
                .body("PermissionSets", hasItem(permissionSet));

        long requestedAt = System.currentTimeMillis();
        Response portal = given().header("x-amz-sso_bearer_token", accessToken(userId))
                .queryParam("account_id", TARGET).queryParam("role_name", name).get("/federation/credentials");
        portal.then().statusCode(200);
        long expiration = ((Number) portal.path("roleCredentials.expiration")).longValue();
        assertTrue(expiration >= requestedAt + 3_540_000L && expiration <= System.currentTimeMillis() + 3_660_000L,
                "An unprovisioned duration edit must not change the one-hour provisioned session");
        AwsSessionCredentials credentials = AwsSessionCredentials.create(
                portal.path("roleCredentials.accessKeyId"), portal.path("roleCredentials.secretAccessKey"),
                portal.path("roleCredentials.sessionToken"));
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), credentials, Region.US_EAST_1, endpoint)) {
            assertTrue(sts.getCallerIdentity().arn().contains(role.roleName()));
        }
        assertEquals(role.roleId(), provisionedRole(target, name).roleId());
    }

    /**
     * A role an assignment provisioned before IAM marked Identity Center's roles is stored without the mark, and its
     * provisioning holds the role's ARN, with its ID or, once a build that no longer read the ID saved the store,
     * without: the portal answers "The provisioned IAM role no longer exists" for it until startup marks the role.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRoleProvisionedBeforeRolesCarriedTheMarkServesThePortalOnceStartupMarksIt(boolean recordHoldsRoleId) {
        String name = "LegacyPortal" + suffix();
        String permissionSet = permissionSet(name);
        IamClient target = iam(TARGET);
        trackRoles(target, name);
        inlinePolicy(permissionSet, ALLOW_GET);
        String userId = portalUser();
        ObjectNode assignment = assignment(permissionSet, userId);
        sso("CreateAccountAssignment", assignment).then().statusCode(200)
                .body("AccountAssignmentCreationStatus.Status", equalTo("SUCCEEDED"));
        cleanup.register(() -> successful("DeleteAccountAssignment", assignment));
        Role role = provisionedRole(target, name);
        IamRole stored = iamService.findRole(TARGET, role.roleName()).orElseThrow();
        stored.setIdentityCenterRole(false);
        AccountAwareStorageBackend<PermissionSetProvisioning> provisionings = storageFactory.create("ssoadmin", "ssoadmin-permission-set-provisionings.json",
                new TypeReference<Map<String, PermissionSetProvisioning>>() {});
        String key = permissionSet + "::" + TARGET;
        PermissionSetProvisioning current = provisionings.get(key).orElseThrow();
        provisionings.put(key, new PermissionSetProvisioning(current.permissionSetArn(), TARGET, current.status(),
                current.roleArn(), recordHoldsRoleId ? role.roleId() : null));

        portalCredentials(userId, name).then().statusCode(404)
                .body("message", equalTo("The provisioned IAM role no longer exists."));

        admin.markLegacyProvisionedRoles();

        assertTrue(iamService.findRole(TARGET, role.roleName()).orElseThrow().isIdentityCenterRole());
        Response portal = portalCredentials(userId, name);
        portal.then().statusCode(200);
        AwsSessionCredentials credentials = AwsSessionCredentials.create(
                portal.path("roleCredentials.accessKeyId"), portal.path("roleCredentials.secretAccessKey"),
                portal.path("roleCredentials.sessionToken"));
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), credentials, Region.US_EAST_1, endpoint)) {
            assertTrue(sts.getCallerIdentity().arn().contains(role.roleName()));
        }
        assertEquals(role.roleId(), provisionedRole(target, name).roleId());
    }

    /**
     * Startup marks the legacy roles of an instance held by an account other than the default one: the provisioning
     * and the instance are read in the account that stores them, as the account's own requests read them.
     */
    @Test
    void aLegacyRoleProvisionedFromAnotherAccountsInstanceIsMarked() {
        String id = (suffix() + suffix()).replace("-", "0");
        String roleName = "AWSReservedSSO_Other_" + id;
        IamRole role = RequestScopes.callAs(TARGET, Region.US_EAST_1.id(), () -> iamService.createRole(roleName,
                ROLE_PATH, "{\"Version\":\"2012-10-17\",\"Statement\":[]}", null, 0, null));
        cleanup.register(() -> RequestScopes.runAs(TARGET, Region.US_EAST_1.id(),
                () -> iamService.deleteIdentityCenterRole(roleName)));
        AccountAwareStorageBackend<SsoInstance> instances = storageFactory.create("ssoadmin", "ssoadmin-instances.json",
                new TypeReference<Map<String, SsoInstance>>() {});
        AccountAwareStorageBackend<PermissionSetProvisioning> provisionings = storageFactory.create("ssoadmin",
                "ssoadmin-permission-set-provisionings.json",
                new TypeReference<Map<String, PermissionSetProvisioning>>() {});
        String instanceArn = "arn:aws:sso:::instance/ssoins-" + id;
        String permissionSetArn = "arn:aws:sso:::permissionSet/ssoins-" + id + "/ps-" + id;
        String key = permissionSetArn + "::" + TARGET;
        AccountAwareStorageBackend.putInAccount(instances, OTHER, OTHER, new SsoInstance(instanceArn, "d-" + id,
                "other", OTHER, "us-east-1", System.currentTimeMillis(), "ACTIVE", null, true, null));
        cleanup.register(() -> AccountAwareStorageBackend.deleteInAccount(instances, OTHER, OTHER));
        AccountAwareStorageBackend.putInAccount(provisionings, OTHER, key, new PermissionSetProvisioning(
                permissionSetArn, TARGET, "LATEST_PERMISSION_SET_PROVISIONED", role.getArn()));
        cleanup.register(() -> AccountAwareStorageBackend.deleteInAccount(provisionings, OTHER, key));

        admin.markLegacyProvisionedRoles();

        assertTrue(iamService.findRole(TARGET, roleName).orElseThrow().isIdentityCenterRole());
    }

    private Response portalCredentials(String userId, String roleName) {
        return given().header("x-amz-sso_bearer_token", accessToken(userId))
                .queryParam("account_id", TARGET).queryParam("role_name", roleName).get("/federation/credentials");
    }

    @Test
    void accountAssignmentProvisionsTheRoleUsedByPortalCredentialsAndIamEnforcement() {
        String name = "Portal" + suffix();
        String permissionSet = permissionSet(name);
        IamClient target = iam(TARGET);
        String boundaryName = "PortalBoundary" + suffix();
        String boundary = target.createPolicy(r -> r.policyName(boundaryName).policyDocument(ALLOW_GET)).policy().arn();
        cleanup.register(() -> target.deletePolicy(r -> r.policyArn(boundary)));
        trackRoles(target, name);
        inlinePolicy(permissionSet, ALLOW_ALL);
        customerBoundary(permissionSet, boundaryName, "/");
        String userId = portalUser();
        ObjectNode assignment = assignment(permissionSet, userId);
        sso("CreateAccountAssignment", assignment).then().statusCode(200)
                .body("AccountAssignmentCreationStatus.Status", equalTo("SUCCEEDED"));
        cleanup.register(() -> successful("DeleteAccountAssignment", assignment));
        Role role = provisionedRole(target, name);
        assertEquals(ROLE_PATH, role.path());

        Response portal = given().header("x-amz-sso_bearer_token", accessToken(userId))
                .queryParam("account_id", TARGET).queryParam("role_name", name)
                .get("/federation/credentials");
        portal.then().statusCode(200);
        AwsSessionCredentials credentials = AwsSessionCredentials.create(
                portal.path("roleCredentials.accessKeyId"), portal.path("roleCredentials.secretAccessKey"),
                portal.path("roleCredentials.sessionToken"));
        String parameter = "/sso-role-" + suffix();
        try (SsmClient owner = AwsTestClients.create(SsmClient.builder(), TARGET, Region.US_EAST_1, endpoint);
             SsmClient session = AwsTestClients.create(SsmClient.builder(), credentials, Region.US_EAST_1, endpoint);
             StsClient sts = AwsTestClients.create(StsClient.builder(), credentials, Region.US_EAST_1, endpoint)) {
            owner.putParameter(r -> r.name(parameter).type("String").value("permitted"));
            cleanup.register(() -> {
                try (SsmClient client = AwsTestClients.create(SsmClient.builder(), TARGET, Region.US_EAST_1, endpoint)) {
                    client.deleteParameter(r -> r.name(parameter));
                }
            });
            GetCallerIdentityResponse caller = sts.getCallerIdentity();
            assertEquals(TARGET, caller.account());
            assertTrue(caller.arn().contains(role.roleName()), "The session must identify the actual provisioned role");
            assertEquals("permitted", session.getParameter(r -> r.name(parameter)).parameter().value());
            SsmException denied = assertThrows(SsmException.class,
                    () -> session.putParameter(r -> r.name(parameter).type("String").value("forbidden").overwrite(true)));
            assertEquals(400, denied.statusCode());
            assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
            assertEquals("permitted", owner.getParameter(r -> r.name(parameter)).parameter().value());
        }
    }

    private String permissionSet(String name) {
        ObjectNode create = mapper.createObjectNode().put("InstanceArn", admin.getInstanceArn()).put("Name", name);
        String arn = sso("CreatePermissionSet", create).then().statusCode(200)
                .extract().path("PermissionSet.PermissionSetArn");
        cleanup.register(() -> {
            Response deleted = sso("DeletePermissionSet", request(arn));
            if (deleted.statusCode() == 400) {
                deleted.then().body("__type", equalTo("ResourceNotFoundException"));
            } else {
                deleted.then().statusCode(200);
            }
        });
        return arn;
    }

    private ObjectNode request(String permissionSet) {
        return mapper.createObjectNode().put("InstanceArn", admin.getInstanceArn())
                .put("PermissionSetArn", permissionSet);
    }

    private ObjectNode assignment(String permissionSet, String principal) {
        return request(permissionSet).put("TargetId", TARGET).put("TargetType", "AWS_ACCOUNT")
                .put("PrincipalType", "USER").put("PrincipalId", principal);
    }

    private String portalUser() {
        ObjectNode user = mapper.createObjectNode().put("IdentityStoreId", admin.getIdentityStoreId())
                .put("UserName", "portal-" + suffix() + "@example.com");
        String userId = identityStore.createUser(user).userId();
        cleanup.register(() -> identityStore.deleteUser(mapper.createObjectNode()
                .put("IdentityStoreId", admin.getIdentityStoreId()).put("UserId", userId)));
        return userId;
    }

    private void provision(String permissionSet, String account) {
        sso("ProvisionPermissionSet", request(permissionSet).put("TargetType", "AWS_ACCOUNT").put("TargetId", account))
                .then().statusCode(200).body("PermissionSetProvisioningStatus.Status", equalTo("SUCCEEDED"));
    }

    private void failedProvision(String permissionSet, String account) {
        sso("ProvisionPermissionSet", request(permissionSet).put("TargetType", "AWS_ACCOUNT").put("TargetId", account))
                .then().statusCode(200).body("PermissionSetProvisioningStatus.Status", equalTo("FAILED"))
                .body("PermissionSetProvisioningStatus.FailureReason", not(emptyOrNullString()));
    }

    private void managedPolicy(String action, String permissionSet, String policyArn) {
        successful(action, request(permissionSet).put("ManagedPolicyArn", policyArn));
    }

    private void customerPolicy(String action, String permissionSet, String name, String path) {
        ObjectNode body = request(permissionSet);
        body.putObject("CustomerManagedPolicyReference").put("Name", name).put("Path", path);
        successful(action, body);
    }

    private void customerBoundary(String permissionSet, String name, String path) {
        ObjectNode body = request(permissionSet);
        body.putObject("PermissionsBoundary").putObject("CustomerManagedPolicyReference")
                .put("Name", name).put("Path", path);
        successful("PutPermissionsBoundaryToPermissionSet", body);
    }

    private void inlinePolicy(String permissionSet, String document) {
        successful("PutInlinePolicyToPermissionSet", request(permissionSet).put("InlinePolicy", document));
    }

    private Response sso(String action, ObjectNode body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20261113/us-east-1/sso/aws4_request")
                .header("X-Amz-Target", "SWBExternalService." + action).body(body.toString()).post("/");
    }

    private void successful(String action, ObjectNode body) {
        sso(action, body).then().statusCode(200);
    }

    private IamClient iam(String account) {
        IamClient client = AwsTestClients.create(IamClient.builder(), account, Region.US_EAST_1, endpoint);
        cleanup.register(client::close);
        return client;
    }

    private String policy(IamClient client, String name, String path) {
        String arn = client.createPolicy(r -> r.policyName(name).path(path).policyDocument(ALLOW_ALL)).policy().arn();
        cleanup.register(() -> client.deletePolicy(r -> r.policyArn(arn)));
        return arn;
    }

    private List<Role> roles(IamClient client, String permissionSetName) {
        return client.listRoles(r -> r.pathPrefix(ROLE_PATH)).roles().stream()
                .filter(r -> r.roleName().startsWith("AWSReservedSSO_" + permissionSetName + "_")).toList();
    }

    private Role provisionedRole(IamClient client, String permissionSetName) {
        List<Role> roles = roles(client, permissionSetName);
        assertEquals(1, roles.size(), "Permission-set provisioning must create exactly one real IAM role in the target account");
        Role role = client.getRole(r -> r.roleName(roles.getFirst().roleName())).role();
        assertTrue(role.roleName().matches("AWSReservedSSO_" + permissionSetName + "_[0-9a-fA-F]{16}"));
        return role;
    }

    private Set<String> attachedPolicies(IamClient client, Role role) {
        return client.listAttachedRolePolicies(r -> r.roleName(role.roleName())).attachedPolicies().stream()
                .map(AttachedPolicy::policyArn).collect(Collectors.toSet());
    }

    /**
     * Removes the roles a test's permission set left in the target account as Identity Center removes them: IAM refuses
     * the account's own calls on such a role.
     */
    private void trackRoles(IamClient client, String name) {
        cleanup.register(() -> {
            for (Role role : roles(client, name)) {
                RequestScopes.runAs(TARGET, Region.US_EAST_1.id(), () -> {
                    iamService.replaceRolePolicies(role.roleName(), List.of(), Map.of(), null, 0);
                    iamService.deleteIdentityCenterRole(role.roleName());
                });
            }
        });
    }

    private String accessToken(String userId) {
        ObjectNode registration = mapper.createObjectNode().put("clientName", "Role regression " + suffix())
                .put("clientType", "public");
        registration.putArray("grantTypes").add("urn:ietf:params:oauth:grant-type:device_code");
        registration.putArray("scopes").add("sso:account:access");
        RegisteredClient client = oidc.registerClient(registration);
        DeviceAuthorization authorization = oidc.startDeviceAuthorization(mapper.createObjectNode()
                .put("clientId", client.clientId()).put("clientSecret", client.clientSecret())
                .put("startUrl", "https://example.awsapps.com/start"));
        oidc.authorizeDevice(authorization.userCode(), userId);
        return oidc.createToken(mapper.createObjectNode().put("clientId", client.clientId())
                .put("clientSecret", client.clientSecret()).put("grantType", "urn:ietf:params:oauth:grant-type:device_code")
                .put("deviceCode", authorization.deviceCode())).accessToken();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
