package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.iam.DelegationRequestService;
import io.floci.aws.testing.CloudTrailLogFiles;
import io.floci.aws.testing.CloudTrailRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.Mockito.when;

/**
 * The caller of a recorded request is described as CloudTrail's userIdentity element types it: the
 * account's own credentials as Root, a user's key as IAMUser, a role session as AssumedRole, a
 * federation token as FederatedUser, each session with its {@code sessionContext}
 * (https://docs.aws.amazon.com/awscloudtrail/latest/userguide/cloudtrail-event-reference-user-identity.html).
 * Most cases read the record event history keeps of an IAM call the caller makes, which is recorded
 * whether IAM allows the call or refuses it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudTrailUserIdentityIntegrationTest {

    private static final String ACCOUNT = "661100000233";
    /** A delegation partner other than the one the profile registers permissions boundaries for. */
    private static final String PARTNER = "661100000234";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @TestHTTPResource("/")
    static URI baseUri;

    @Inject
    CloudTrailLogWriter writer;

    @Inject
    DelegationRequestService delegationRequests;

    @InjectMock
    JwtSignatureVerifier issuerKeys;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void callersAreRecordedAsTheirIdentityType() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucket = "ct-who-" + suffix;
        String logs = "ct-who-logs-" + suffix;
        for (String name : List.of(bucket, logs)) {
            s3(ACCOUNT).when().put("/" + name).then().statusCode(200);
            cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth(ACCOUNT, "s3"), name));
        }
        String trail = "ct-who-" + suffix;
        cloudTrail("CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"" + logs + "\"}");
        cleanup.register(() -> cloudTrail("DeleteTrail", "{\"Name\":\"" + trail + "\"}"));
        cloudTrail("PutEventSelectors", "{\"TrailName\":\"" + trail + "\",\"EventSelectors\":[{\"ReadWriteType\":"
                + "\"All\",\"IncludeManagementEvents\":false,\"DataResources\":[{\"Type\":\"AWS::S3::Object\","
                + "\"Values\":[\"arn:aws:s3:::" + bucket + "/\"]}]}]}");
        cloudTrail("StartLogging", "{\"Name\":\"" + trail + "\"}");

        String user = "ct-who-user-" + suffix;
        String userKey = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        String role = "ct-who-role-" + suffix;
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", role, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:PutObject","Resource":"*"}]}""");
        EnforcementFixtures.Session session = EnforcementFixtures.assumeRole(baseUri.getPort(), ACCOUNT, roleArn);

        s3(ACCOUNT).body("r").when().put("/" + bucket + "/root.txt").then().statusCode(200);
        s3(userKey).body("u").when().put("/" + bucket + "/user.txt").then().statusCode(403);
        s3(session.accessKeyId()).header("X-Amz-Security-Token", session.sessionToken()).body("s")
                .when().put("/" + bucket + "/role.txt").then().statusCode(200);

        JsonNode root = record(logs, "root.txt").path("userIdentity");
        assertThat(root.path("type").asString(), equalTo("Root"));
        assertThat(root.path("principalId").asString(), equalTo(ACCOUNT));
        assertThat(root.path("arn").asString(), equalTo("arn:aws:iam::" + ACCOUNT + ":root"));
        assertThat(root.has("userName"), equalTo(false));

        JsonNode refused = record(logs, "user.txt");
        assertThat(refused.path("userIdentity").path("type").asString(), equalTo("IAMUser"));
        assertThat(refused.path("userIdentity").path("userName").asString(), equalTo(user));
        assertThat(refused.path("errorMessage").asString(),
                startsWith("User: arn:aws:iam::" + ACCOUNT + ":user/" + user + " is not authorized to perform"));

        JsonNode assumed = record(logs, "role.txt").path("userIdentity");
        assertThat(assumed.path("type").asString(), equalTo("AssumedRole"));
        assertThat(assumed.path("arn").asString(),
                equalTo("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + role + "/" + EnforcementFixtures.SESSION_NAME));
        assertThat(assumed.path("principalId").asString(), matchesPattern("AROA\\w+:" + EnforcementFixtures.SESSION_NAME));
        JsonNode issuer = assumed.path("sessionContext").path("sessionIssuer");
        assertThat(issuer.path("type").asString(), equalTo("Role"));
        assertThat(issuer.path("arn").asString(), equalTo(roleArn));
        assertThat(issuer.path("userName").asString(), equalTo(role));
        assertThat(assumed.path("principalId").asString(), startsWith(issuer.path("principalId").asString() + ":"));
        assertThat(assumed.path("sessionContext").path("attributes").path("creationDate").asString(),
                matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"));
        assertThat(assumed.path("sessionContext").path("attributes").path("mfaAuthenticated").asString(),
                equalTo("false"));
    }

    /**
     * A session minted with a source identity names it in {@code sessionContext}: "In service API
     * events, sourceIdentity is found in the sessionContext block". A session that is not a web
     * identity session has no {@code webIdFederationData}.
     */
    @Test
    void aRoleSessionRecordsItsSourceIdentity() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "ct-who-src-" + suffix;
        String userKey = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "assume", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["sts:AssumeRole","sts:SetSourceIdentity"],"Resource":"*"}]}""");
        String role = "ct-who-src-role-" + suffix;
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", role, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},
                  "Action":["sts:AssumeRole","sts:SetSourceIdentity"]}]}""".formatted(ACCOUNT), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"iam:ListRoles","Resource":"*"}]}""");

        XmlPath assumed = sts(userKey, null, "AssumeRole", "RoleArn", roleArn, "RoleSessionName", "src-session",
                "SourceIdentity", "alice");
        String base = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        String sessionKey = assumed.getString(base + "AccessKeyId");

        JsonNode identity = historyIdentity(sessionKey, assumed.getString(base + "SessionToken"));
        assertThat(identity.path("type").asString(), equalTo("AssumedRole"));
        assertThat(identity.path("accessKeyId").asString(), equalTo(sessionKey));
        assertThat(identity.path("arn").asString(),
                equalTo("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + role + "/src-session"));
        JsonNode sessionContext = identity.path("sessionContext");
        assertThat(sessionContext.path("sourceIdentity").asString(), equalTo("alice"));
        assertThat(sessionContext.has("webIdFederationData"), equalTo(false));
    }

    /**
     * A federation token's caller is a FederatedUser whose {@code sessionIssuer} is the identity that
     * called GetFederationToken: "The sessionIssuer element indicates if the API was called with root
     * or IAM user credentials", with the user's name for an IAM user and no {@code userName} for the
     * root of an account without an alias.
     */
    @Test
    void aFederationTokenRecordsTheIdentityThatIssuedIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "ct-who-fed-" + suffix;
        String userKey = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "federate", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["sts:GetFederationToken","iam:ListRoles"],"Resource":"*"}]}""");
        String userId = iamUserId(user);

        String fromUser = "fu-" + suffix;
        JsonNode federated = federatedIdentity(userKey, fromUser);
        assertThat(federated.path("type").asString(), equalTo("FederatedUser"));
        assertThat(federated.path("principalId").asString(), equalTo(ACCOUNT + ":" + fromUser));
        assertThat(federated.path("arn").asString(),
                equalTo("arn:aws:sts::" + ACCOUNT + ":federated-user/" + fromUser));
        assertThat(federated.has("userName"), equalTo(false));
        JsonNode issuer = federated.path("sessionContext").path("sessionIssuer");
        assertThat(issuer.path("type").asString(), equalTo("IAMUser"));
        assertThat(issuer.path("principalId").asString(), equalTo(userId));
        assertThat(issuer.path("arn").asString(), equalTo("arn:aws:iam::" + ACCOUNT + ":user/" + user));
        assertThat(issuer.path("accountId").asString(), equalTo(ACCOUNT));
        assertThat(issuer.path("userName").asString(), equalTo(user));
        assertThat(federated.path("sessionContext").path("attributes").path("mfaAuthenticated").asString(),
                equalTo("false"));
        assertThat(federated.path("sessionContext").path("attributes").path("creationDate").asString(),
                matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"));

        String fromRoot = "fr-" + suffix;
        JsonNode rootIssuer = federatedIdentity(ACCOUNT, fromRoot).path("sessionContext").path("sessionIssuer");
        assertThat(rootIssuer.path("type").asString(), equalTo("Root"));
        assertThat(rootIssuer.path("principalId").asString(), equalTo(ACCOUNT));
        assertThat(rootIssuer.path("arn").asString(), equalTo("arn:aws:iam::" + ACCOUNT + ":root"));
        assertThat(rootIssuer.path("accountId").asString(), equalTo(ACCOUNT));
        assertThat(rootIssuer.has("userName"), equalTo(false));
    }

    /**
     * GetSessionToken's credentials act as the user or the root that minted them, and being
     * temporary they carry a {@code sessionContext}: "If the request was made with temporary security
     * credentials, sessionContext provides information about the session created for those
     * credentials." Its {@code mfaAuthenticated} is "true if the root user or IAM user who used their
     * credentials for the request also authenticated with an MFA device; otherwise, false".
     */
    @Test
    void aSessionTokenIsItsIssuerWithTheSessionsAttributes() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "ct-who-gst-" + suffix;
        String userKey = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "session", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["sts:GetSessionToken","iam:ListRoles"],"Resource":"*"}]}""");

        JsonNode userSession = sessionTokenIdentity(userKey);
        assertThat(userSession.path("type").asString(), equalTo("IAMUser"));
        assertThat(userSession.path("userName").asString(), equalTo(user));
        assertThat(userSession.path("accessKeyId").asString(), startsWith("ASIA"));
        assertThat(userSession.path("sessionContext").path("attributes").path("mfaAuthenticated").asString(),
                equalTo("false"));
        assertThat(userSession.path("sessionContext").path("attributes").path("creationDate").asString(),
                matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"));

        EnforcementFixtures.MfaDevice device = EnforcementFixtures.enableMfaDevice(baseUri.getPort(),
                auth(ACCOUNT, "iam"), user);
        JsonNode mfaSession = sessionTokenIdentity(userKey, "SerialNumber", device.serialNumber(),
                "TokenCode", device.codeNow());
        assertThat(mfaSession.path("sessionContext").path("attributes").path("mfaAuthenticated").asString(),
                equalTo("true"));

        JsonNode rootSession = sessionTokenIdentity(ACCOUNT);
        assertThat(rootSession.path("type").asString(), equalTo("Root"));
        assertThat(rootSession.path("principalId").asString(), equalTo(ACCOUNT));
        assertThat(rootSession.path("arn").asString(), equalTo("arn:aws:iam::" + ACCOUNT + ":root"));
        assertThat(rootSession.path("sessionContext").path("attributes").path("mfaAuthenticated").asString(),
                equalTo("false"));
        assertThat(rootSession.path("sessionContext").path("attributes").has("creationDate"), equalTo(true));
    }

    /**
     * A role session assumed by a user who authenticated with an MFA device is recorded with
     * {@code mfaAuthenticated} true, whether the user presented the device to AssumeRole or signed
     * the call with a GetSessionToken session opened with it: "If the IAM user assumes an IAM role,
     * CloudTrail will also log mfaAuthenticated: true in the sessionContext attributes for actions
     * performed using the assumed role"
     * (https://docs.aws.amazon.com/IAM/latest/UserGuide/id_credentials_mfa_configure-api-require.html).
     * A role assumed without MFA is recorded with false.
     */
    @Test
    void aRoleAssumedWithMfaIsRecordedAsMfaAuthenticated() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String role = "ct-who-mfa-role-" + suffix;
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", role, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole"}]}""".formatted(ACCOUNT), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"iam:ListRoles","Resource":"*"}]}""");
        String presenting = "ct-who-mfa-" + suffix;
        String presentingKey = mfaUser(presenting);
        EnforcementFixtures.MfaDevice device = EnforcementFixtures.enableMfaDevice(baseUri.getPort(),
                auth(ACCOUNT, "iam"), presenting);

        JsonNode withCode = assumedRoleIdentity(presentingKey, null, roleArn, "SerialNumber", device.serialNumber(),
                "TokenCode", device.codeNow());
        assertThat(withCode.path("type").asString(), equalTo("AssumedRole"));
        assertThat(withCode.path("sessionContext").path("attributes").path("mfaAuthenticated").asString(),
                equalTo("true"));
        JsonNode withoutCode = assumedRoleIdentity(presentingKey, null, roleArn);
        assertThat(withoutCode.path("sessionContext").path("attributes").path("mfaAuthenticated").asString(),
                equalTo("false"));

        String signedIn = "ct-who-mfa-gst-" + suffix;
        String signedInKey = mfaUser(signedIn);
        EnforcementFixtures.MfaDevice signedInDevice = EnforcementFixtures.enableMfaDevice(baseUri.getPort(),
                auth(ACCOUNT, "iam"), signedIn);
        XmlPath mfaSession = sts(signedInKey, null, "GetSessionToken", "SerialNumber",
                signedInDevice.serialNumber(), "TokenCode", signedInDevice.codeNow());
        String base = "GetSessionTokenResponse.GetSessionTokenResult.Credentials.";
        JsonNode fromMfaSession = assumedRoleIdentity(mfaSession.getString(base + "AccessKeyId"),
                mfaSession.getString(base + "SessionToken"), roleArn);
        assertThat(fromMfaSession.path("sessionContext").path("attributes").path("mfaAuthenticated").asString(),
                equalTo("true"));
    }

    /** A user allowed to open sessions and assume roles, and its access key. */
    private String mfaUser(String user) {
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "assume", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["sts:AssumeRole","sts:GetSessionToken"],"Resource":"*"}]}""");
        return key;
    }

    private JsonNode assumedRoleIdentity(String callerKey, String callerToken, String roleArn, String... mfa) {
        List<String> params = new ArrayList<>(List.of("RoleArn", roleArn, "RoleSessionName", "mfa-session"));
        params.addAll(List.of(mfa));
        XmlPath assumed = sts(callerKey, callerToken, "AssumeRole", params.toArray(String[]::new));
        String base = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        return historyIdentity(assumed.getString(base + "AccessKeyId"), assumed.getString(base + "SessionToken"));
    }

    /**
     * The root's long-term key carries no {@code sessionContext}, and the root of an account with an
     * alias is named by it: "If the userIdentity type is Root, and you set an alias for your account,
     * the userName field contains your account alias."
     */
    @Test
    void theRootIsNamedByItsAccountsAlias() {
        String account = String.valueOf(ThreadLocalRandom.current().nextLong(100_000_000_000L, 1_000_000_000_000L));
        String alias = "ct-who-" + UUID.randomUUID().toString().substring(0, 8);

        JsonNode unnamed = historyIdentity(account, account, null);
        assertThat(unnamed.path("type").asString(), equalTo("Root"));
        assertThat(unnamed.path("accessKeyId").asString(), equalTo(account));
        assertThat(unnamed.has("userName"), equalTo(false));
        assertThat(unnamed.has("sessionContext"), equalTo(false));

        iam(account, null, "CreateAccountAlias", "AccountAlias", alias).statusCode(200);
        cleanup.register(() -> iam(account, null, "DeleteAccountAlias", "AccountAlias", alias));
        JsonNode named = historyIdentity(account, account, null);
        assertThat(named.path("type").asString(), equalTo("Root"));
        assertThat(named.path("userName").asString(), equalTo(alias));
    }

    /**
     * A session a web identity token opened names its provider in {@code webIdFederationData}: "If
     * the request was made with temporary security credentials obtained by web identity federation,
     * webIdFederationData lists information about the identity provider". For a role that trusts an
     * IAM OIDC identity provider that is the provider's ARN, with empty {@code attributes}, as the
     * guide's example of a session opened through an IAM OIDC identity provider records it.
     */
    @Test
    void aWebIdentitySessionNamesItsIdentityProvider() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String host = "ct-who-" + suffix + ".example.test";
        String issuer = "https://" + host;
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        when(issuerKeys.signingKey(issuer, "k1")).thenReturn(Optional.of((RSAPublicKey) pair.getPublic()));
        String providerArn = iam(ACCOUNT, null, "CreateOpenIDConnectProvider", "Url", issuer,
                "ClientIDList.member.1", "sts.amazonaws.com",
                "ThumbprintList.member.1", "0000000000000000000000000000000000000000")
                .statusCode(200).extract().xmlPath()
                .getString("CreateOpenIDConnectProviderResponse.CreateOpenIDConnectProviderResult"
                        + ".OpenIDConnectProviderArn");
        cleanup.register(() -> iam(ACCOUNT, null, "DeleteOpenIDConnectProvider",
                "OpenIDConnectProviderArn", providerArn));
        String role = "ct-who-web-" + suffix;
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", role, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Federated":"%s"},
                  "Action":"sts:AssumeRoleWithWebIdentity",
                  "Condition":{"StringEquals":{"%s:sub":"web-user"}}}]}""".formatted(providerArn, host), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"iam:ListRoles","Resource":"*"}]}""");

        XmlPath assumed = given().port(baseUri.getPort())
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "AssumeRoleWithWebIdentity").formParam("Version", "2011-06-15")
                .formParam("RoleArn", roleArn).formParam("RoleSessionName", "web-session")
                .formParam("WebIdentityToken", token(issuer, "k1", pair))
                .when().post("/").then().statusCode(200).extract().xmlPath();
        String base = "AssumeRoleWithWebIdentityResponse.AssumeRoleWithWebIdentityResult.Credentials.";

        JsonNode identity = historyIdentity(assumed.getString(base + "AccessKeyId"),
                assumed.getString(base + "SessionToken"));
        assertThat(identity.path("type").asString(), equalTo("AssumedRole"));
        assertThat(identity.path("sessionContext").path("sessionIssuer").path("arn").asString(), equalTo(roleArn));
        JsonNode federation = identity.path("sessionContext").path("webIdFederationData");
        assertThat(federation.path("federatedProvider").asString(), equalTo(providerArn));
        assertThat(federation.path("attributes").isObject(), equalTo(true));
        assertThat(federation.path("attributes").size(), equalTo(0));
    }

    /**
     * Credentials GetDelegatedAccessToken exchanged for a request a role session approved act as that
     * session, and are recorded as it, with the role's ID: the temporary delegation guide's example of
     * a delegated action records "principalId": "AIDACKCEVSQ6C2EXAMPLE:Role-Session-Name" for
     * "assumed-role/Role-Name/Role-Session-Name", and the role's ID as its {@code sessionIssuer}'s
     * (https://docs.aws.amazon.com/IAM/latest/UserGuide/temporary-delegation-cloudtrail.html).
     */
    @Test
    void delegatedCredentialsAreRecordedAsTheRoleSessionThatApprovedThem() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String role = "ct-who-dlg-" + suffix;
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", role, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["iam:AssociateDelegationRequest",
                  "iam:AcceptDelegationRequest","iam:SendDelegationToken","iam:ListRoles"],"Resource":"*"}]}""");
        EnforcementFixtures.Session approver = EnforcementFixtures.assumeRole(baseUri.getPort(), ACCOUNT, roleArn);
        String id = iam(PARTNER, null, "CreateDelegationRequest", "Description", "Set up the integration",
                "NotificationChannel", "arn:aws:sns:us-east-1:" + PARTNER + ":partner-notifications",
                "RequestorWorkflowId", "workflow-" + suffix, "SessionDuration", "3600", "OwnerAccountId", ACCOUNT,
                "Permissions.PolicyTemplateArn", "arn:aws:iam::partner:policy/template/example",
                "Permissions.Parameters.member.1.Name", "BucketName",
                "Permissions.Parameters.member.1.Type", "string",
                "Permissions.Parameters.member.1.Values.member.1", "example-bucket")
                .statusCode(200).extract().xmlPath()
                .getString("CreateDelegationRequestResponse.CreateDelegationRequestResult.DelegationRequestId");
        for (String action : List.of("AssociateDelegationRequest", "AcceptDelegationRequest", "SendDelegationToken")) {
            iam(approver.accessKeyId(), approver.sessionToken(), action, "DelegationRequestId", id).statusCode(200);
        }
        String token = RequestScopes.callAs(ACCOUNT, () -> delegationRequests.get(ACCOUNT, id).getExchangeToken());
        XmlPath exchanged = sts(PARTNER, null, "GetDelegatedAccessToken", "TradeInToken", token);
        String base = "GetDelegatedAccessTokenResponse.GetDelegatedAccessTokenResult.Credentials.";
        String roleId = iam(ACCOUNT, null, "GetRole", "RoleName", role).statusCode(200).extract().xmlPath()
                .getString("GetRoleResponse.GetRoleResult.Role.RoleId");

        JsonNode identity = historyIdentity(exchanged.getString(base + "AccessKeyId"),
                exchanged.getString(base + "SessionToken"));
        assertThat(identity.path("type").asString(), equalTo("AssumedRole"));
        assertThat(identity.path("principalId").asString(), equalTo(roleId + ":" + EnforcementFixtures.SESSION_NAME));
        assertThat(identity.path("arn").asString(),
                equalTo("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + role + "/" + EnforcementFixtures.SESSION_NAME));
        JsonNode issuer = identity.path("sessionContext").path("sessionIssuer");
        assertThat(issuer.path("type").asString(), equalTo("Role"));
        assertThat(issuer.path("principalId").asString(), equalTo(roleId));
        assertThat(issuer.path("arn").asString(), equalTo(roleArn));
        assertThat(issuer.path("userName").asString(), equalTo(role));
    }

    private JsonNode federatedIdentity(String callerKey, String name) {
        XmlPath token = sts(callerKey, null, "GetFederationToken", "Name", name, "Policy",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"iam:ListRoles\","
                        + "\"Resource\":\"*\"}]}");
        String base = "GetFederationTokenResponse.GetFederationTokenResult.Credentials.";
        return historyIdentity(token.getString(base + "AccessKeyId"), token.getString(base + "SessionToken"));
    }

    private JsonNode sessionTokenIdentity(String callerKey, String... params) {
        XmlPath token = sts(callerKey, null, "GetSessionToken", params);
        String base = "GetSessionTokenResponse.GetSessionTokenResult.Credentials.";
        return historyIdentity(token.getString(base + "AccessKeyId"), token.getString(base + "SessionToken"));
    }

    private String iamUserId(String user) {
        return iam(ACCOUNT, null, "GetUser", "UserName", user).statusCode(200).extract().xmlPath()
                .getString("GetUserResponse.GetUserResult.User.UserId");
    }

    private XmlPath sts(String accessKeyId, String sessionToken, String action, String... params) {
        return query("sts", "2011-06-15", accessKeyId, sessionToken, action, params)
                .statusCode(200).extract().xmlPath();
    }

    private ValidatableResponse iam(String accessKeyId, String sessionToken, String action,
                                    String... params) {
        return query("iam", "2010-05-08", accessKeyId, sessionToken, action, params);
    }

    /** A Query-protocol call to {@code service}, signed as {@code accessKeyId} with its session token, if any. */
    private ValidatableResponse query(String service, String version, String accessKeyId, String sessionToken,
                                      String action, String... params) {
        RequestSpecification request = given().port(baseUri.getPort())
                .header("Authorization", auth(accessKeyId, service))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action).formParam("Version", version);
        if (sessionToken != null) {
            request = request.header("X-Amz-Security-Token", sessionToken);
        }
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request.when().post("/").then();
    }

    private JsonNode historyIdentity(String accessKeyId, String sessionToken) {
        return historyIdentity(ACCOUNT, accessKeyId, sessionToken);
    }

    /**
     * The caller signing with {@code accessKeyId} as the newest record of an IAM {@code ListRoles} it
     * made reads in {@code account}'s event history, looked up by its access key.
     */
    private JsonNode historyIdentity(String account, String accessKeyId, String sessionToken) {
        iam(accessKeyId, sessionToken, "ListRoles");
        String events = CloudTrailRequests.invokeCloudTrail(auth(account, "cloudtrail"), "LookupEvents",
                        "{\"LookupAttributes\":[{\"AttributeKey\":\"AccessKeyId\",\"AttributeValue\":\""
                                + accessKeyId + "\"}]}")
                .then().statusCode(200).extract().asString();
        for (JsonNode event : MAPPER.readTree(events).path("Events")) {
            if ("ListRoles".equals(event.path("EventName").asString())) {
                return MAPPER.readTree(event.path("CloudTrailEvent").asString()).path("userIdentity");
            }
        }
        throw new AssertionError("no ListRoles by " + accessKeyId + " in " + events);
    }

    private String token(String issuer, String keyId, KeyPair pair) throws GeneralSecurityException {
        String header = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + keyId + "\"}";
        String payload = "{\"iss\":\"" + issuer + "\",\"sub\":\"web-user\",\"aud\":\"sts.amazonaws.com\","
                + "\"exp\":" + (System.currentTimeMillis() / 1000 + 3600) + "}";
        String signingInput = Base64Url.encode(header.getBytes(StandardCharsets.UTF_8)) + "."
                + Base64Url.encode(payload.getBytes(StandardCharsets.UTF_8));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(pair.getPrivate());
        signature.update(signingInput.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + Base64Url.encode(signature.sign());
    }

    private RequestSpecification s3(String accessKeyId) {
        return given().port(baseUri.getPort()).header("Authorization", auth(accessKeyId, "s3"));
    }

    private void cloudTrail(String action, String body) {
        CloudTrailRequests.invokeCloudTrail(auth(ACCOUNT, "cloudtrail"), action, body).then().statusCode(200);
    }

    /** The one record the trail delivered to {@code logs} of a request on the object {@code key}. */
    private JsonNode record(String logs, String key) throws IOException {
        writer.flushNow();
        List<JsonNode> found = CloudTrailLogFiles.records(logs, auth(ACCOUNT, "s3")).stream()
                .filter(record -> key.equals(record.path("requestParameters").path("key").asString()))
                .toList();
        assertThat(key + " in " + found, found, hasSize(1));
        return found.getFirst();
    }
}
