package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServicePrincipalKeys;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testing.TestAccounts;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantListEntry;
import software.amazon.awssdk.services.kms.model.KmsException;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Amazon Managed Service for Prometheus requests are checked against the caller's policies through its generated
 * routes: a workspace call on the workspace its path names, a rule groups namespace call on the namespace its
 * workspace and name give, a tag call on the resource its ARN names however the ARN is sent, and a create that tags
 * what it makes also as {@code aps:TagResource}; and a workspace's Prometheus-compatible APIs, each as the action AWS
 * authorizes it as, on the workspace its path names, which the workspace's resource policy can give. A workspace's
 * Alertmanager publishes to SNS as AMP acting for the workspace, which only the topic's policy can let in.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class ApsIamIntegrationTest {

    private static final String TEAM_METRICS = "{\"tags\":{\"team\":\"metrics\"}}";
    private static final String RULES = Base64.getEncoder()
            .encodeToString("groups: []\n".getBytes(StandardCharsets.UTF_8));

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "aps");
    private final AwsRequestSigner snsAdmin = AwsRequestSigner.signedAs("test", "test", "sns");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @Inject
    ServicePrincipalKeys keys;

    @Inject
    ScraperCollectorManager collectors;

    @Inject
    EcsTaskRoleCredentials sessions;

    @Inject
    ApsService aps;

    @Inject
    MskService msk;

    @Inject
    RoleResourceAccessAuthorizer roleAccess;

    /** No Cortex starts: namespaces are stored as without Docker. */
    @InjectMock
    CortexAdminClient cortex;

    /** No Cortex starts: what IAM lets through to the data plane is answered by the mock. */
    @InjectMock
    CortexSidecarClient prometheus;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aWorkspaceReadIsRefusedWithoutThePermissionAllowedWithItAndRefusedOnceItIsRemoved() throws Exception {
        String workspaceId = createWorkspace();
        String arn = workspaceArn(workspaceId);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-")) {
            denied(send(user, "GET", "/workspaces/" + workspaceId, null), "aps:DescribeWorkspace");
            try {
                SignedIamUsers.iam(endpoint, "PutUserPolicy", Map.of("UserName", user.name(), "PolicyName", "access",
                        "PolicyDocument", allow("\"aps:DescribeWorkspace\"", arn))).then().statusCode(200);
                send(user, "GET", "/workspaces/" + workspaceId, null).then().statusCode(200)
                        .body("workspace.arn", equalTo(arn));
            } finally {
                SignedIamUsers.iam(endpoint, "DeleteUserPolicy",
                        Map.of("UserName", user.name(), "PolicyName", "access")).then().statusCode(200);
            }
            denied(send(user, "GET", "/workspaces/" + workspaceId, null), "aps:DescribeWorkspace");
        } finally {
            deleteWorkspace(workspaceId);
        }
    }

    @Test
    void aCallerWithoutPermissionsIsRefusedBeforeAWorkspaceIsCreatedOrDeleted() throws Exception {
        String workspaceId = createWorkspace();
        String alias = "iam-none-" + workspaceId;
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-")) {
            denied(send(user, "POST", "/workspaces", "{\"alias\":\"" + alias + "\"}"), "aps:CreateWorkspace");
            denied(send(user, "GET", "/workspaces", null), "aps:ListWorkspaces");
            denied(send(user, "DELETE", "/workspaces/" + workspaceId, null), "aps:DeleteWorkspace");
            send(admin, "GET", "/workspaces?alias=" + alias, null).then().statusCode(200)
                    .body("workspaces.size()", equalTo(0));
            send(admin, "GET", "/workspaces/" + workspaceId, null).then().statusCode(200);
        } finally {
            deleteWorkspace(workspaceId);
        }
    }

    @Test
    void aWorkspaceScopedAllowReachesThatWorkspaceAndRefusesAnother() throws Exception {
        String allowed = createWorkspace();
        String other = createWorkspace();
        String actions = "[\"aps:DescribeWorkspace\",\"aps:UpdateWorkspaceAlias\",\"aps:ListRuleGroupsNamespaces\"]";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-", "access",
                allow(actions, workspaceArn(allowed)))) {
            send(user, "GET", "/workspaces/" + allowed, null).then().statusCode(200)
                    .body("workspace.workspaceId", equalTo(allowed));
            denied(send(user, "GET", "/workspaces/" + other, null), "aps:DescribeWorkspace");
            send(user, "POST", "/workspaces/" + allowed + "/alias", "{\"alias\":\"renamed\"}").then().statusCode(204);
            denied(send(user, "POST", "/workspaces/" + other + "/alias", "{\"alias\":\"renamed\"}"),
                    "aps:UpdateWorkspaceAlias");
            send(user, "GET", "/workspaces/" + allowed + "/rulegroupsnamespaces", null).then().statusCode(200);
            denied(send(user, "GET", "/workspaces/" + other + "/rulegroupsnamespaces", null),
                    "aps:ListRuleGroupsNamespaces");
            denied(send(user, "DELETE", "/workspaces/" + allowed, null), "aps:DeleteWorkspace");
            send(admin, "GET", "/workspaces/" + allowed, null).then().statusCode(200)
                    .body("workspace.alias", equalTo("renamed"));
            send(admin, "GET", "/workspaces/" + other, null).then().statusCode(200)
                    .body("workspace.alias", nullValue());
        } finally {
            deleteWorkspace(allowed);
            deleteWorkspace(other);
        }
    }

    @Test
    void aNamespaceScopedAllowReachesTheNamespacesOfOneWorkspaceOnly() throws Exception {
        String allowed = createWorkspace();
        String other = createWorkspace();
        try {
            String rules = createNamespace(allowed, "rules");
            createNamespace(other, "rules");
            String namespaces = workspaceArn(allowed).replace(":workspace/", ":rulegroupsnamespace/") + "/*";
            String actions = "[\"aps:CreateRuleGroupsNamespace\",\"aps:DescribeRuleGroupsNamespace\","
                    + "\"aps:PutRuleGroupsNamespace\"]";
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-", "access",
                    allow(actions, namespaces))) {
                send(user, "GET", "/workspaces/" + allowed + "/rulegroupsnamespaces/rules", null).then()
                        .statusCode(200).body("ruleGroupsNamespace.arn", equalTo(rules));
                denied(send(user, "GET", "/workspaces/" + other + "/rulegroupsnamespaces/rules", null),
                        "aps:DescribeRuleGroupsNamespace");
                send(user, "PUT", "/workspaces/" + allowed + "/rulegroupsnamespaces/rules", data()).then()
                        .statusCode(202);
                denied(send(user, "PUT", "/workspaces/" + other + "/rulegroupsnamespaces/rules", data()),
                        "aps:PutRuleGroupsNamespace");
                denied(send(user, "DELETE", "/workspaces/" + allowed + "/rulegroupsnamespaces/rules", null),
                        "aps:DeleteRuleGroupsNamespace");
                send(user, "POST", "/workspaces/" + allowed + "/rulegroupsnamespaces", namespace("more")).then()
                        .statusCode(202).body("arn", equalTo(rules.replace("/rules", "/more")));
                denied(send(user, "POST", "/workspaces/" + other + "/rulegroupsnamespaces", namespace("more")),
                        "aps:CreateRuleGroupsNamespace");
            }
            send(admin, "GET", "/workspaces/" + allowed + "/rulegroupsnamespaces/rules", null).then().statusCode(200);
            send(admin, "GET", "/workspaces/" + other + "/rulegroupsnamespaces/more", null).then().statusCode(404);
        } finally {
            deleteWorkspace(allowed);
            deleteWorkspace(other);
        }
    }

    @Test
    void aCreateThatTagsWhatItMakesAlsoNeedsTheTaggingPermission() throws Exception {
        String workspaceId = createWorkspace();
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + "[\"aps:CreateWorkspace\",\"aps:CreateRuleGroupsNamespace\"],\"Resource\":\"*\"},"
                + "{\"Effect\":\"Allow\",\"Action\":\"aps:TagResource\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"metrics\"}}}]}";
        String alias = "iam-tagged-" + workspaceId;
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-", "access", policy)) {
            denied(send(user, "POST", "/workspaces", "{\"alias\":\"" + alias + "\",\"tags\":{\"team\":\"logs\"}}"),
                    "aps:TagResource");
            denied(send(user, "POST", "/workspaces/" + workspaceId + "/rulegroupsnamespaces", tagged("logs")),
                    "aps:TagResource");
            send(admin, "GET", "/workspaces?alias=" + alias, null).then().statusCode(200)
                    .body("workspaces.size()", equalTo(0));
            send(admin, "GET", "/workspaces/" + workspaceId + "/rulegroupsnamespaces/tagged", null).then()
                    .statusCode(404);
            String created = send(user, "POST", "/workspaces", "{\"alias\":\"" + alias
                    + "\",\"tags\":{\"team\":\"metrics\"}}").then().statusCode(202)
                    .body("tags.team", equalTo("metrics")).extract().path("workspaceId");
            deleteWorkspace(created);
            send(user, "POST", "/workspaces/" + workspaceId + "/rulegroupsnamespaces", tagged("metrics")).then()
                    .statusCode(202).body("tags.team", equalTo("metrics"));
        } finally {
            deleteWorkspace(workspaceId);
        }
    }

    /**
     * A workspace naming a customer managed key has AMP make the requests the AMP user guide's "Encryption at rest"
     * page has it make to AWS KMS as the caller, DescribeKey and the CreateGrant giving AMP's endpoint in the Region
     * the key's GenerateDataKey, Decrypt and DescribeKey, each decided on the caller's policies. A caller refused
     * either gets AccessDeniedException in AWS KMS's words and no workspace; one allowed both gets the workspace, and
     * the key the grant AMP makes, retirable by AMP. That grant is one a service integrated with AWS KMS makes for its
     * caller: kms:GrantIsForAWSResource is true on it and kms:ViaService names AMP, so a caller allowed kms:CreateGrant
     * on those alone gets the workspace, and is still refused a grant of its own. A retry of the create is answered
     * as it was, the grant made once. A caller signing in the query string is decided as one signing in the header. A
     * disabled key is refused with ValidationException in AWS KMS's words, as is a key of another Region, which AMP's
     * DescribeKey, sent to AWS KMS in the workspace's Region, does not find there, and which gets no grant; a value the
     * model's pattern refuses, such as an alias ARN, is refused before anything is asked of AWS KMS.
     */
    @Test
    void aWorkspaceWithACustomerManagedKeyHasTheCallersKmsRequestsDecidedAndAmpsGrantMade() throws Exception {
        KmsClient kms = kms("test", "test");
        String key = kms.createKey().keyMetadata().arn();
        cleanup.register(() -> kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7)));
        String alias = "iam-cmk-" + UUID.randomUUID();
        String body = "{\"alias\":\"" + alias + "\",\"kmsKeyArn\":\"" + key + "\"}";
        String create = "{\"Effect\":\"Allow\",\"Action\":[\"aps:CreateWorkspace\",\"aps:DeleteWorkspace\"],"
                + "\"Resource\":\"*\"}";
        String describe = "{\"Effect\":\"Allow\",\"Action\":\"kms:DescribeKey\",\"Resource\":\"" + key + "\"}";
        String grant = "{\"Effect\":\"Allow\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},"
                + "\"StringEquals\":{\"kms:ViaService\":\"aps.us-east-1.amazonaws.com\"}}}";
        try (SignedIamUsers.User none = SignedIamUsers.createUser(endpoint, "aps-cmk-", "access", statements(create));
             SignedIamUsers.User describer = SignedIamUsers.createUser(endpoint, "aps-cmk-", "access",
                     statements(create, describe));
             SignedIamUsers.User granter = SignedIamUsers.createUser(endpoint, "aps-cmk-", "access",
                     statements(create, describe, grant))) {
            refusedByKms(send(none, "POST", "/workspaces", body), "kms:DescribeKey");
            refusedByKms(querySigned(none, "/workspaces", body), "kms:DescribeKey");
            refusedByKms(send(describer, "POST", "/workspaces", body), "kms:CreateGrant");
            send(admin, "GET", "/workspaces?alias=" + alias, null).then().statusCode(200)
                    .body("workspaces.size()", equalTo(0));
            assertEquals(List.of(), kms.listGrants(request -> request.keyId(key)).grants());

            String once = "{\"alias\":\"" + alias + "\",\"kmsKeyArn\":\"" + key + "\",\"clientToken\":\""
                    + UUID.randomUUID() + "\"}";
            Response created = send(granter, "POST", "/workspaces", once);
            String workspaceId = created.path("workspaceId");
            try {
                created.then().statusCode(202).body("kmsKeyArn", equalTo(key));
                // A retry of the create is answered as it was, with no second grant.
                send(granter, "POST", "/workspaces", once).then().statusCode(202)
                        .body("workspaceId", equalTo(workspaceId));
                List<GrantListEntry> grants = kms.listGrants(request -> request.keyId(key)).grants();
                assertEquals(1, grants.size(), String.valueOf(grants));
                assertEquals("aps.us-east-1.amazonaws.com", grants.get(0).granteePrincipal());
                assertEquals("aps.us-east-1.amazonaws.com", grants.get(0).retiringPrincipal());
                assertEquals(Set.of("GenerateDataKey", "Decrypt", "DescribeKey"),
                        Set.copyOf(grants.get(0).operationsAsStrings()));
                KmsClient own = kms(granter.accessKeyId(), granter.secretAccessKey());
                KmsException refused = assertThrows(KmsException.class, () -> own.createGrant(request -> request
                        .keyId(key).granteePrincipal("aps.us-east-1.amazonaws.com").operationsWithStrings("Decrypt")));
                assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
                assertEquals(1, kms.listGrants(request -> request.keyId(key)).grants().size());
            } finally {
                if (workspaceId != null) {
                    deleteWorkspace(workspaceId);
                }
            }

            kms.disableKey(request -> request.keyId(key));
            send(granter, "POST", "/workspaces", "{\"alias\":\"" + alias + "-disabled\",\"kmsKeyArn\":\"" + key
                    + "\"}").then().statusCode(400).header("X-Amzn-Errortype", equalTo("ValidationException"))
                    .body(containsString(key + " is disabled."));
            send(admin, "GET", "/workspaces?alias=" + alias + "-disabled", null).then().statusCode(200)
                    .body("workspaces.size()", equalTo(0));

            KmsClient west = kms("test", "test", Region.US_WEST_2);
            String elsewhere = west.createKey().keyMetadata().arn();
            cleanup.register(() -> west.scheduleKeyDeletion(request -> request.keyId(elsewhere)
                    .pendingWindowInDays(7)));
            send(admin, "POST", "/workspaces", "{\"alias\":\"" + alias + "-elsewhere\",\"kmsKeyArn\":\""
                    + elsewhere + "\"}").then().statusCode(400)
                    .header("X-Amzn-Errortype", equalTo("ValidationException"))
                    .body(containsString("Invalid arn us-west-2"));
            assertEquals(List.of(), west.listGrants(request -> request.keyId(elsewhere)).grants());
            // A create signed in the query string is served in the Region its credential names, as are AMP's requests
            // to AWS KMS for it.
            AwsRequestSigner westAdmin = admin.inRegion("us-west-2");
            Response westCreated = querySigned(westAdmin, "/workspaces", "{\"alias\":\"" + alias
                    + "-west\",\"kmsKeyArn\":\"" + elsewhere + "\"}");
            String westId = westCreated.path("workspaceId");
            try {
                westCreated.then().statusCode(202).body("arn", containsString(":us-west-2:"));
                querySigned(westAdmin, "GET", "/workspaces/" + westId, null).then().statusCode(200)
                        .body("workspace.kmsKeyArn", equalTo(elsewhere));
                List<GrantListEntry> grants = west.listGrants(request -> request.keyId(elsewhere)).grants();
                assertEquals(1, grants.size(), String.valueOf(grants));
                assertEquals("aps.us-west-2.amazonaws.com", grants.get(0).granteePrincipal());
            } finally {
                if (westId != null) {
                    send(westAdmin, "DELETE", "/workspaces/" + westId, null).then().statusCode(202);
                }
            }

            String aliasArn = "arn:aws:kms:us-east-1:" + AwsArnUtils.parse(key).accountId() + ":alias/" + alias;
            send(admin, "POST", "/workspaces", "{\"alias\":\"" + alias + "-alias\",\"kmsKeyArn\":\"" + aliasArn
                    + "\"}").then().statusCode(400).header("X-Amzn-Errortype", equalTo("ValidationException"))
                    .body(containsString("kmsKeyArn"));
            for (String refused : List.of("-elsewhere", "-alias")) {
                send(admin, "GET", "/workspaces?alias=" + alias + refused, null).then().statusCode(200)
                        .body("workspaces.size()", equalTo(0));
            }
        }
    }

    /** {@code body} sent to {@code path} by {@code user}, signed in the query string. */
    private Response querySigned(SignedIamUsers.User user, String path, String body) throws Exception {
        return querySigned(user.signer("aps"), "POST", path, body);
    }

    private Response querySigned(AwsRequestSigner signer, String path, String body) throws Exception {
        return querySigned(signer, "POST", path, body);
    }

    /** A {@code method} request to {@code path} with {@code body}, if any, signed by {@code signer} in its query. */
    private Response querySigned(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        URI signed = signer.presignedUri(method, endpoint.resolve(path), Map.of(), payload);
        RequestSpecification request = given().urlEncodingEnabled(false);
        if (body != null) {
            request = request.contentType("application/json").body(body);
        }
        return request.request(method, signed);
    }

    /** Refused because AWS KMS refuses AMP's request on the caller's behalf, as AMP answers it. */
    private static void refusedByKms(Response response, String action) {
        denied(response, action);
        response.then().header("X-Amzn-Errortype", equalTo("AccessDeniedException"));
    }

    /** An identity policy holding {@code statements}. */
    private static String statements(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private KmsClient kms(String accessKeyId, String secretAccessKey) {
        return kms(accessKeyId, secretAccessKey, Region.US_EAST_1);
    }

    private KmsClient kms(String accessKeyId, String secretAccessKey, Region region) {
        KmsClient client = AwsTestClients.create(KmsClient.builder(), accessKeyId, secretAccessKey, region, endpoint);
        cleanup.register(client::close);
        return client;
    }

    @Test
    void aTagCallIsCheckedOnTheWorkspaceItsArnNamesOnAmpsOwnRouteAlone() throws Exception {
        String allowed = createWorkspace();
        String other = createWorkspace();
        String allowedArn = workspaceArn(allowed);
        String otherArn = workspaceArn(other);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-", "access",
                allow("[\"aps:TagResource\",\"aps:ListTagsForResource\"]", allowedArn))) {
            send(user, "POST", "/tags/" + encoded(allowedArn), "{\"tags\":{\"encoded\":\"yes\"}}").then()
                    .statusCode(200);
            // AWS serves AMP's tagging on /tags/{resourceArn} alone: an ARN whose slash is not encoded, and the bare
            // /tags the shared controller serves other services on, are no route of AMP's, whatever the caller may do.
            for (String arn : List.of(allowedArn, otherArn)) {
                invalidArn(send(user, "POST", "/tags/" + arn, "{\"tags\":{\"raw\":\"yes\"}}"), arn);
                invalidArn(send(user, "POST", "/tags", "{\"resourceArn\":\"" + arn + "\",\"tags\":{\"bare\":\"yes\"}}"),
                        arn);
            }
            send(user, "GET", "/tags/" + encoded(allowedArn), null).then().statusCode(200)
                    .body("tags", equalTo(Map.of("encoded", "yes")));
            denied(send(user, "POST", "/tags/" + encoded(otherArn), "{\"tags\":{\"encoded\":\"yes\"}}"),
                    "aps:TagResource");
            denied(send(user, "GET", "/tags/" + encoded(otherArn), null), "aps:ListTagsForResource");
            denied(send(user, "DELETE", "/tags/" + encoded(allowedArn) + "?tagKeys=encoded", null),
                    "aps:UntagResource");
            send(admin, "GET", "/tags/" + encoded(otherArn), null).then().statusCode(200)
                    .body("tags", equalTo(Map.of()));
        } finally {
            deleteWorkspace(allowed);
            deleteWorkspace(other);
        }
    }

    private static void invalidArn(Response response, String arn) {
        response.then().statusCode(400).body("message", equalTo("Invalid resource ARN: " + arn));
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags AMP holds on the workspace a request names, as tag calls
     * leave them: an allow on one team's tag reads that team's workspace, not an untagged one, no longer reads it once
     * {@code UntagResource} has removed the tag, and reads the other once {@code TagResource} has added it.
     */
    @Test
    void aResourceTagConditionReadsTheTagsOfTheWorkspaceARequestNames() throws Exception {
        String account = TestAccounts.randomId();
        AwsRequestSigner owner = user(account, "aps-owner", allow("\"aps:*\"", "*"));
        AwsRequestSigner caller = user(account, "aps-tags", onTeamMetrics("aps:DescribeWorkspace"));
        Workspace tagged = workspace(owner, TEAM_METRICS);
        Workspace untagged = workspace(owner, "{}");

        send(caller, "GET", "/workspaces/" + tagged.id(), null).then().statusCode(200)
                .body("workspace.arn", equalTo(tagged.arn()));
        denied(send(caller, "GET", "/workspaces/" + untagged.id(), null), "aps:DescribeWorkspace");
        send(owner, "DELETE", "/tags/" + encoded(tagged.arn()) + "?tagKeys=team", null).then().statusCode(200);
        denied(send(caller, "GET", "/workspaces/" + tagged.id(), null), "aps:DescribeWorkspace");
        send(owner, "POST", "/tags/" + encoded(untagged.arn()), TEAM_METRICS).then().statusCode(200);
        send(caller, "GET", "/workspaces/" + untagged.id(), null).then().statusCode(200)
                .body("workspace.arn", equalTo(untagged.arn()));
    }

    /** As for a workspace, for the rule groups namespace a request names by its workspace and name. */
    @Test
    void aResourceTagConditionReadsTheTagsOfTheRuleGroupsNamespaceARequestNames() throws Exception {
        String account = TestAccounts.randomId();
        AwsRequestSigner owner = user(account, "aps-owner", allow("\"aps:*\"", "*"));
        AwsRequestSigner caller = user(account, "aps-tags", onTeamMetrics("aps:DescribeRuleGroupsNamespace"));
        String namespaces = "/workspaces/" + workspace(owner, "{}").id() + "/rulegroupsnamespaces";
        String arn = send(owner, "POST", namespaces, tagged("metrics")).then().statusCode(202).extract().path("arn");
        send(owner, "POST", namespaces, namespace("untagged")).then().statusCode(202);

        send(caller, "GET", namespaces + "/tagged", null).then().statusCode(200)
                .body("ruleGroupsNamespace.arn", equalTo(arn));
        denied(send(caller, "GET", namespaces + "/untagged", null), "aps:DescribeRuleGroupsNamespace");
        send(owner, "DELETE", "/tags/" + encoded(arn) + "?tagKeys=team", null).then().statusCode(200);
        denied(send(caller, "GET", namespaces + "/tagged", null), "aps:DescribeRuleGroupsNamespace");
        String untagged = arn.replace("/tagged", "/untagged");
        send(owner, "POST", "/tags/" + encoded(untagged), TEAM_METRICS).then().statusCode(200);
        send(caller, "GET", namespaces + "/untagged", null).then().statusCode(200)
                .body("ruleGroupsNamespace.arn", equalTo(untagged));
    }

    /**
     * As for a workspace, for the anomaly detector a request names by its workspace and id. DescribeAnomalyDetector is
     * on the detector and on its workspace, so the workspace has the tag too, and the detector's tags decide.
     */
    @Test
    void aResourceTagConditionReadsTheTagsOfTheAnomalyDetectorARequestNames() throws Exception {
        String account = TestAccounts.randomId();
        AwsRequestSigner owner = user(account, "aps-owner", allow("\"aps:*\"", "*"));
        AwsRequestSigner caller = user(account, "aps-tags", onTeamMetrics("aps:DescribeAnomalyDetector"));
        String detectors = "/workspaces/" + workspace(owner, TEAM_METRICS).id() + "/anomalydetectors";
        Response created = send(owner, "POST", detectors, detector("tagged", ",\"tags\":{\"team\":\"metrics\"}"));
        created.then().statusCode(202);
        String tagged = created.path("anomalyDetectorId");
        String arn = created.path("arn");
        created = send(owner, "POST", detectors, detector("untagged", ""));
        created.then().statusCode(202);
        String untagged = created.path("anomalyDetectorId");
        String untaggedArn = created.path("arn");

        send(caller, "GET", detectors + "/" + tagged, null).then().statusCode(200)
                .body("anomalyDetector.arn", equalTo(arn));
        denied(send(caller, "GET", detectors + "/" + untagged, null), "aps:DescribeAnomalyDetector");
        send(owner, "DELETE", "/tags/" + encoded(arn) + "?tagKeys=team", null).then().statusCode(200);
        denied(send(caller, "GET", detectors + "/" + tagged, null), "aps:DescribeAnomalyDetector");
        send(owner, "POST", "/tags/" + encoded(untaggedArn), TEAM_METRICS).then().statusCode(200);
        send(caller, "GET", detectors + "/" + untagged, null).then().statusCode(200)
                .body("anomalyDetector.arn", equalTo(untaggedArn));
    }

    @Test
    void aWorkspacesPrometheusApisAreCheckedAsTheirOwnActionsOnTheWorkspaceTheirPathNames() throws Exception {
        String allowed = createWorkspace();
        String other = createWorkspace();
        when(prometheus.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenAnswer(invocation -> reply("{\"status\":\"success\",\"data\":[]}"));
        String actions = "[\"aps:QueryMetrics\",\"aps:DeleteAlertManagerSilence\"]";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-", "access",
                allow(actions, workspaceArn(allowed)))) {
            String workspace = "/workspaces/" + allowed;
            send(user, "GET", workspace + "/api/v1/query?query=up", null).then().statusCode(200)
                    .body("status", equalTo("success"));
            send(user, "GET", workspace + "/api/v1/query_range?query=up&start=1&end=2&step=1", null).then()
                    .statusCode(200);
            denied(send(user, "GET", "/workspaces/" + other + "/api/v1/query?query=up", null), "aps:QueryMetrics");
            send(user, "DELETE", workspace + "/alertmanager/api/v2/silence/a1b2", null).then().statusCode(200);
            denied(send(user, "DELETE", "/workspaces/" + other + "/alertmanager/api/v2/silence/a1b2", null),
                    "aps:DeleteAlertManagerSilence");
            denied(send(user, "GET", workspace + "/api/v1/labels", null), "aps:GetLabels");
            denied(send(user, "POST", workspace + "/api/v1/remote_write", "samples"), "aps:RemoteWrite");
            denied(send(user, "GET", workspace + "/anomalydetectors/preview?query=up", null),
                    "aps:PreviewAnomalyDetector");
        } finally {
            deleteWorkspace(allowed);
            deleteWorkspace(other);
        }
    }

    @Test
    void anAllowedRemoteWriteAndPreviewReachTheDataPlaneWithTheirRequestsUnread() throws Exception {
        String workspaceId = createWorkspace();
        String payload = "\u0000\u0001\n\u007f not JSON";
        AtomicReference<String> forwarded = new AtomicReference<>();
        when(prometheus.forward(any(), anyString(), eq("POST"), eq("api/v1/remote_write"), any(), any(), any()))
                .thenAnswer(invocation -> {
                    try (InputStream body = invocation.getArgument(6)) {
                        forwarded.set(new String(body.readAllBytes(), StandardCharsets.UTF_8));
                    }
                    return reply("");
                });
        String actions = "[\"aps:RemoteWrite\",\"aps:PreviewAnomalyDetector\"]";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-", "access",
                allow(actions, workspaceArn(workspaceId)))) {
            SignedRestRequests.send(endpoint, user.signer("aps"), "POST",
                    "/workspaces/" + workspaceId + "/api/v1/remote_write", payload, "application/x-protobuf")
                    .then().statusCode(200);
            assertEquals(payload, forwarded.get());
            // Past IAM, the preview answers a query that is no RCF function as Prometheus answers a bad one.
            send(user, "GET", "/workspaces/" + workspaceId + "/anomalydetectors/preview?query=up", null).then()
                    .statusCode(400).body("errorType", equalTo("bad_data"));
        } finally {
            deleteWorkspace(workspaceId);
        }
    }

    @Test
    void aWorkspacesResourcePolicyGivesAPolicylessCallerThePrometheusCompatibleApisItNamesAndNothingElse()
            throws Exception {
        String workspaceId = createWorkspace();
        String arn = workspaceArn(workspaceId);
        when(prometheus.forward(any(), anyString(), anyString(), anyString(), any(), any(), any()))
                .thenAnswer(invocation -> reply("{\"status\":\"success\",\"data\":[]}"));
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-")) {
            String query = "/workspaces/" + workspaceId + "/api/v1/query?query=up";
            String preview = "/workspaces/" + workspaceId + "/anomalydetectors/preview?query=up";
            denied(send(user, "GET", query, null), "aps:QueryMetrics");
            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
                    + "\"arn:aws:iam::000000000000:user/" + user.name() + "\"},\"Action\":[\"aps:QueryMetrics\","
                    + "\"aps:DescribeWorkspace\",\"aps:PreviewAnomalyDetector\"],\"Resource\":\"" + arn + "\"}]}";
            send(admin, "PUT", "/workspaces/" + workspaceId + "/policy",
                    "{\"policyDocument\":" + quoted(policy) + "}").then().statusCode(202);
            try {
                send(user, "GET", query, null).then().statusCode(200).body("status", equalTo("success"));
                // The policy gives no control plane action, nor the preview, which the guide does not list among the
                // Prometheus-compatible APIs.
                denied(send(user, "GET", "/workspaces/" + workspaceId, null), "aps:DescribeWorkspace");
                denied(send(user, "GET", preview, null), "aps:PreviewAnomalyDetector");
            } finally {
                send(admin, "DELETE", "/workspaces/" + workspaceId + "/policy", null).then().statusCode(202);
            }
            denied(send(user, "GET", query, null), "aps:QueryMetrics");
        } finally {
            deleteWorkspace(workspaceId);
        }
    }

    @Test
    void anAlertmanagersPublishIsDecidedAsAmpActingForTheWorkspaceByTheTopicsPolicyAlone() throws Exception {
        String workspaceId = createWorkspace();
        String arn = workspaceArn(workspaceId);
        String account = arn.split(":")[4];
        String topicArn = sns(snsAdmin, "CreateTopic", Map.of("Name", "alerts-" + workspaceId.substring(3, 11)))
                .then().statusCode(200)
                .extract().xmlPath().getString("CreateTopicResponse.CreateTopicResult.TopicArn");
        Map<String, String> publish = Map.of("TopicArn", topicArn, "Message", "firing");
        try {
            AwsRequestSigner amp;
            try {
                String definition = "alertmanager_config: |\n  route:\n    receiver: default\n  receivers:\n"
                        + "    - name: default\n      sns_configs:\n        - topic_arn: " + topicArn + "\n"
                        + "          sigv4:\n            region: us-east-1\n";
                send(admin, "POST", "/workspaces/" + workspaceId + "/alertmanager/definition", "{\"data\":\""
                        + Base64.getEncoder().encodeToString(definition.getBytes(StandardCharsets.UTF_8)) + "\"}")
                        .then().statusCode(202);
                // The key the definition's receivers sign with, issued for the workspace when the definition was made.
                ServicePrincipalKeys.Key key = keys.issue("aps", arn, account);
                amp = AwsRequestSigner.signedAs(key.accessKeyId(), key.secretAccessKey(), "sns");

                // A policy that lets only the topic's account in leaves AMP out: no identity policy speaks for it.
                setTopicPolicy(topicArn, "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + account + ":root\"},\"Action\":\"sns:Publish\","
                        + "\"Resource\":\"" + topicArn + "\"}]}");
                sns(amp, "Publish", publish).then().statusCode(403);
                setTopicPolicy(topicArn,
                        ampMayPublish(topicArn, "[\"sns:Publish\",\"sns:GetTopicAttributes\"]", arn));
                sns(amp, "Publish", publish).then().statusCode(200);
                sns(amp.withSecret("wrong"), "Publish", publish).then().statusCode(403);
                // A long-term key comes without a session token.
                sns(amp.withSessionToken("token"), "Publish", publish).then().statusCode(403);
                // AMP acting for another workspace is not let in, nor to an action AMP's guide does not give it.
                setTopicPolicy(topicArn, ampMayPublish(topicArn, "\"sns:*\"", arn.replace(workspaceId, "ws-other")));
                sns(amp, "Publish", publish).then().statusCode(403);
                setTopicPolicy(topicArn, ampMayPublish(topicArn, "\"sns:*\"", arn));
                sns(amp, "Publish", publish).then().statusCode(200);
                sns(amp, "SetTopicAttributes", Map.of("TopicArn", topicArn, "AttributeName", "DisplayName",
                        "AttributeValue", "taken")).then().statusCode(403);
            } finally {
                deleteWorkspace(workspaceId);
            }
            // The key goes with its workspace.
            sns(amp, "Publish", publish).then().statusCode(403);
        } finally {
            sns(snsAdmin, "DeleteTopic", Map.of("TopicArn", topicArn)).then().statusCode(200);
        }
    }

    @Test
    void aWorkspaceInAnOptInRegionPublishesToATopicInAnotherRegionAsTheRegionalPrincipalAmpsGuideLists()
            throws Exception {
        AwsRequestSigner capeTown = admin.inRegion("af-south-1");
        Response created = send(capeTown, "POST", "/workspaces", "{}").then().statusCode(202).extract().response();
        String workspaceId = created.path("workspaceId");
        try {
            String arn = created.path("arn");
            String topicArn = sns(snsAdmin, "CreateTopic", Map.of("Name", "alerts-" + workspaceId.substring(3, 11)))
                    .then().statusCode(200)
                    .extract().xmlPath().getString("CreateTopicResponse.CreateTopicResult.TopicArn");
            try {
                Map<String, String> publish = Map.of("TopicArn", topicArn, "Message", "firing");
                ServicePrincipalKeys.Key key = keys.issue("aps", arn, AwsArnUtils.parse(arn).accountId());
                AwsRequestSigner amp = AwsRequestSigner.signedAs(key.accessKeyId(), key.secretAccessKey(), "sns");
                // "To use an SNS topic from a non-opt-in Region (such as us-east-1) with an opt-in Region (such as
                // af-south-1), you need to use the Regional service principal format."
                setTopicPolicy(topicArn, ampMayPublish(topicArn, "\"sns:Publish\"", arn));
                sns(amp, "Publish", publish).then().statusCode(403);
                setTopicPolicy(topicArn,
                        ampMayPublish("af-south-1.aps.amazonaws.com", topicArn, "\"sns:Publish\"", arn));
                sns(amp, "Publish", publish).then().statusCode(200);
            } finally {
                sns(snsAdmin, "DeleteTopic", Map.of("TopicArn", topicArn)).then().statusCode(200);
            }
        } finally {
            send(capeTown, "DELETE", "/workspaces/" + workspaceId, null).then().statusCode(202);
        }
    }

    /** The statement AMP's guide has a topic's owner add, allowing {@code actions} to AMP acting for a workspace. */
    private static String ampMayPublish(String topicArn, String actions, String workspaceArn) {
        return ampMayPublish("aps.amazonaws.com", topicArn, actions, workspaceArn);
    }

    /** As {@link #ampMayPublish(String, String, String)}, allowing them to {@code principal}. */
    private static String ampMayPublish(String principal, String topicArn, String actions, String workspaceArn) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"Allow_Publish_Alarms\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"" + principal + "\"},\"Action\":" + actions + ","
                + "\"Condition\":{\"ArnEquals\":{\"aws:SourceArn\":\"" + workspaceArn + "\"},"
                + "\"StringEquals\":{\"AWS:SourceAccount\":\"" + workspaceArn.split(":")[4] + "\"}},"
                + "\"Resource\":\"" + topicArn + "\"}]}";
    }

    private void setTopicPolicy(String topicArn, String policy) throws Exception {
        sns(snsAdmin, "SetTopicAttributes", Map.of("TopicArn", topicArn, "AttributeName", "Policy",
                "AttributeValue", policy)).then().statusCode(200);
    }

    private Response sns(AwsRequestSigner signer, String action, Map<String, String> parameters) throws Exception {
        return SignedRestRequests.query(endpoint, signer, action, "2010-03-31", parameters);
    }

    @Test
    void aScraperTakesItsRolesOnlyAsTheirTrustsLetAmpsScraperPrincipalAndItsSourceRole() {
        String id = "s-" + UUID.randomUUID();
        String scraperArn = "arn:aws:aps:us-east-1:000000000000:scraper/" + id;
        // The trusts the user guide's cross-account setup gives, the source's for any scraper of this test.
        String source = role("aps-scraper-source-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":["scraper.aps.amazonaws.com"]},"Action":"sts:AssumeRole",
                 "Condition":{"ArnLike":{"aws:SourceArn":%s},"StringEquals":{"AWS:SourceAccount":"000000000000"}}}]}
                """.formatted(quoted(scraperArn + "*")));
        String target = role("aps-scraper-target-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":%s},
                 "Action":"sts:AssumeRole","Condition":{"StringEquals":{"sts:ExternalId":%s}}}]}
                """.formatted(quoted(source), quoted(scraperArn)));

        assertEquals(Optional.empty(), collectors.roleRefusal("000000000000", "us-east-1", scraper(scraperArn),
                source, target));
        // Another scraper the source role trusts writes as no target whose trust names the first scraper.
        String refused = collectors.roleRefusal("000000000000", "us-east-1", scraper(scraperArn + "-other"),
                source, target).orElseThrow();
        assertTrue(refused.contains(target), refused);
        // A scraper the source role does not trust scrapes as nothing.
        refused = collectors.roleRefusal("000000000000", "us-east-1",
                scraper("arn:aws:aps:us-east-1:000000000000:scraper/other-" + id), source, null).orElseThrow();
        assertTrue(refused.contains("does not trust scraper.aps.amazonaws.com"), refused);
    }

    @Test
    void aSourceRoleAllowedToAssumeEveryRoleStillNeedsTheTargetsTrust() {
        String id = "s-" + UUID.randomUUID();
        String scraperArn = "arn:aws:aps:us-east-1:000000000000:scraper/" + id;
        String source = role("aps-scraper-source-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":["scraper.aps.amazonaws.com"]},"Action":"sts:AssumeRole"}]}
                """, Map.of());
        allowRole(source, "sts:AssumeRole");
        // Trusting another principal, or the source for another scraper, lets the source in for no scraper of its own.
        String elsewhere = role("aps-scraper-target-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"AWS":"arn:aws:iam::000000000000:root"},"Action":"sts:AssumeRole",
                 "Condition":{"StringEquals":{"sts:ExternalId":"another"}}}]}
                """, Map.of());
        String forAnother = role("aps-scraper-target-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":%s},
                 "Action":"sts:AssumeRole","Condition":{"StringEquals":{"sts:ExternalId":%s}}}]}
                """.formatted(quoted(source), quoted(scraperArn + "-other")), Map.of());

        for (String target : List.of(elsewhere, forAnother)) {
            String refused = collectors.roleRefusal("000000000000", "us-east-1", scraper(scraperArn), source, target)
                    .orElseThrow(() -> new AssertionError(target + " was assumed without its trust"));
            assertTrue(refused.contains(target), refused);
        }
    }

    @Test
    void aTargetsTrustReadsTheTargetRolesOwnTags() {
        String id = "s-" + UUID.randomUUID();
        String scraperArn = "arn:aws:aps:us-east-1:000000000000:scraper/" + id;
        String source = role("aps-scraper-source-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":["scraper.aps.amazonaws.com"]},"Action":"sts:AssumeRole"}]}
                """, Map.of());
        String trust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":%s},
                 "Action":"sts:AssumeRole","Condition":{"StringEquals":{"sts:ExternalId":%s,
                 "aws:ResourceTag/Environment":"metrics"}}}]}
                """.formatted(quoted(source), quoted(scraperArn));
        String tagged = role("aps-scraper-target-", trust, Map.of("Environment", "metrics"));
        String otherwise = role("aps-scraper-target-", trust, Map.of("Environment", "logs"));

        assertEquals(Optional.empty(), collectors.roleRefusal("000000000000", "us-east-1", scraper(scraperArn),
                source, tagged));
        assertTrue(collectors.roleRefusal("000000000000", "us-east-1", scraper(scraperArn), source, otherwise)
                .isPresent());
    }

    @Test
    void aSourceRoleTakesAnotherAccountsTargetRoleOnlyAsItsOwnPoliciesAllowItToo() {
        String id = "s-" + UUID.randomUUID();
        String scraperArn = "arn:aws:aps:us-east-1:000000000000:scraper/" + id;
        String source = role("aps-scraper-source-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":["scraper.aps.amazonaws.com"]},"Action":"sts:AssumeRole"}]}
                """, Map.of());
        // The user guide's cross-account setup: the target role is the workspace's account's, trusting the source.
        String target = role(TestAccounts.randomId(), "aps-scraper-target-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":%s},
                 "Action":"sts:AssumeRole","Condition":{"StringEquals":{"sts:ExternalId":%s}}}]}
                """.formatted(quoted(source), quoted(scraperArn)), Map.of());

        // Across accounts the target's trust is not enough: the source role's own policies have to allow it too.
        String refused = collectors.roleRefusal("000000000000", "us-east-1", scraper(scraperArn), source, target)
                .orElseThrow();
        assertTrue(refused.contains(target), refused);
        allowRole(source, "sts:AssumeRole");
        assertEquals(Optional.empty(), collectors.roleRefusal("000000000000", "us-east-1", scraper(scraperArn),
                source, target));
    }

    @Test
    void aScraperWritesToAnotherAccountsWorkspaceWithASessionOfItsTargetRoleThere() throws Exception {
        String other = TestAccounts.randomId();
        PrometheusWorkspace workspace = RequestScopes.callAs(other,
                () -> aps.createWorkspace("us-east-1", null, Map.of(), null));
        cleanup.register(() -> RequestScopes.runAs(other,
                () -> aps.deleteWorkspace("us-east-1", workspace.getWorkspaceId())));
        String target = role(other, "aps-scraper-target-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"AWS":"arn:aws:iam::000000000000:root"},"Action":"sts:AssumeRole"}]}
                """, Map.of());
        allowRole(target, "aps:RemoteWrite");
        String id = "s-" + UUID.randomUUID();
        Scraper scraper = scraper("arn:aws:aps:us-east-1:000000000000:scraper/" + id);
        scraper.setScraperId(id);
        scraper.setRoleConfiguration("{\"targetRoleArn\": " + quoted(target) + "}");
        AtomicReference<String> tenant = new AtomicReference<>();
        when(prometheus.forward(any(), anyString(), eq("POST"), eq("api/v1/remote_write"), any(), any(), any()))
                .thenAnswer(invocation -> {
                    tenant.set(invocation.getArgument(1));
                    return reply("");
                });

        // The session the collector writes with, as it takes it: the target role's, in the role's own account.
        ScraperCollectorManager.Role writer = ScraperCollectorManager.role(scraper,
                ScraperCollectorManager.configuredRole(scraper, "targetRoleArn"), "writer");
        cleanup.register(() -> writer.revoke(sessions));
        SessionCredential session = writer.current(sessions, () -> true, Instant.now()).orElseThrow();
        AwsRequestSigner signer = AwsRequestSigner.signedAs(session.getAccessKeyId(), session.getSecretAccessKey(),
                "aps").withSessionToken(session.getSessionToken());

        SignedRestRequests.send(endpoint, signer, "POST",
                "/workspaces/" + workspace.getWorkspaceId() + "/api/v1/remote_write", "samples",
                "application/x-protobuf").then().statusCode(200);
        assertEquals(other + "_" + workspace.getWorkspaceId(), tenant.get());
    }

    // Catches: a Prometheus-compatible request of another account, which names the workspace by its id alone,
    // answered as not found or decided on a workspace of the caller's account, so the owner's policy never grants it;
    // one the owner's policy allows forwarded as the caller's tenant; the owner's policy granting a caller whose own
    // policies do not, or the caller's own without the owner's; or the control plane, which the policy cannot give,
    // reaching another account's workspace.
    @Test
    void anotherAccountsWorkspaceIsReachedByItsPrometheusCompatibleApisWhenBothAccountsAllowIt() throws Exception {
        String other = TestAccounts.randomId();
        PrometheusWorkspace workspace = RequestScopes.callAs(other,
                () -> aps.createWorkspace("us-east-1", null, Map.of(), null));
        cleanup.register(() -> RequestScopes.runAs(other,
                () -> aps.deleteWorkspace("us-east-1", workspace.getWorkspaceId())));
        AtomicReference<String> tenant = new AtomicReference<>();
        when(prometheus.forward(any(), anyString(), eq("GET"), eq("api/v1/query"), any(), any(), any()))
                .thenAnswer(invocation -> {
                    tenant.set(invocation.getArgument(1));
                    return reply("{\"status\":\"success\",\"data\":[]}");
                });
        String query = "/workspaces/" + workspace.getWorkspaceId() + "/api/v1/query?query=up";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-iam-", "access",
                allow("[\"aps:QueryMetrics\",\"aps:DescribeWorkspace\"]", "*"));
             SignedIamUsers.User policyless = SignedIamUsers.createUser(endpoint, "aps-iam-")) {
            denied(send(user, "GET", query, null), "aps:QueryMetrics");

            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":["
                    + quoted("arn:aws:iam::000000000000:user/" + user.name()) + ","
                    + quoted("arn:aws:iam::000000000000:user/" + policyless.name()) + "]},"
                    + "\"Action\":[\"aps:QueryMetrics\",\"aps:DescribeWorkspace\"],\"Resource\":"
                    + quoted(workspace.getArn()) + "}]}";
            RequestScopes.runAs(other, () -> aps.putResourcePolicy("us-east-1", workspace.getWorkspaceId(), policy,
                    null, null));

            send(user, "GET", query, null).then().statusCode(200).body("status", equalTo("success"));
            assertEquals(other + "_" + workspace.getWorkspaceId(), tenant.get());
            denied(send(policyless, "GET", query, null), "aps:QueryMetrics");
            // DescribeWorkspace names the workspace in the caller's account, which holds none of that id.
            send(user, "GET", "/workspaces/" + workspace.getWorkspaceId(), null).then().statusCode(404);
        }
    }

    // Catches: another account's workspace decided on none of its tags, so an Allow on its owner's tag fails for the
    // caller and a Deny on that tag is skipped.
    @Test
    void anotherAccountsWorkspaceIsDecidedOnItsOwnTags() throws Exception {
        String other = TestAccounts.randomId();
        PrometheusWorkspace workspace = RequestScopes.callAs(other,
                () -> aps.createWorkspace("us-east-1", null, Map.of("team", "metrics"), null));
        cleanup.register(() -> RequestScopes.runAs(other,
                () -> aps.deleteWorkspace("us-east-1", workspace.getWorkspaceId())));
        when(prometheus.forward(any(), anyString(), eq("GET"), eq("api/v1/query"), any(), any(), any()))
                .thenAnswer(invocation -> reply("{\"status\":\"success\",\"data\":[]}"));
        String query = "/workspaces/" + workspace.getWorkspaceId() + "/api/v1/query?query=up";
        String refusedOnTeamMetrics = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"aps:QueryMetrics\",\"Resource\":\"*\"},{\"Effect\":\"Deny\","
                + "\"Action\":\"aps:QueryMetrics\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                + "{\"aws:ResourceTag/team\":\"metrics\"}}}]}";
        try (SignedIamUsers.User tagged = SignedIamUsers.createUser(endpoint, "aps-iam-", "access",
                onTeamMetrics("aps:QueryMetrics"));
             SignedIamUsers.User refused = SignedIamUsers.createUser(endpoint, "aps-iam-", "access",
                     refusedOnTeamMetrics)) {
            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":["
                    + quoted("arn:aws:iam::000000000000:user/" + tagged.name()) + ","
                    + quoted("arn:aws:iam::000000000000:user/" + refused.name()) + "]},"
                    + "\"Action\":\"aps:QueryMetrics\",\"Resource\":" + quoted(workspace.getArn()) + "}]}";
            RequestScopes.runAs(other, () -> aps.putResourcePolicy("us-east-1", workspace.getWorkspaceId(), policy,
                    null, null));

            send(tagged, "GET", query, null).then().statusCode(200).body("status", equalTo("success"));
            denied(send(refused, "GET", query, null), "aps:QueryMetrics");
        }
    }

    // Catches: the AMP user guide's every-scraper cluster policy not letting a scraper's service-linked role read the
    // cluster, its topics and its groups, which its principal keys decide; a policy narrowed to some topics granting
    // the others, or the collector keeping their metrics; or a role the policy grants nothing reading the cluster.
    @Test
    void theGuidesClusterPolicyLetsAScrapersServiceLinkedRoleReadOnlyWhatItGrants() {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 15);
        IamRole scraperRole = RequestScopes.callAs("000000000000",
                () -> iam.ensureServiceLinkedRole(ApsScraperService.SCRAPER_SERVICE, suffix, null));
        cleanup.register(() -> RequestScopes.runAs("000000000000",
                () -> iam.deleteServiceLinkedRoleIfPresent(scraperRole.getRoleName(), scraperRole.getRoleId())));
        MskCluster cluster = RequestScopes.callAs("000000000000", () -> msk.createCluster("aps-policy-" + suffix));
        String clusterArn = cluster.getClusterArn();
        cleanup.register(() -> RequestScopes.runAs("000000000000", () -> msk.deleteCluster(clusterArn)));
        String region = AwsArnUtils.parse(clusterArn).region();
        String topics = clusterArn.replace(":cluster/", ":topic/") + "/";
        String groups = clusterArn.replace(":cluster/", ":group/") + "/";
        String other = role("aps-not-a-scraper-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":["scraper.aps.amazonaws.com"]},"Action":"sts:AssumeRole"}]}
                """);
        String version = RequestScopes.callAs("000000000000", () -> msk.putClusterPolicy(clusterArn, null,
                everyScraper(clusterArn, topics + "*", groups + "*")));
        List<IamAuthorizedActions.ExporterGrant> grants = IamAuthorizedActions.exporterGrants("kafkaConfiguration");

        KafkaExporter.Access all = KafkaExporter.access(grants, clusterArn, JacksonConfig.jsonMapper().readTree(
                        "{\"clusterArn\": " + quoted(clusterArn) + "}"), member -> Optional.of(
                        member.equals("topicFilter") ? List.of("orders-eu", "payments") : List.of("payments-g1")),
                (action, arn) -> roleAccess.resourceRefusal(scraperRole.getArn(), action, arn, region).isEmpty())
                .orElseThrow();
        assertEquals(Map.of("topicFilter", KafkaExporter.ALL, "consumerGroupFilter", KafkaExporter.ALL),
                all.filters());
        assertEquals(Map.of("topic", List.of("orders-eu", "payments"), "consumergroup", List.of("payments-g1")),
                all.keptByLabel());
        assertTrue(roleAccess.resourceRefusal(other, "kafka-cluster:Connect", clusterArn, region).isPresent());

        RequestScopes.runAs("000000000000", () -> msk.putClusterPolicy(clusterArn, version,
                everyScraper(clusterArn, topics + "orders-*", groups + "*")));
        KafkaExporter.Access narrowed = KafkaExporter.access(grants, clusterArn, JacksonConfig.jsonMapper().readTree(
                        "{\"clusterArn\": " + quoted(clusterArn) + "}"), member -> Optional.of(
                        member.equals("topicFilter") ? List.of("orders-eu", "payments") : List.of("payments-g1")),
                (action, arn) -> roleAccess.resourceRefusal(scraperRole.getArn(), action, arn, region).isEmpty())
                .orElseThrow();
        assertEquals(Map.of("topic", List.of("orders-eu"), "consumergroup", List.of("payments-g1")),
                narrowed.keptByLabel());
    }

    /**
     * The user guide's cluster policy granting every scraper of the account, its principal keys naming the scrapers'
     * service-linked roles, on {@code clusterArn} and the topics and groups {@code topics} and {@code groups} match.
     */
    private static String everyScraper(String clusterArn, String topics, String groups) {
        String condition = """
                {"StringEquals": {"aws:PrincipalAccount": "000000000000"},
                 "ArnLike": {"aws:PrincipalArn": "arn:aws:iam::000000000000:role/aws-service-role/\
                scraper.aps.amazonaws.com/AWSServiceRoleForAmazonPrometheusScraper_*"}}""";
        return """
                {"Version": "2012-10-17", "Statement": [
                 {"Effect": "Allow", "Principal": {"AWS": "*"}, "Action": "kafka-cluster:Connect",
                  "Resource": %s, "Condition": %s},
                 {"Effect": "Allow", "Principal": {"AWS": "*"}, "Action": "kafka-cluster:DescribeTopic",
                  "Resource": %s, "Condition": %s},
                 {"Effect": "Allow", "Principal": {"AWS": "*"}, "Action": "kafka-cluster:DescribeGroup",
                  "Resource": %s, "Condition": %s}]}""".formatted(quoted(clusterArn), condition, quoted(topics),
                condition, quoted(groups), condition);
    }

    /** A role of the default account with the trust {@code trust}, named from {@code prefix}, deleted after the test. */
    private String role(String prefix, String trust) {
        return role(prefix, trust, Map.of());
    }

    /** A role as {@link #role(String, String)} makes it, tagged {@code tags}. */
    private String role(String prefix, String trust, Map<String, String> tags) {
        return role("000000000000", prefix, trust, tags);
    }

    /** A role as {@link #role(String, String, Map)} makes it, of {@code account}. */
    private String role(String account, String prefix, String trust, Map<String, String> tags) {
        String name = prefix + UUID.randomUUID().toString().substring(0, 8);
        String arn = RequestScopes.callAs(account, () -> iam.createRole(name, "/", trust, null, 3600, tags)).getArn();
        cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteRole(name)));
        return arn;
    }

    /** Gives the role {@code roleArn}, of any account, an inline policy allowing {@code action} on every resource. */
    private void allowRole(String roleArn, String action) {
        String account = AwsArnUtils.parse(roleArn).accountId();
        String name = roleArn.substring(roleArn.lastIndexOf('/') + 1);
        RequestScopes.runAs(account, () -> iam.putRolePolicy(name, "allow", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":%s,"Resource":"*"}]}
                """.formatted(quoted(action))));
        cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteRolePolicy(name, "allow")));
    }

    private static Scraper scraper(String arn) {
        Scraper scraper = new Scraper();
        scraper.setArn(arn);
        return scraper;
    }

    /** {@code value} as a JSON string. */
    private static String quoted(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static CortexSidecarClient.Reply reply(String body) {
        return new CortexSidecarClient.Reply(200, Map.of("Content-Type", List.of("application/json")),
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    /** A user of {@code account} with the inline policy {@code policy}, removed after the test, signing for AMP. */
    private AwsRequestSigner user(String account, String name, String policy) {
        AccessKey key = SignedIamUsers.createUser(iam, cleanup, account, name, "access", policy);
        return AwsRequestSigner.signedAs(key.getAccessKeyId(), key.getSecretAccessKey(), "aps");
    }

    private record Workspace(String id, String arn) {
    }

    /** A workspace {@code owner} creates with {@code body}, deleted after the test. */
    private Workspace workspace(AwsRequestSigner owner, String body) throws Exception {
        Response created = send(owner, "POST", "/workspaces", body);
        created.then().statusCode(202);
        Workspace workspace = new Workspace(created.path("workspaceId"), created.path("arn"));
        cleanup.register(() -> {
            try {
                send(owner, "DELETE", "/workspaces/" + workspace.id(), null).then().statusCode(202);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        return workspace;
    }

    /** An allow of {@code action} on any resource tagged {@code team} {@code metrics}. */
    private static String onTeamMetrics(String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                + "\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"metrics\"}}}]}";
    }

    private static String encoded(String arn) {
        return URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }

    private static String data() {
        return "{\"data\":\"" + RULES + "\"}";
    }

    private static String namespace(String name) {
        return "{\"name\":\"" + name + "\",\"data\":\"" + RULES + "\"}";
    }

    /** A detector's CreateAnomalyDetector body, aliased {@code alias}, with {@code more} members after its own. */
    private static String detector(String alias, String more) {
        return "{\"alias\":\"" + alias + "\",\"configuration\":{\"randomCutForest\":{\"query\":\"avg(x)\"}}"
                + more + "}";
    }

    private static String tagged(String team) {
        return "{\"name\":\"tagged\",\"data\":\"" + RULES + "\",\"tags\":{\"team\":\"" + team + "\"}}";
    }

    private String createWorkspace() throws Exception {
        return send(admin, "POST", "/workspaces", "{}").then().statusCode(202).extract().path("workspaceId");
    }

    private String workspaceArn(String workspaceId) throws Exception {
        return send(admin, "GET", "/workspaces/" + workspaceId, null).then().statusCode(200)
                .extract().path("workspace.arn");
    }

    private String createNamespace(String workspaceId, String name) throws Exception {
        return send(admin, "POST", "/workspaces/" + workspaceId + "/rulegroupsnamespaces", namespace(name)).then()
                .statusCode(202).extract().path("arn");
    }

    private void deleteWorkspace(String workspaceId) throws Exception {
        send(admin, "DELETE", "/workspaces/" + workspaceId, null).then().statusCode(202);
    }

    private Response send(SignedIamUsers.User user, String method, String path, String body) throws Exception {
        return send(user.signer("aps"), method, path, body);
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }
}
