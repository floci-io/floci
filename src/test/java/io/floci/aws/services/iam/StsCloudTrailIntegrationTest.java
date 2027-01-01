package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudtrail.CloudTrailLogWriter;
import io.floci.aws.services.eks.EksOidcService;
import io.floci.aws.testing.CloudTrailLogFiles;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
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
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static io.floci.aws.testing.CloudTrailRequests.invokeCloudTrail;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.TestPatterns.UUID_PATTERN;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;

/**
 * STS API calls reach a trail's log files as CloudTrail management events, with the read-only flag
 * and the response elements the IAM User Guide's table gives each, and no secret access key.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StsCloudTrailIntegrationTest {

    private static final String ACCOUNT = "661100000252";
    private static final String OTHER_ACCOUNT = "661100000253";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String EXPIRATION = "[A-Z][a-z]{2} \\d{1,2}, \\d{4}, \\d{1,2}:\\d{2}:\\d{2} [AP]M";

    @TestHTTPResource("/")
    static URI baseUri;

    @Inject
    CloudTrailLogWriter writer;

    @Inject
    EksOidcService oidc;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void stsCallsAreRecordedAsManagementEvents() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String logs = "ct-sts-logs-" + suffix;
        startTrail("ct-sts-" + suffix, logs, true);
        String user = "ct-sts-user-" + suffix;
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "assume", allowAll());
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "ct-sts-role-" + suffix,
                trusting("arn:aws:iam::" + ACCOUNT + ":user/" + user), allowAll());
        // IAM refuses a trust policy naming a user it does not hold, so the closed role trusts another user.
        String nobody = "ct-sts-nobody-" + suffix;
        EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), nobody);
        String closedRoleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "ct-sts-closed-" + suffix, trusting("arn:aws:iam::" + ACCOUNT + ":user/" + nobody), allowAll());

        XmlPath assumed = sts(caller.accessKeyId(), "AssumeRole", "RoleArn", roleArn,
                "RoleSessionName", "night-" + suffix, "DurationSeconds", "900",
                "Tags.member.1.Key", "team", "Tags.member.1.Value", "ops").statusCode(200).extract().xmlPath();
        String result = "AssumeRoleResponse.AssumeRoleResult.";
        String sessionKey = assumed.getString(result + "Credentials.AccessKeyId");
        String sessionSecret = assumed.getString(result + "Credentials.SecretAccessKey");
        sts(caller.accessKeyId(), "GetCallerIdentity").statusCode(200);
        XmlPath token = sts(caller.accessKeyId(), "GetSessionToken", "DurationSeconds", "900")
                .statusCode(200).extract().xmlPath();
        String tokenSecret = token.getString("GetSessionTokenResponse.GetSessionTokenResult.Credentials.SecretAccessKey");
        sts(caller.accessKeyId(), "AssumeRole", "RoleArn", closedRoleArn, "RoleSessionName", "denied-" + suffix)
                .statusCode(403);
        sts(ACCOUNT, "GetAccessKeyInfo", "AccessKeyId", caller.accessKeyId()).statusCode(200);

        List<JsonNode> records = stsRecords(logs);

        List<JsonNode> assumes = byCaller(records, "AssumeRole", caller.accessKeyId());
        assertThat(assumes.toString(), assumes, hasSize(2));
        JsonNode assumeRole = assumes.stream().filter(r -> !r.has("errorCode")).findFirst().orElseThrow();
        assertThat(assumeRole.path("eventCategory").asString(), equalTo("Management"));
        assertThat(assumeRole.path("managementEvent").asBoolean(), equalTo(true));
        assertThat(assumeRole.path("readOnly").asBoolean(), equalTo(true));
        assertThat(assumeRole.path("awsRegion").asString(), equalTo("us-east-1"));
        assertThat(assumeRole.path("recipientAccountId").asString(), equalTo(ACCOUNT));
        // Only a call that two accounts record carries the ID that ties their records together.
        assertThat(assumeRole.has("sharedEventID"), equalTo(false));
        assertThat(assumeRole.path("sourceIPAddress").asString(), equalTo("127.0.0.1"));
        assertThat(assumeRole.path("userAgent").asString(), not(emptyOrNullString()));
        assertThat(assumeRole.path("userIdentity").path("userName").asString(), equalTo(user));
        JsonNode request = assumeRole.path("requestParameters");
        assertThat(request.path("roleArn").asString(), equalTo(roleArn));
        assertThat(request.path("roleSessionName").asString(), equalTo("night-" + suffix));
        assertThat(request.path("durationSeconds").isInt(), equalTo(true));
        assertThat(request.path("durationSeconds").asInt(), equalTo(900));
        assertThat(request.path("tags").get(0).path("key").asString(), equalTo("team"));
        assertThat(request.path("tags").get(0).path("value").asString(), equalTo("ops"));
        JsonNode response = assumeRole.path("responseElements");
        JsonNode credentials = response.path("credentials");
        assertThat(credentials.path("accessKeyId").asString(), equalTo(sessionKey));
        assertThat(credentials.path("sessionToken").asString(), not(emptyOrNullString()));
        assertThat(credentials.path("expiration").asString(), matchesPattern(EXPIRATION));
        assertThat(credentials.has("secretAccessKey"), equalTo(false));
        assertThat(assumeRole.toString().contains(sessionSecret), equalTo(false));
        assertThat(response.path("assumedRoleUser").path("arn").asString(),
                equalTo("arn:aws:sts::" + ACCOUNT + ":assumed-role/ct-sts-role-" + suffix + "/night-" + suffix));
        // The record carries the sizes the call answered, typed as numbers.
        assertThat(response.path("sessionTokenSize").isInt(), equalTo(true));
        assertThat(response.path("sessionTokenSize").asInt(), equalTo(assumed.getInt(result + "SessionTokenSize")));
        assertThat(response.path("sessionTokenUtilization").asInt(),
                equalTo(assumed.getInt(result + "SessionTokenUtilization")));
        assertThat(assumeRole.path("additionalEventData").path("RequestDetails").path("endpointType").asString(),
                equalTo("regional"));
        assertThat(assumeRole.path("additionalEventData").path("RequestDetails").path("awsServingRegion").asString(),
                equalTo("us-east-1"));
        JsonNode resource = assumeRole.path("resources").get(0);
        assertThat(resource.path("type").asString(), equalTo("AWS::IAM::Role"));
        assertThat(resource.path("ARN").asString(), equalTo(roleArn));
        assertThat(resource.path("accountId").asString(), equalTo(ACCOUNT));

        JsonNode refused = assumes.stream().filter(r -> r.has("errorCode")).findFirst().orElseThrow();
        assertThat(refused.path("errorCode").asString(), equalTo("AccessDenied"));
        assertThat(refused.path("errorMessage").asString(), matchesPattern(".*not authorized to perform: sts:AssumeRole.*"));
        assertThat(refused.path("requestParameters").isNull(), equalTo(true));
        assertThat(refused.path("responseElements").isNull(), equalTo(true));
        assertThat(refused.has("additionalEventData"), equalTo(false));
        assertThat(refused.has("resources"), equalTo(false));

        JsonNode whoAmI = only(records, "GetCallerIdentity", caller.accessKeyId());
        assertThat(whoAmI.path("readOnly").asBoolean(), equalTo(true));
        assertThat(whoAmI.path("requestParameters").isNull(), equalTo(true));
        assertThat(whoAmI.path("responseElements").isNull(), equalTo(true));
        assertThat(whoAmI.path("additionalEventData").path("RequestDetails").path("endpointType").asString(),
                equalTo("regional"));

        JsonNode sessionToken = only(records, "GetSessionToken", caller.accessKeyId());
        assertThat(sessionToken.path("readOnly").asBoolean(), equalTo(false));
        assertThat(sessionToken.path("requestParameters").path("durationSeconds").asInt(), equalTo(900));
        assertThat(sessionToken.path("responseElements").path("credentials").path("expiration").asString(),
                matchesPattern(EXPIRATION));
        assertThat(sessionToken.toString().contains(tokenSecret), equalTo(false));
        assertThat(sessionToken.path("responseElements").has("packedPolicySize"), equalTo(false));
        assertThat(sessionToken.path("responseElements").path("sessionTokenSize").isInt(), equalTo(true));

        JsonNode keyInfo = only(records, "GetAccessKeyInfo", ACCOUNT);
        assertThat(keyInfo.path("readOnly").asBoolean(), equalTo(true));
        assertThat(keyInfo.path("requestParameters").path("accessKeyId").asString(), equalTo(caller.accessKeyId()));
        assertThat(keyInfo.path("responseElements").isNull(), equalTo(true));
    }

    @Test
    void aCallIamEnforcementRefusesIsRecordedAsItsRefusalAnswered() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String logs = "ct-sts-logs-" + suffix;
        startTrail("ct-sts-" + suffix, logs, true);
        String user = "ct-sts-denied-" + suffix;
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user);
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "ct-sts-role-" + suffix,
                trusting("arn:aws:iam::" + ACCOUNT + ":user/" + user), allowAll());
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "deny",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + EnforcementFixtures.statement("Deny", "sts:AssumeRole", "*")
                        + "," + EnforcementFixtures.statement("Deny", "sts:GetWebIdentityToken", "*") + "]}");

        XmlPath refusal = sts(caller.accessKeyId(), "AssumeRole", "RoleArn", roleArn, "RoleSessionName", "s-" + suffix)
                .statusCode(403).extract().xmlPath();
        sts(caller.accessKeyId(), "GetWebIdentityToken", "Audience.member.1", "https://api.example.com",
                "SigningAlgorithm", "RS256").statusCode(403);

        List<JsonNode> records = stsRecords(logs);
        JsonNode tokenRefused = only(records, "GetWebIdentityToken", caller.accessKeyId());
        assertThat(tokenRefused.path("errorCode").asString(), equalTo("AccessDenied"));
        assertThat(tokenRefused.path("readOnly").asBoolean(), equalTo(false));
        assertThat(tokenRefused.path("requestParameters").isNull(), equalTo(true));

        JsonNode refused = only(records, "AssumeRole", caller.accessKeyId());
        assertThat(refused.path("errorCode").asString(), equalTo("AccessDenied"));
        assertThat(refused.path("errorMessage").asString(), equalTo(refusal.getString("ErrorResponse.Error.Message")));
        assertThat(refused.path("requestID").asString(), equalTo(refusal.getString("ErrorResponse.RequestId")));
        assertThat(refused.path("readOnly").asBoolean(), equalTo(true));
        assertThat(refused.path("requestParameters").isNull(), equalTo(true));
        assertThat(refused.path("responseElements").isNull(), equalTo(true));
    }

    /** IAM enforcement refuses GetFederationToken to session credentials before STS runs it; the refusal is recorded. */
    @Test
    void aSessionsGetFederationTokenRefusalIsRecorded() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String logs = "ct-sts-logs-" + suffix;
        startTrail("ct-sts-" + suffix, logs, true);
        String user = "ct-sts-fed-" + suffix;
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "all", allowAll());
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "ct-sts-fed-" + suffix,
                trusting("arn:aws:iam::" + ACCOUNT + ":user/" + user), allowAll());
        String sessionKey = sts(caller.accessKeyId(), "AssumeRole", "RoleArn", roleArn,
                "RoleSessionName", "fed-" + suffix).statusCode(200).extract().xmlPath()
                .getString("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId");

        XmlPath refusal = sts(sessionKey, "GetFederationToken", "Name", "fed-" + suffix)
                .statusCode(403).extract().xmlPath();

        JsonNode refused = only(stsRecords(logs), "GetFederationToken", sessionKey);
        assertThat(refused.path("errorCode").asString(), equalTo("AccessDenied"));
        assertThat(refused.path("errorMessage").asString(), equalTo(refusal.getString("ErrorResponse.Error.Message")));
        assertThat(refused.path("requestID").asString(), equalTo(refusal.getString("ErrorResponse.RequestId")));
        assertThat(refused.path("readOnly").asBoolean(), equalTo(false));
        assertThat(refused.path("requestParameters").isNull(), equalTo(true));
    }

    /** A refused request that names its call with the Query API's legacy {@code Operation} is recorded as that call. */
    @Test
    void aRefusalOfACallNamedByOperationIsRecorded() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String logs = "ct-sts-logs-" + suffix;
        startTrail("ct-sts-" + suffix, logs, true);
        String user = "ct-sts-op-" + suffix;
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user);
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "ct-sts-op-" + suffix,
                trusting("arn:aws:iam::" + ACCOUNT + ":user/" + user), allowAll());
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "deny",
                "{\"Version\":\"2012-10-17\",\"Statement\":["
                        + EnforcementFixtures.statement("Deny", "sts:AssumeRole", "*") + "]}");

        given().port(baseUri.getPort()).header("Authorization", auth(caller.accessKeyId(), "sts"))
                .formParam("Operation", "AssumeRole").formParam("Version", "2011-06-15")
                .formParam("RoleArn", roleArn).formParam("RoleSessionName", "op-" + suffix)
                .when().post("/").then().statusCode(403);

        JsonNode refused = only(stsRecords(logs), "AssumeRole", caller.accessKeyId());
        assertThat(refused.path("errorCode").asString(), equalTo("AccessDenied"));
        assertThat(refused.path("requestParameters").isNull(), equalTo(true));
    }

    /**
     * A role assumed from another account is recorded in both: the call "is logged in the calling account and the
     * account where the AWS STS operation is performed" (IAM User Guide), the role's account naming the caller as
     * an {@code AWSAccount}, by its account and principal ID. The two records share the request ID and a
     * {@code sharedEventID}, each with its own {@code eventID} and {@code recipientAccountId}. A refusal is recorded
     * only in the caller's: "CloudTrail does not log denied AWS STS requests in the target account for
     * cross-account role assumptions".
     */
    @Test
    void aRoleAssumedFromAnotherAccountIsRecordedInBothAccounts() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String user = "ct-sts-x-" + suffix;
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(OTHER_ACCOUNT, "iam"),
                user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(OTHER_ACCOUNT, "iam"), user, "assume", allowAll());
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "ct-sts-x-" + suffix,
                trusting("arn:aws:iam::" + OTHER_ACCOUNT + ":user/" + user), allowAll());
        // IAM refuses a trust policy naming a user it does not hold, so the closed role trusts another user.
        String nobody = "ct-sts-x-nobody-" + suffix;
        EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(OTHER_ACCOUNT, "iam"), nobody);
        String closedRoleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "ct-sts-x-closed-" + suffix, trusting("arn:aws:iam::" + OTHER_ACCOUNT + ":user/" + nobody),
                allowAll());

        String requestId = sts(caller.accessKeyId(), "AssumeRole", "RoleArn", roleArn,
                "RoleSessionName", "cross-" + suffix).statusCode(200).extract().xmlPath()
                .getString("AssumeRoleResponse.ResponseMetadata.RequestId");
        sts(caller.accessKeyId(), "AssumeRole", "RoleArn", closedRoleArn, "RoleSessionName", "denied-" + suffix)
                .statusCode(403);

        List<JsonNode> callers = assumeRoleHistory(OTHER_ACCOUNT, suffix, roleArn, closedRoleArn);
        assertThat(callers.toString(), callers, hasSize(2));
        JsonNode callerRecord = callers.stream().filter(r -> !r.has("errorCode")).findFirst().orElseThrow();
        JsonNode refused = callers.stream().filter(r -> r.has("errorCode")).findFirst().orElseThrow();
        assertThat(refused.has("sharedEventID"), equalTo(false));
        assertThat(callerRecord.path("recipientAccountId").asString(), equalTo(OTHER_ACCOUNT));
        assertThat(callerRecord.path("userIdentity").path("type").asString(), equalTo("IAMUser"));
        assertThat(callerRecord.path("requestID").asString(), equalTo(requestId));
        assertThat(callerRecord.path("sharedEventID").asString(), matchesPattern(UUID_PATTERN));

        List<JsonNode> roles = assumeRoleHistory(ACCOUNT, suffix, roleArn, closedRoleArn);
        assertThat(roles.toString(), roles, hasSize(1));
        JsonNode roleRecord = roles.getFirst();
        JsonNode identity = roleRecord.path("userIdentity");
        assertThat(identity.propertyNames().stream().sorted().toList(),
                equalTo(List.of("accountId", "principalId", "type")));
        assertThat(identity.path("type").asString(), equalTo("AWSAccount"));
        assertThat(identity.path("principalId").asString(),
                equalTo(callerRecord.path("userIdentity").path("principalId").asString()));
        assertThat(identity.path("accountId").asString(), equalTo(OTHER_ACCOUNT));
        assertThat(roleRecord.path("recipientAccountId").asString(), equalTo(ACCOUNT));
        assertThat(roleRecord.path("requestID").asString(), equalTo(requestId));
        assertThat(roleRecord.path("sharedEventID").asString(), equalTo(callerRecord.path("sharedEventID").asString()));
        assertThat(roleRecord.path("eventID").asString(), not(equalTo(callerRecord.path("eventID").asString())));
        for (String field : List.of("eventSource", "awsRegion", "sourceIPAddress", "userAgent", "readOnly",
                "requestParameters", "responseElements", "additionalEventData", "resources")) {
            assertThat(field, roleRecord.path(field), equalTo(callerRecord.path(field)));
        }
    }

    /**
     * An unsigned web identity call is recorded in the account of the role it assumes, which the IAM User Guide's
     * table gives as the only account that logs it ("n/a" for the caller's) and its example records as the
     * {@code recipientAccountId}.
     */
    @Test
    void aWebIdentityCallIsRecordedInTheAccountOfTheRole() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String logs = "ct-sts-logs-" + suffix;
        startTrail("ct-sts-" + suffix, logs, true);
        String issuer = oidc.newIssuerUrl("us-east-1");
        String roleArn = assumeWithWebIdentity(suffix, issuer);

        JsonNode record = webIdentityRecord(stsRecords(logs), roleArn);
        assertThat(record.path("recipientAccountId").asString(), equalTo(ACCOUNT));
        assertThat(record.path("userIdentity").path("type").asString(), equalTo("WebIdentityUser"));
    }

    /**
     * A web identity caller whose issuer is not an IAM OIDC identity provider of the role's account is named by the
     * issuer: the userIdentity reference gives {@code identityProvider} as the provider's ARN "if the role trusts an
     * IAM OIDC identity provider", and "Otherwise, this is the issuer name of the web identity federation provider".
     */
    @Test
    void aWebIdentityCallerFromAnIssuerIamDoesNotHoldIsNamedByTheIssuer() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String logs = "ct-sts-logs-" + suffix;
        startTrail("ct-sts-" + suffix, logs, true);
        String issuer = oidc.newIssuerUrl("us-east-1");
        String roleArn = assumeWithWebIdentity(suffix, issuer);

        JsonNode identity = webIdentityRecord(stsRecords(logs), roleArn).path("userIdentity");
        String issuerName = issuer.substring("https://".length());
        assertThat(identity.path("identityProvider").asString(), equalTo(issuerName));
        assertThat(identity.path("principalId").asString(),
                equalTo(issuerName + ":sts.amazonaws.com:system:serviceaccount:default:app"));
        assertThat(identity.path("userName").asString(), equalTo("system:serviceaccount:default:app"));
    }

    /** Assumes a role of {@link #ACCOUNT} with a token {@code issuer} signs, unsigned, and returns the role's ARN. */
    private String assumeWithWebIdentity(String suffix, String issuer) {
        String issuerName = issuer.substring("https://".length());
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\""
                + "arn:aws:iam::" + ACCOUNT + ":oidc-provider/" + issuerName
                + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":{\"StringEquals\":{\""
                + issuerName + ":sub\":\"system:serviceaccount:default:app\"}}}}";
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "ct-sts-web-" + suffix,
                trust, allowAll());
        String token = oidc.mintServiceAccountToken("ct-sts-web-" + suffix, issuer, "default", "app",
                "sts.amazonaws.com", 3600);
        given().port(baseUri.getPort())
                .formParam("Action", "AssumeRoleWithWebIdentity").formParam("Version", "2011-06-15")
                .formParam("RoleArn", roleArn).formParam("RoleSessionName", "web-" + suffix)
                .formParam("WebIdentityToken", token)
                .when().post("/").then().statusCode(200);
        return roleArn;
    }

    private static JsonNode webIdentityRecord(List<JsonNode> records, String roleArn) {
        List<JsonNode> found = records.stream()
                .filter(record -> "AssumeRoleWithWebIdentity".equals(record.path("eventName").asString()))
                .filter(record -> roleArn.equals(record.path("requestParameters").path("roleArn").asString()))
                .toList();
        assertThat("AssumeRoleWithWebIdentity of " + roleArn + " in " + records, found, hasSize(1));
        return found.getFirst();
    }

    /**
     * A call to the global endpoint is a global service event, recorded in {@code us-east-1} and only by a trail
     * including global service events; a call to a Regional endpoint is recorded in its Region by every trail there.
     */
    @Test
    void onlyACallToTheGlobalEndpointIsAGlobalServiceEvent() throws IOException {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String included = "ct-sts-global-" + suffix;
        startTrail(included, included, true);
        String excluded = "ct-sts-regional-" + suffix;
        startTrail(excluded, excluded, false);
        String user = "ct-sts-endpoint-" + suffix;
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "who", allowAll());

        sts(caller.accessKeyId(), "GetCallerIdentity", request -> request.header("Host", "sts.amazonaws.com"))
                .statusCode(200);
        sts(caller.accessKeyId(), "GetAccessKeyInfo", "AccessKeyId", caller.accessKeyId()).statusCode(200);

        JsonNode global = only(stsRecords(included), "GetCallerIdentity", caller.accessKeyId());
        assertThat(global.path("awsRegion").asString(), equalTo("us-east-1"));
        assertThat(global.path("additionalEventData").path("RequestDetails").path("endpointType").asString(),
                equalTo("global"));
        only(stsRecords(included), "GetAccessKeyInfo", caller.accessKeyId());
        assertThat(byCaller(stsRecords(excluded), "GetCallerIdentity", caller.accessKeyId()), hasSize(0));
        only(stsRecords(excluded), "GetAccessKeyInfo", caller.accessKeyId());
    }

    private static String trusting(String principalArn) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + principalArn + "\"},\"Action\":[\"sts:AssumeRole\",\"sts:TagSession\"]}]}";
    }

    private static String allowAll() {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + EnforcementFixtures.statement("Allow", "*", "*") + "]}";
    }

    private void startTrail(String trail, String bucket, boolean includeGlobalServiceEvents) {
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "s3"))
                .when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth(ACCOUNT, "s3"), bucket));
        cloudTrail("CreateTrail", "{\"Name\":\"" + trail + "\",\"S3BucketName\":\"" + bucket
                + "\",\"IncludeGlobalServiceEvents\":" + includeGlobalServiceEvents + "}");
        cleanup.register(() -> cloudTrail("DeleteTrail", "{\"Name\":\"" + trail + "\"}"));
        cloudTrail("StartLogging", "{\"Name\":\"" + trail + "\"}");
    }

    private void cloudTrail(String action, String body) {
        invokeCloudTrail(auth(ACCOUNT, "cloudtrail"), action, body).then().statusCode(200);
    }

    private ValidatableResponse sts(String accessKeyId, String action, String... params) {
        return sts(accessKeyId, action, UnaryOperator.identity(), params);
    }

    private ValidatableResponse sts(String accessKeyId, String action, UnaryOperator<RequestSpecification> extra,
                                    String... params) {
        return extra.apply(QueryRequests.request(accessKeyId, "sts", action, params)
                .formParam("Version", "2011-06-15")).when().post("/").then();
    }

    /** The STS records the writer delivers to {@code bucket}. */
    private List<JsonNode> stsRecords(String bucket) throws IOException {
        writer.flushNow();
        return CloudTrailLogFiles.records(bucket, auth(ACCOUNT, "s3")).stream()
                .filter(record -> "sts.amazonaws.com".equals(record.path("eventSource").asString()))
                .toList();
    }

    /** {@code account}'s event history records of this test's role assumptions, of either role. */
    private static List<JsonNode> assumeRoleHistory(String account, String suffix, String... roleArns) {
        List<String> events = invokeCloudTrail(auth(account, "cloudtrail"), "LookupEvents",
                "{\"LookupAttributes\":[{\"AttributeKey\":\"EventName\",\"AttributeValue\":\"AssumeRole\"}]}")
                .then().statusCode(200).extract().jsonPath().getList("Events.CloudTrailEvent", String.class);
        return events.stream().map(MAPPER::readTree)
                .filter(record -> record.path("userIdentity").toString().contains(suffix)
                        || record.path("errorMessage").asString().contains(suffix)
                        || List.of(roleArns).contains(record.path("requestParameters").path("roleArn").asString()))
                .toList();
    }

    private static List<JsonNode> byCaller(List<JsonNode> records, String eventName, String accessKeyId) {
        return records.stream()
                .filter(record -> eventName.equals(record.path("eventName").asString()))
                .filter(record -> accessKeyId.equals(record.path("userIdentity").path("accessKeyId").asString()))
                .toList();
    }

    private static JsonNode only(List<JsonNode> records, String eventName, String accessKeyId) {
        List<JsonNode> found = byCaller(records, eventName, accessKeyId);
        assertThat(eventName + " by " + accessKeyId + " in " + records, found, hasSize(1));
        return found.getFirst();
    }
}
