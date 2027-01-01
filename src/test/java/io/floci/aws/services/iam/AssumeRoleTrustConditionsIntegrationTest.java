package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * With {@code iam.enforcement-enabled=true}, STS AssumeRole evaluates the {@code Condition} block of
 * the role's trust policy against the request, and matches the principal of the account that owns
 * the caller's credentials, as AWS does.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AssumeRoleTrustConditionsIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final String ROLE_ACCOUNT = "222222222222";
    private static final String TRUSTED_ACCOUNT = "111111111111";
    private static final String OTHER_ACCOUNT = "333333333333";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final String ALLOW_ASSUME_ROLE = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"sts:AssumeRole\",\"Resource\":\"*\"}]}";

    @Test
    void externalIdConditionNeedsTheMatchingExternalId() {
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole",
                  "Condition":{"StringEquals":{"sts:ExternalId":"expected-id"}}}]}""".formatted(TRUSTED_ACCOUNT));

        assertTrustDenied(assumeRole(TRUSTED_ACCOUNT, role, "sx", null), role);
        assertTrustDenied(assumeRole(TRUSTED_ACCOUNT, role, "sx", "other-id"), role);
        assumeRole(TRUSTED_ACCOUNT, role, "sx", "expected-id").then().statusCode(200);
    }

    @Test
    void denyUnlessExternalIdRefusesACallWithoutOne() {
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%1$s:root"},"Action":"sts:AssumeRole"},
                  {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%1$s:root"},"Action":"sts:AssumeRole",
                   "Condition":{"StringNotEquals":{"sts:ExternalId":"expected-id"}}}]}""".formatted(TRUSTED_ACCOUNT));

        assertTrustDenied(assumeRole(TRUSTED_ACCOUNT, role, "sx", null), role);
        assertTrustDenied(assumeRole(TRUSTED_ACCOUNT, role, "sx", "other-id"), role);
        assumeRole(TRUSTED_ACCOUNT, role, "sx", "expected-id").then().statusCode(200);
    }

    @Test
    void conditionalDenyAppliesOnlyWhenItsConditionMatches() {
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%1$s:root"},"Action":"sts:AssumeRole"},
                  {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%1$s:root"},"Action":"sts:AssumeRole",
                   "Condition":{"StringEquals":{"sts:RoleSessionName":"blocked"}}}]}""".formatted(TRUSTED_ACCOUNT));

        assumeRole(TRUSTED_ACCOUNT, role, "allowed-session", null).then().statusCode(200);
        assertTrustDenied(assumeRole(TRUSTED_ACCOUNT, role, "blocked", null), role);
    }

    @Test
    void presignedCallerIsTheCredentialsOwnerNotTheDefaultAccount() {
        String trustsDefault = createRole(trustAccountRoot(DEFAULT_ACCOUNT));
        String trustsOwnAccount = createRole(trustAccountRoot(OTHER_ACCOUNT));

        assertTrustDenied(presignedAssumeRole(OTHER_ACCOUNT, trustsDefault), trustsDefault);
        presignedAssumeRole(OTHER_ACCOUNT, trustsOwnAccount).then().statusCode(200);
    }

    @Test
    void userKeyCallerIsTheUsersAccountNotTheDefaultAccount() {
        String accessKeyId = createCallerUser("trust-user-" + UUID.randomUUID().toString().substring(0, 8));
        String trustsDefault = createRole(trustAccountRoot(DEFAULT_ACCOUNT));
        String trustsOwnAccount = createRole(trustAccountRoot(OTHER_ACCOUNT));

        assertTrustDeniedToAnIamCaller(assumeRole(accessKeyId, trustsDefault, "sx", null));
        assumeRole(accessKeyId, trustsOwnAccount, "sx", null).then().statusCode(200);
    }

    @Test
    void aTrustConditionOnTheUserNameMatchesTheCallingUser() {
        String user = "trust-name-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = createCallerUser(user);
        String ownerRoot = "arn:aws:iam::" + OTHER_ACCOUNT + ":root";
        String namesTheCaller = createRole(trustWithCondition(ownerRoot,
                "{\"StringEquals\":{\"aws:username\":\"" + user + "\"}}"));
        String namesSomeoneElse = createRole(trustWithCondition(ownerRoot,
                "{\"StringEquals\":{\"aws:username\":\"someone-else\"}}"));

        assumeRole(accessKeyId, namesTheCaller, "sx", null).then().statusCode(200);
        assertTrustDeniedToAnIamCaller(assumeRole(accessKeyId, namesSomeoneElse, "sx", null));
    }

    @Test
    void aTrustConditionTellsAUserApartFromARoleSession() {
        String accessKeyId = createCallerUser("trust-type-" + UUID.randomUUID().toString().substring(0, 8));
        String callerRole = "trust-type-role-" + UUID.randomUUID().toString().substring(0, 8);
        createCallerRole(callerRole, "/");
        Session session = assumeCallerRole(callerRole, "/");
        String onlyUsers = createRole(trustWithCondition("*",
                "{\"StringEquals\":{\"aws:PrincipalType\":\"User\"}}"));
        String onlySessions = createRole(trustWithCondition("*",
                "{\"StringEquals\":{\"aws:PrincipalType\":\"AssumedRole\"}}"));

        assumeRole(accessKeyId, onlyUsers, "sx", null).then().statusCode(200);
        assertTrustDeniedToAnIamCaller(assumeRoleWithSession(session, onlyUsers));
        assumeRoleWithSession(session, onlySessions).then().statusCode(200);
        assertTrustDeniedToAnIamCaller(assumeRole(accessKeyId, onlySessions, "sx", null));
    }

    @Test
    void theAccountRootStandInIsTheAccountItSignsFor() {
        String accessKeyId = createCallerUser("trust-root-" + UUID.randomUUID().toString().substring(0, 8));
        String onlyTheRoot = createRole(trustWithCondition("*",
                "{\"StringEquals\":{\"aws:PrincipalType\":\"Account\",\"aws:userid\":\"" + TRUSTED_ACCOUNT + "\"}}"));

        assumeRole(TRUSTED_ACCOUNT, onlyTheRoot, "sx", null).then().statusCode(200);
        assertTrustDeniedToAnIamCaller(assumeRole(accessKeyId, onlyTheRoot, "sx", null));
    }

    @Test
    void aTrustConditionReadsTheCallersUserId() {
        String accessKeyId = createCallerUser("trust-id-" + UUID.randomUUID().toString().substring(0, 8));
        String callerRole = "trust-id-role-" + UUID.randomUUID().toString().substring(0, 8);
        createCallerRole(callerRole, "/");
        Session session = assumeCallerRole(callerRole, "/");
        // A user's aws:userid is its own unique id; a session's is role-id:session-name, and the
        // session below was issued under the name sx.
        String userIds = createRole(trustWithCondition("*", "{\"StringLike\":{\"aws:userid\":\"AIDA*\"}}"));
        String sessionIds = createRole(trustWithCondition("*", "{\"StringLike\":{\"aws:userid\":\"AROA*:sx\"}}"));

        assumeRole(accessKeyId, userIds, "sx", null).then().statusCode(200);
        assertTrustDeniedToAnIamCaller(assumeRoleWithSession(session, userIds));
        assumeRoleWithSession(session, sessionIds).then().statusCode(200);
        assertTrustDeniedToAnIamCaller(assumeRole(accessKeyId, sessionIds, "sx", null));
    }

    @Test
    void roleSessionIsMatchedAsItsRoleWithItsPath() {
        String callerRole = "trust-path-" + UUID.randomUUID().toString().substring(0, 8);
        createCallerRole(callerRole, "/team/");
        Session session = assumeCallerRole(callerRole, "/team/");
        String roleArn = "arn:aws:iam::" + TRUSTED_ACCOUNT + ":role/team/" + callerRole;
        String pathlessArn = "arn:aws:iam::" + TRUSTED_ACCOUNT + ":role/" + callerRole;
        String condition = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole",
                  "Condition":{"ArnEquals":{"aws:PrincipalArn":"%s"}}}]}""";
        String namesRole = createRole(trustPrincipal(roleArn));
        // The role's ARN carries its path (the IAM User Guide's "role/role-name-with-path"), so IAM holds nothing
        // under the pathless one and refuses a trust policy naming it.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateRole")
            .formParam("RoleName", "trust-pathless-" + UUID.randomUUID().toString().substring(0, 8))
            .formParam("AssumeRolePolicyDocument", trustPrincipal(pathlessArn))
            .header("Authorization", auth(ROLE_ACCOUNT, "iam"))
        .when().post("/")
        .then().statusCode(400)
            .body("ErrorResponse.Error.Code", equalTo("MalformedPolicyDocument"))
            .body("ErrorResponse.Error.Message",
                    equalTo("Invalid principal in policy: \"AWS\":\"" + pathlessArn + "\""));
        String conditionOnRole = createRole(condition.formatted(TRUSTED_ACCOUNT, roleArn));
        String conditionOnPathlessRole = createRole(condition.formatted(TRUSTED_ACCOUNT, pathlessArn));

        assumeRoleWithSession(session, namesRole).then().statusCode(200);
        assumeRoleWithSession(session, conditionOnRole).then().statusCode(200);
        assertTrustDeniedToAnIamCaller(assumeRoleWithSession(session, conditionOnPathlessRole));
    }

    @Test
    void sessionStillNamesItsRoleAfterASameNamedRoleReplacesIt() {
        String callerRole = "trust-swap-" + UUID.randomUUID().toString().substring(0, 8);
        createCallerRole(callerRole, "/team/");
        Session oldSession = assumeCallerRole(callerRole, "/team/");
        given().formParam("Action", "DeleteRolePolicy").formParam("RoleName", callerRole).formParam("PolicyName", "p")
                .header("Authorization", auth(TRUSTED_ACCOUNT, "iam")).when().post("/").then().statusCode(200);
        given().formParam("Action", "DeleteRole").formParam("RoleName", callerRole)
                .header("Authorization", auth(TRUSTED_ACCOUNT, "iam")).when().post("/").then().statusCode(200);
        createCallerRole(callerRole, "/other/");
        String namesReplacement = createRole(
                trustPrincipal("arn:aws:iam::" + TRUSTED_ACCOUNT + ":role/other/" + callerRole));

        assertTrustDeniedToAnIamCaller(assumeRoleWithSession(oldSession, namesReplacement));
        assumeRoleWithSession(assumeCallerRole(callerRole, "/other/"), namesReplacement).then().statusCode(200);
    }

    /**
     * A trust policy reads the tags the request passes as {@code aws:RequestTag/<key>} and {@code aws:TagKeys}, as the
     * session tags page has it: with {@code aws:RequestTag} "you can allow the principal to pass the specified
     * session tags, but only with the specified values", and with {@code aws:TagKeys} "pass only session tags with
     * the specified tag keys". A request passing none carries neither, so a statement requiring a tag does not allow
     * it. The tags are read as an SDK sends them, under {@code Tags.member.N} from 1, so one under the bare
     * {@code Tags.N} form, or past a gap in the numbering, leaves the request checked with no tags as well, and the
     * statement requiring the tag does not allow it.
     */
    @Test
    void aTrustConditionReadsTheTagsTheRequestPasses() {
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":["sts:AssumeRole","sts:TagSession"],
                  "Condition":{"StringEquals":{"aws:RequestTag/Project":"blue"},
                    "ForAllValues:StringEquals":{"aws:TagKeys":["Project"]}}}]}""".formatted(TRUSTED_ACCOUNT));

        assumeRoleWithTags(TRUSTED_ACCOUNT, role, tag(1, "Project", "blue")).then().statusCode(200);
        assertTrustDenied(assumeRoleWithTags(TRUSTED_ACCOUNT, role, "&Tags.1.Key=Project&Tags.1.Value=blue"), role);
        assertTrustDenied(assumeRoleWithTags(TRUSTED_ACCOUNT, role, tag(2, "Project", "blue")), role);
        assertTrustDenied(assumeRoleWithTags(TRUSTED_ACCOUNT, role, ""), role);
        assertTrustDenied(assumeRoleWithTags(TRUSTED_ACCOUNT, role, tag(1, "Project", "red")), role);
        assertTrustDenied(assumeRoleWithTags(TRUSTED_ACCOUNT, role, tag(1, "Project", "blue") + tag(2, "Team", "a")),
                role);
    }

    /**
     * The trust policy is checked once for each set of tags the request carries as a reading of its list gives it,
     * as the caller's own policies are, past a gap in the numbering, so a Deny on a tag holds whatever gaps the list
     * is sent with.
     */
    @Test
    void aDenyOnASessionTagReadsEveryTagTheSessionTakes() {
        String deniesRed = """
                {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:TagSession",
                  "Condition":{"StringEquals":{"aws:RequestTag/Project":"red"}}}""";
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":["arn:aws:iam::%1$s:root","arn:aws:iam::%2$s:root"]},
                  "Action":["sts:AssumeRole","sts:TagSession"]},%3$s]}""".formatted(TRUSTED_ACCOUNT, OTHER_ACCOUNT,
                deniesRed.formatted(TRUSTED_ACCOUNT)));
        String gap = tag(1, "Team", "a") + tag(3, "Project", "red");

        assumeRoleWithTags(TRUSTED_ACCOUNT, role, tag(1, "Project", "blue")).then().statusCode(200);
        assertTaggingDenied(assumeRoleWithTags(TRUSTED_ACCOUNT, role, gap), role);

        // The caller's own Deny, which the enforcement filter reads before the trust policy.
        String user = "trust-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = createCallerUser(user);
        given().formParam("Action", "PutUserPolicy").formParam("UserName", user).formParam("PolicyName", "tags")
                .formParam("PolicyDocument", """
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"sts:TagSession","Resource":"*"},
                          {"Effect":"Deny","Action":"sts:TagSession","Resource":"*",
                           "Condition":{"StringEquals":{"aws:RequestTag/Project":"red"}}}]}""")
                .header("Authorization", auth(OTHER_ACCOUNT, "iam")).when().post("/").then().statusCode(200);
        assumeRoleWithTags(accessKeyId, role, tag(1, "Project", "blue")).then().statusCode(200);
        assumeRoleWithTags(accessKeyId, role, gap).then().statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"))
                .body(containsString("is not authorized to perform: sts:TagSession"));
    }

    /**
     * The trust policy reads the transitive tag keys the request names as {@code sts:TransitiveTagKeys}, "the
     * transitive session tag keys in the request", from the generated request condition key table: each member of
     * the list, as STS reads it, in the bare {@code TransitiveTagKeys.N} form too, and none for a request naming none,
     * which a {@code Null} condition tells apart, as the session tags page's policy example does.
     */
    @Test
    void aTrustConditionReadsTheTransitiveTagKeysTheRequestNames() {
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":["sts:AssumeRole","sts:TagSession"],
                  "Condition":{"ForAllValues:StringEquals":{"sts:TransitiveTagKeys":["Project","Team"]},
                    "Null":{"sts:TransitiveTagKeys":"false"}}}]}""".formatted(TRUSTED_ACCOUNT));
        String tags = tag(1, "Project", "blue") + tag(2, "Team", "a") + tag(3, "Cost", "c");

        assumeRoleWithTags(TRUSTED_ACCOUNT, role, tags + "&TransitiveTagKeys.member.1=Project").then().statusCode(200);
        assumeRoleWithTags(TRUSTED_ACCOUNT, role, tags + "&TransitiveTagKeys.member.1=Project"
                + "&TransitiveTagKeys.member.2=Team").then().statusCode(200);
        assumeRoleWithTags(TRUSTED_ACCOUNT, role, tags + "&TransitiveTagKeys.1=Team").then().statusCode(200);
        assertTrustDenied(assumeRoleWithTags(TRUSTED_ACCOUNT, role, tags), role);
        assertTrustDenied(assumeRoleWithTags(TRUSTED_ACCOUNT, role, tags + "&TransitiveTagKeys.member.1=Project"
                + "&TransitiveTagKeys.member.3=Cost"), role);
    }

    /**
     * A user of the trusted account is held to the same trust condition: its {@code sts:TagSession} is checked on the
     * trust policy with the transitive tag keys the request names, as the Service Reference gives that action the key
     * an AssumeRole carries, so the tags pass with the keys the trust policy allows and not without.
     */
    @Test
    void aTrustConditionOnTheTransitiveTagKeysHoldsForAUserOfTheTrustedAccount() {
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":["sts:AssumeRole","sts:TagSession"],
                  "Condition":{"ForAllValues:StringEquals":{"sts:TransitiveTagKeys":["Project","Team"]},
                    "Null":{"sts:TransitiveTagKeys":"false"}}}]}""".formatted(OTHER_ACCOUNT));
        String user = "trust-transitive-user-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = createCallerUser(user);
        given().formParam("Action", "PutUserPolicy").formParam("UserName", user).formParam("PolicyName", "tags")
                .formParam("PolicyDocument", """
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"sts:TagSession","Resource":"*"}]}""")
                .header("Authorization", auth(OTHER_ACCOUNT, "iam")).when().post("/").then().statusCode(200);
        String tags = tag(1, "Project", "blue") + tag(2, "Team", "a");

        assumeRoleWithTags(accessKeyId, role, tags + "&TransitiveTagKeys.member.1=Project").then().statusCode(200);
        assumeRoleWithTags(accessKeyId, role, tags + "&TransitiveTagKeys.member.1=Project"
                + "&TransitiveTagKeys.member.2=Team").then().statusCode(200);
        assertTrustDenied(assumeRoleWithTags(accessKeyId, role, tags), role);
    }

    /**
     * The caller's own policies read {@code sts:TransitiveTagKeys} too, as the Service Reference lists it on
     * {@code sts:AssumeRole}: a Deny on a request naming any is refused, one naming none is not.
     */
    @Test
    void theCallersOwnPolicyReadsTheTransitiveTagKeysTheRequestNames() {
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":["sts:AssumeRole","sts:TagSession"]}]}"""
                .formatted(OTHER_ACCOUNT));
        String user = "trust-transitive-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = createCallerUser(user);
        given().formParam("Action", "PutUserPolicy").formParam("UserName", user).formParam("PolicyName", "transitive")
                .formParam("PolicyDocument", """
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Action":"sts:TagSession","Resource":"*"},
                          {"Effect":"Deny","Action":"sts:AssumeRole","Resource":"*",
                           "Condition":{"Null":{"sts:TransitiveTagKeys":"false"}}}]}""")
                .header("Authorization", auth(OTHER_ACCOUNT, "iam")).when().post("/").then().statusCode(200);
        String tags = tag(1, "Project", "blue");

        assumeRoleWithTags(accessKeyId, role, tags).then().statusCode(200);
        assumeRoleWithTags(accessKeyId, role, tags + "&TransitiveTagKeys.member.1=Project").then().statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"))
                .body(containsString("is not authorized to perform: sts:AssumeRole"));
    }

    /**
     * An AssumeRole naming a session tag key twice, in the same case or not, in order or not, is refused as AWS
     * refuses it, with {@code InvalidParameterValue}: "Duplicate tag keys found. Please note that Tag keys are case
     * insensitive."
     */
    @Test
    void aSessionTagKeyNamedTwiceIsRefused() {
        String role = createRole("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":["sts:AssumeRole","sts:TagSession"]}]}"""
                .formatted(TRUSTED_ACCOUNT));

        assumeRoleWithTags(TRUSTED_ACCOUNT, role, tag(1, "team", "a")).then().statusCode(200);
        for (String tags : new String[] {tag(1, "team", "a") + tag(2, "team", "b"),
                tag(2, "Project", "red") + tag(1, "Project", "blue"), tag(1, "Team", "a") + tag(2, "team", "a")}) {
            assumeRoleWithTags(TRUSTED_ACCOUNT, role, tags).then().statusCode(400)
                    .body(containsString("<Code>InvalidParameterValue</Code>"))
                    .body(containsString("<Message>Duplicate tag keys found. Please note that Tag keys are case "
                            + "insensitive.</Message>"));
        }
    }

    /**
     * A role in another account needs its trust policy to allow an IAM user or a role session
     * beside the caller's identity policy, so IAM enforcement refuses such a caller the trust
     * policy does not allow before STS does, with its own AccessDenied message.
     */
    private static void assertTrustDeniedToAnIamCaller(Response response) {
        response.then().statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"))
                .body(containsString("is not authorized to perform: sts:AssumeRole"));
    }

    private static void assertTrustDenied(Response response, String role) {
        response.then().statusCode(403)
                .body(containsString("is not authorized to perform: sts:AssumeRole on resource: arn:aws:iam::"
                        + ROLE_ACCOUNT + ":role/" + role));
    }

    private static void assertTaggingDenied(Response response, String role) {
        response.then().statusCode(403)
                .body(containsString("is not authorized to perform: sts:TagSession on resource: arn:aws:iam::"
                        + ROLE_ACCOUNT + ":role/" + role));
    }

    /** An AssumeRole sent as {@code tags} spells its list, in that order, gaps and all. */
    private static Response assumeRoleWithTags(String accessKeyId, String role, String tags) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .body("Action=AssumeRole&Version=2011-06-15&RoleArn=arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + role
                    + "&RoleSessionName=sx" + tags)
            .header("Authorization", auth(accessKeyId, "sts"))
        .when().post("/");
    }

    private static String tag(int index, String key, String value) {
        return "&Tags.member." + index + ".Key=" + key + "&Tags.member." + index + ".Value=" + value;
    }

    private static Response assumeRole(String accessKeyId, String role, String sessionName,
                                       String externalId) {
        RequestSpecification spec = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("Version", "2011-06-15")
            .formParam("RoleArn", "arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + role)
            .formParam("RoleSessionName", sessionName)
            .header("Authorization", auth(accessKeyId, "sts"));
        if (externalId != null) {
            spec.formParam("ExternalId", externalId);
        }
        return spec.when().post("/");
    }

    /** A user in {@link #OTHER_ACCOUNT} carrying the sts:AssumeRole its own policies have to allow. */
    private String createCallerUser(String user) {
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(OTHER_ACCOUNT, "iam"), user).accessKeyId();
        given().formParam("Action", "PutUserPolicy").formParam("UserName", user).formParam("PolicyName", "p")
                .formParam("PolicyDocument", ALLOW_ASSUME_ROLE)
                .header("Authorization", auth(OTHER_ACCOUNT, "iam")).when().post("/").then().statusCode(200);
        return accessKeyId;
    }

    /** A role in the trusted account that its own account may assume, allowed to call AssumeRole. */
    private void createCallerRole(String name, String path) {
        EnforcementFixtures.createRole(cleanup, baseUri.getPort(), TRUSTED_ACCOUNT, path, name, ALLOW_ASSUME_ROLE);
    }

    private Session assumeCallerRole(String name, String path) {
        return EnforcementFixtures.assumeRole(baseUri.getPort(), TRUSTED_ACCOUNT,
                "arn:aws:iam::" + TRUSTED_ACCOUNT + ":role" + path + name);
    }

    private static Response assumeRoleWithSession(Session session, String role) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("Version", "2011-06-15")
            .formParam("RoleArn", "arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + role)
            .formParam("RoleSessionName", "sx")
            .header("Authorization", auth(session.accessKeyId(), "sts"))
            .header("X-Amz-Security-Token", session.sessionToken())
        .when().post("/");
    }

    private static Response presignedAssumeRole(String accessKeyId, String role) {
        String amzDate = AMZ_DATE_FMT.format(Instant.now());
        return given()
            .queryParam("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .queryParam("X-Amz-Credential", accessKeyId + "/" + amzDate.substring(0, 8) + "/us-east-1/sts/aws4_request")
            .queryParam("X-Amz-Date", amzDate)
            .queryParam("X-Amz-Expires", "3600")
            .queryParam("X-Amz-SignedHeaders", "host")
            .queryParam("X-Amz-Signature", "abc")
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "AssumeRole")
            .formParam("Version", "2011-06-15")
            .formParam("RoleArn", "arn:aws:iam::" + ROLE_ACCOUNT + ":role/" + role)
            .formParam("RoleSessionName", "sx")
        .when().post("/");
    }

    private static String trustPrincipal(String principalArn) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(principalArn);
    }

    private static String trustWithCondition(String principal, String condition) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"%s"},"Action":"sts:AssumeRole",
                  "Condition":%s}]}""".formatted(principal, condition);
    }

    private static String trustAccountRoot(String account) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole"}]}""".formatted(account);
    }

    private String createRole(String trustPolicy) {
        String role = "trust-cond-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> EnforcementFixtures.removeRole(baseUri.getPort(),
                auth(ROLE_ACCOUNT, "iam"), role));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateRole")
            .formParam("RoleName", role)
            .formParam("AssumeRolePolicyDocument", trustPolicy)
            .header("Authorization", auth(ROLE_ACCOUNT, "iam"))
        .when().post("/")
        .then().statusCode(200);
        return role;
    }

}
