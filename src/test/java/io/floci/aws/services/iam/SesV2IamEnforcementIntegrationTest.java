package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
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
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * With {@code iam.enforcement-enabled=true}, SES v2 calls are authorized against their {@code ses:}
 * action like any other request, instead of resolving to no action and passing unchecked, by the
 * routes of the vendored SES v2 model, and on the resources the generated table reads from them.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SesV2IamEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final String ACCOUNT = "111111111111";

    @Test
    void callerWithoutSesPermissionsIsRefusedEveryV2Operation() {
        String configurationSet = createConfigurationSet();
        String accessKeyId = userWithPolicy(null);

        assertAccessDenied(getAccount(accessKeyId));
        assertAccessDenied(createEventDestination(accessKeyId, configurationSet));
    }

    @Test
    void anAllowedActionGrantsThatOperationOnly() {
        String configurationSet = createConfigurationSet();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:GetAccount","Resource":"*"}]}""");

        getAccount(accessKeyId).then().statusCode(200);
        assertAccessDenied(createEventDestination(accessKeyId, configurationSet));
    }

    @Test
    void theEventDestinationActionAllowsCreatingOne() {
        String configurationSet = createConfigurationSet();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"ses:CreateConfigurationSetEventDestination","Resource":"*"}]}""");

        createEventDestination(accessKeyId, configurationSet).then().statusCode(200);
        assertAccessDenied(getAccount(accessKeyId));
    }

    @Test
    void aDeniedAccountDeliveryWriteLeavesTheModeUnchanged() {
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"ses:PutAccountDeliveryAttributes","Resource":"*"}]}""");

        assertAccessDenied(given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("{\"SharedPoolDeliveryMode\":\"REGIONAL\"}")
        .when().post("/v2/email/account/delivery"));
        getAccount(accessKeyId).then().statusCode(200)
                .body("DeliveryAttributes.SharedPoolDeliveryMode", equalTo("GLOBAL"));
    }

    @Test
    void aTargetHeaderDoesNotChangeTheActionARestCallIsCheckedAs() {
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"ses:SendEmail","Resource":"*"}]}""");

        assertAccessDenied(given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .header("X-Amz-Target", "SES.GetAccount")
            .body("""
                {"FromEmailAddress":"sender@example.com","Destination":{"ToAddresses":["to@example.com"]},
                  "Content":{"Simple":{"Subject":{"Data":"s"},"Body":{"Text":{"Data":"b"}}}}}""")
        .when().post("/v2/email/outbound-emails"));
    }

    @Test
    void anEncodedSlashInAPathParameterIsStillAuthorized() {
        String accessKeyId = userWithPolicy(null);

        assertAccessDenied(given()
            .urlEncodingEnabled(false)
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().get("/v2/email/suppression/addresses/a%2Fb@example.com"));
        assertAccessDenied(given()
            .urlEncodingEnabled(false)
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().delete("/v2/email/suppression/addresses/a%2Fb@example.com"));
    }

    /**
     * A v2 request is checked on the resource the generated table of request resources reads from it, as AWS checks
     * it: a grant on one configuration set reaches that set and no other.
     */
    @Test
    void aConfigurationSetGrantReachesThatSetAlone() {
        String allowed = createConfigurationSet();
        String other = createConfigurationSet();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:GetConfigurationSet",
                  "Resource":"arn:aws:ses:us-east-1:%s:configuration-set/%s"}]}""".formatted(ACCOUNT, allowed));

        given().header("Authorization", auth(accessKeyId, "ses"))
            .when().get("/v2/email/configuration-sets/" + allowed).then().statusCode(200);
        assertAccessDenied(given().header("Authorization", auth(accessKeyId, "ses"))
            .when().get("/v2/email/configuration-sets/" + other));
    }

    /** So is a v1 Query request, by the members its {@code Action}'s request names. */
    @Test
    void aV1RequestIsCheckedOnTheConfigurationSetItNames() {
        String allowed = createConfigurationSet();
        String other = createConfigurationSet();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:DeleteConfigurationSet",
                  "Resource":"arn:aws:ses:us-east-1:%s:configuration-set/%s"}]}""".formatted(ACCOUNT, allowed));

        deleteConfigurationSetV1(accessKeyId, other).then().statusCode(403);
        deleteConfigurationSetV1(accessKeyId, allowed).then().statusCode(200);
    }

    /**
     * A v2 send is read for v2's members alone: a {@code SourceArn}, which only SES v1's request has, names nothing in
     * it, so a grant on one identity does not reach a send from another by adding one.
     */
    @Test
    void aV2SendIsNotReadForV1sSourceArn() {
        String granted = identity();
        String other = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail",
                  "Resource":"arn:aws:ses:us-east-1:%s:identity/%s"}]}""".formatted(ACCOUNT, granted));

        assertAccessDenied(given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("""
                {"FromEmailAddress":"%s","Destination":{"ToAddresses":["to@example.com"]},
                  "Content":{"Simple":{"Subject":{"Data":"s"},"Body":{"Text":{"Data":"b"}}}},
                  "SourceArn":"arn:aws:ses:us-east-1:%s:identity/%s"}""".formatted(other, ACCOUNT, granted))
        .when().post("/v2/email/outbound-emails"));
    }

    /**
     * A raw send naming no identity ARN is checked on the identities its raw message's X-headers name, the first
     * instance of each, as botocore says SES reads them: v1's {@code SendRawEmail} on {@code X-SES-SOURCE-ARN} for
     * {@code SourceArn}, the member winning when both are given, and v2's {@code SendEmail} on {@code X-SES-SOURCE-ARN}
     * and {@code X-SES-FROM-ARN} for {@code FromEmailAddressIdentityArn}, which overrides them. A member given a JSON
     * null or a blank value is left out, as the send reads it, so the headers it sends from are checked then, whatever
     * identity the request's other members name.
     */
    @Test
    void aRawSendIsCheckedOnTheIdentitiesItsXHeadersName() {
        String granted = identity();
        String other = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:SendRawEmail","ses:SendEmail"],
                  "Resource":"%s"}]}""".formatted(identityArn(granted)));

        rawSendV1(accessKeyId, raw(granted, "X-SES-SOURCE-ARN: " + identityArn(granted)), null).then().statusCode(200);
        rawSendV1(accessKeyId, raw(granted, "X-SES-SOURCE-ARN: " + identityArn(other)), null).then().statusCode(403);
        rawSendV1(accessKeyId, raw(granted, "X-SES-SOURCE-ARN: " + identityArn(granted) + "\r\nX-SES-SOURCE-ARN: "
                + identityArn(other)), null).then().statusCode(200);
        rawSendV1(accessKeyId, raw(granted, "X-SES-SOURCE-ARN: " + identityArn(granted)), identityArn(other))
                .then().statusCode(403);

        rawSendV2(accessKeyId, raw(granted, "X-SES-SOURCE-ARN: " + identityArn(granted) + "\r\nX-SES-FROM-ARN: "
                + identityArn(granted)), null).then().statusCode(200);
        assertAccessDenied(rawSendV2(accessKeyId, raw(granted, "X-SES-SOURCE-ARN: " + identityArn(granted)
                + "\r\nX-SES-FROM-ARN: " + identityArn(other)), null));
        rawSendV2(accessKeyId, raw(granted, "X-SES-FROM-ARN: " + identityArn(other)), identityArn(granted))
                .then().statusCode(200);

        String otherHeaders = raw(granted, "X-SES-SOURCE-ARN: " + identityArn(other) + "\r\nX-SES-FROM-ARN: "
                + identityArn(other));
        assertAccessDenied(rawSendV2With(accessKeyId, otherHeaders, ",\"FromEmailAddressIdentityArn\":null,"
                + "\"FeedbackForwardingEmailAddressIdentityArn\":\"" + identityArn(granted) + "\""));
        assertAccessDenied(rawSendV2With(accessKeyId, otherHeaders, ",\"FromEmailAddressIdentityArn\":\" \""));
        rawSendV2With(accessKeyId, raw(granted, "X-SES-SOURCE-ARN: " + identityArn(granted) + "\r\nX-SES-FROM-ARN: "
                + identityArn(granted)), ",\"FromEmailAddressIdentityArn\":null").then().statusCode(200);
    }

    /**
     * A v2 templated send is checked on the template its {@code Content.Template} names, by name or by ARN: a grant on
     * one template reaches a send with that template and no other.
     */
    @Test
    void aV2TemplatedSendIsCheckedOnTheTemplateItNames() {
        String sender = identity();
        String allowed = template();
        String other = template();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail",
                  "Resource":"arn:aws:ses:us-east-1:%s:template/%s"}]}""".formatted(ACCOUNT, allowed));

        templatedSend(accessKeyId, sender, "\"TemplateName\":\"" + allowed + "\"").then().statusCode(200);
        templatedSend(accessKeyId, sender, "\"TemplateArn\":\"arn:aws:ses:us-east-1:" + ACCOUNT + ":template/"
                + allowed + "\"").then().statusCode(200);
        assertAccessDenied(templatedSend(accessKeyId, sender, "\"TemplateName\":\"" + other + "\""));
    }

    /** A deny on one template stops a v2 send with that template, by name or by ARN, and no other. */
    @Test
    void aDenyOnATemplateStopsAV2SendWithIt() {
        String sender = identity();
        String denied = template();
        String other = template();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"ses:SendEmail","Resource":"arn:aws:ses:us-east-1:%s:template/%s"}]}"""
                .formatted(ACCOUNT, denied));

        assertAccessDenied(templatedSend(accessKeyId, sender, "\"TemplateName\":\"" + denied + "\""));
        assertAccessDenied(templatedSend(accessKeyId, sender, "\"TemplateArn\":\"arn:aws:ses:us-east-1:" + ACCOUNT
                + ":template/" + denied + "\""));
        templatedSend(accessKeyId, sender, "\"TemplateName\":\"" + other + "\"").then().statusCode(200);
    }

    /** A v2 bulk send is checked on the template its {@code DefaultContent.Template} names. */
    @Test
    void aV2BulkSendIsCheckedOnTheTemplateItsDefaultContentNames() {
        String sender = identity();
        String allowed = template();
        String other = template();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendBulkEmail",
                  "Resource":"arn:aws:ses:us-east-1:%s:template/%s"}]}""".formatted(ACCOUNT, allowed));

        bulkSend(accessKeyId, sender, "\"TemplateName\":\"" + allowed + "\"").then().statusCode(200);
        bulkSend(accessKeyId, sender, "\"TemplateArn\":\"arn:aws:ses:us-east-1:" + ACCOUNT + ":template/"
                + allowed + "\"").then().statusCode(200);
        assertAccessDenied(bulkSend(accessKeyId, sender, "\"TemplateName\":\"" + other + "\""));
    }

    private static Response bulkSend(String accessKeyId, String from, String selector) {
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("""
                {"FromEmailAddress":"%s","DefaultContent":{"Template":{%s,"TemplateData":"{}"}},
                  "BulkEmailEntries":[{"Destination":{"ToAddresses":["to@example.com"]}}]}""".formatted(from, selector))
        .when().post("/v2/email/outbound-bulk-emails");
    }

    private static String identityArn(String identity) {
        return "arn:aws:ses:us-east-1:" + ACCOUNT + ":identity/" + identity;
    }

    /** A base64-encoded raw message from {@code from}, its header block led by {@code headers}. */
    private static String raw(String from, String headers) {
        return Base64.getEncoder().encodeToString((headers + "\r\nFrom: " + from
                + "\r\nTo: to@example.com\r\nSubject: s\r\n\r\nbody").getBytes(StandardCharsets.UTF_8));
    }

    private static Response rawSendV1(String accessKeyId, String data, String sourceArn) {
        RequestSpecification request = given()
            .formParam("Action", "SendRawEmail").formParam("Version", "2010-12-01")
            .formParam("RawMessage.Data", data)
            .header("Authorization", auth(accessKeyId, "ses"));
        if (sourceArn != null) {
            request.formParam("SourceArn", sourceArn);
        }
        return request.when().post("/");
    }

    private static Response rawSendV2(String accessKeyId, String data, String fromIdentityArn) {
        return rawSendV2With(accessKeyId, data, fromIdentityArn == null ? ""
                : ",\"FromEmailAddressIdentityArn\":\"" + fromIdentityArn + "\"");
    }

    /** A v2 raw send of {@code data} with {@code members}, JSON members following its content. */
    private static Response rawSendV2With(String accessKeyId, String data, String members) {
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("{\"Content\":{\"Raw\":{\"Data\":\"" + data + "\"}}" + members + "}")
        .when().post("/v2/email/outbound-emails");
    }

    private static Response templatedSend(String accessKeyId, String from, String selector) {
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("""
                {"FromEmailAddress":"%s","Destination":{"ToAddresses":["to@example.com"]},
                  "Content":{"Template":{%s,"TemplateData":"{}"}}}""".formatted(from, selector))
        .when().post("/v2/email/outbound-emails");
    }

    private static String template() {
        String name = "sesv2-iam-" + UUID.randomUUID().toString().substring(0, 8);
        given()
            .contentType("application/json")
            .header("Authorization", auth(ACCOUNT, "ses"))
            .body("{\"TemplateName\":\"" + name + "\",\"TemplateContent\":{\"Subject\":\"s\",\"Text\":\"t\"}}")
        .when().post("/v2/email/templates")
        .then().statusCode(200);
        return name;
    }

    private static String identity() {
        String identity = "sesv2-iam-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        given()
            .contentType("application/json")
            .header("Authorization", auth(ACCOUNT, "ses"))
            .body("{\"EmailIdentity\":\"" + identity + "\"}")
        .when().post("/v2/email/identities")
        .then().statusCode(200);
        return identity;
    }

    private static Response deleteConfigurationSetV1(String accessKeyId, String configurationSet) {
        return given()
            .formParam("Action", "DeleteConfigurationSet").formParam("ConfigurationSetName", configurationSet)
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/");
    }

    /** SES v2 API Reference, common errors: {@code AccessDeniedException}, HTTP 403. */
    private static void assertAccessDenied(Response response) {
        response.then().statusCode(403).body("__type", equalTo("AccessDeniedException"));
    }

    private static Response getAccount(String accessKeyId) {
        return given()
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().get("/v2/email/account");
    }

    private static Response createEventDestination(String accessKeyId, String configurationSet) {
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("""
                {"EventDestinationName":"dest","EventDestination":{"Enabled":true,
                  "MatchingEventTypes":["SEND"],
                  "CloudWatchDestination":{"DimensionConfigurations":[{"DimensionName":"d",
                    "DimensionValueSource":"MESSAGE_TAG","DefaultDimensionValue":"v"}]}}}""")
        .when().post("/v2/email/configuration-sets/" + configurationSet + "/event-destinations");
    }

    private static String createConfigurationSet() {
        String name = "sesv2-iam-" + UUID.randomUUID().toString().substring(0, 8);
        given()
            .contentType("application/json")
            .header("Authorization", auth(ACCOUNT, "ses"))
            .body("{\"ConfigurationSetName\":\"" + name + "\"}")
        .when().post("/v2/email/configuration-sets")
        .then().statusCode(200);
        return name;
    }

    /** An IAM user in {@link #ACCOUNT} with {@code policy} inline, or no policy when it is null. */
    private String userWithPolicy(String policy) {
        String user = "sesv2-iam-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(ACCOUNT, "iam"), user).accessKeyId();
        if (policy != null) {
            given().formParam("Action", "PutUserPolicy").formParam("UserName", user).formParam("PolicyName", "p")
                    .formParam("PolicyDocument", policy)
                    .header("Authorization", auth(ACCOUNT, "iam")).when().post("/").then().statusCode(200);
        }
        return accessKeyId;
    }

}
