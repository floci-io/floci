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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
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

    /** The user {@link #userWithPolicy} made with each access key, by the key. */
    private final Map<String, String> users = new HashMap<>();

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
     * A v2 send and bulk send carry the multi-region endpoint they name by {@code EndpointId} as
     * {@code ses:MultiRegionEndpointId}, what endpoint ID a send uses as the developer guide gives it.
     */
    @Test
    void aV2SendIsCheckedWithTheMultiRegionEndpointItSendsThrough() {
        String from = identity();
        String endpoint = multiRegionEndpoint("us-east-1", "eu-west-1");
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:SendEmail","ses:SendBulkEmail"],
                  "Resource":"*","Condition":{"StringEquals":{"ses:MultiRegionEndpointId":"%s"}}}]}"""
                .formatted(endpoint));

        endpointSend(accessKeyId, from, endpoint, false).then().statusCode(200);
        endpointSend(accessKeyId, from, endpoint, true).then().statusCode(200);
        assertAccessDenied(endpointSend(accessKeyId, from, "other.g3h", false));
        assertAccessDenied(endpointSend(accessKeyId, from, "other.g3h", true));
        assertAccessDenied(endpointSend(accessKeyId, from, null, false));
    }

    /**
     * A send through an endpoint is checked on the identity of the Region it runs in, the endpoint's primary one,
     * and not on that of the Region it is signed for.
     */
    @Test
    void aSendThroughAnEndpointIsCheckedOnTheIdentityOfItsPrimaryRegion() {
        String from = identity("eu-west-1");
        String endpoint = multiRegionEndpoint("eu-west-1", "us-east-1");
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:SendEmail","ses:SendBulkEmail"],
                  "Resource":"arn:aws:ses:%s:%s:identity/*"}]}""";
        String primary = userWithPolicy(policy.formatted("eu-west-1", ACCOUNT));
        String signing = userWithPolicy(policy.formatted("us-east-1", ACCOUNT));

        for (boolean bulk : List.of(false, true)) {
            endpointSend(primary, from, endpoint, bulk).then().statusCode(200);
            assertAccessDenied(endpointSend(signing, from, endpoint, bulk));
        }
    }

    /**
     * A request of the SES API v2 holds {@code ses:ApiVersion} {@code 2}, so the developer guide's policy allowing
     * "the SES actions of API version 2" allows a v2 send, a v2 raw send, checked as {@code ses:SendRawEmail}, and a
     * v2 read, and refuses a v1 send and a v1 read, as AWS answered that policy in a published measurement: a
     * SendEmail through the {@code sesv2} client passed it and one through {@code ses} was refused. A v1 send declaring
     * v2's API version in its form is still a v1 request.
     */
    @Test
    void aRequestOfTheV2ApiHoldsVersion2() {
        String from = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:*"],"Resource":"*",
                  "Condition":{"StringEquals":{"ses:ApiVersion":"2"}}}]}""");

        endpointSend(accessKeyId, from, null, false).then().statusCode(200);
        rawSendV2(accessKeyId, raw(from, "X-Mailer: test"), null).then().statusCode(200);
        getAccount(accessKeyId).then().statusCode(200);
        assertDeniedV1(sendV1(accessKeyId, from, "to@example.com", null));
        assertDeniedV1(sendV1Declaring(accessKeyId, from, "2019-09-27"));
        assertDeniedV1(getSendQuotaV1(accessKeyId));
    }

    /**
     * A request of the SES API v1 holds {@code ses:ApiVersion} {@code 1}, as AWS answered in a second published
     * measurement: a SendEmail through the {@code ses} client passed a policy on {@code 1} and one through
     * {@code sesv2} was refused, and both were refused by one allowing them only where the key is absent. A v1 send
     * declaring v2's API version in its form, or none, is still run as a v1 request, so it holds {@code 1} too.
     */
    @Test
    void aRequestOfTheV1ApiHoldsVersion1() {
        String from = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:*"],"Resource":"*",
                  "Condition":{"StringEquals":{"ses:ApiVersion":"1"}}}]}""");

        sendV1(accessKeyId, from, "to@example.com", null).then().statusCode(200);
        sendV1Declaring(accessKeyId, from, "2019-09-27").then().statusCode(200);
        sendV1Declaring(accessKeyId, from, null).then().statusCode(200);
        getSendQuotaV1(accessKeyId).then().statusCode(200);
        assertAccessDenied(endpointSend(accessKeyId, from, null, false));
        assertAccessDenied(getAccount(accessKeyId));

        String absent = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:*"],"Resource":"*",
                  "Condition":{"Null":{"ses:ApiVersion":"true"}}}]}""");
        assertDeniedV1(sendV1(absent, from, "to@example.com", null));
        assertAccessDenied(endpointSend(absent, from, null, false));
    }

    private static Response getSendQuotaV1(String accessKeyId) {
        return given()
            .formParam("Action", "GetSendQuota").formParam("Version", "2010-12-01")
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/");
    }

    /**
     * A CreateEmailIdentity replicating a parent identity's DKIM signing key with DEED, its
     * {@code DomainSigningAttributesOrigin} naming the parent's Region, also needs
     * {@code ses:ReplicateEmailIdentityDkimSigningKey} on the parent identity, the one it names, in that Region, with
     * {@code ses:ReplicaRegion} the Region it is sent to, as the developer guide's DEED page says ("Permission to
     * replicate the DKIM signing key from the parent region"); one creating an identity otherwise needs nothing more.
     */
    @Test
    void aReplicaIdentityNeedsTheReplicationOnItsParentInTheParentsRegion() {
        String domain = "deed-" + UUID.randomUUID().toString().substring(0, 8) + ".example.com";
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ses:CreateEmailIdentity","Resource":"*"},
                  {"Effect":"Allow","Action":"ses:ReplicateEmailIdentityDKIMSigningKey",
                   "Resource":"arn:aws:ses:us-west-2:%s:identity/parent.%s",
                   "Condition":{"ForAllValues:StringEquals":{"ses:ReplicaRegion":["%s"]}}}]}""";
        String accessKeyId = userWithPolicy(policy.formatted(ACCOUNT, domain, "us-east-1"));

        replicaIdentity(accessKeyId, "parent." + domain, "AWS_SES_US_WEST_2").then().statusCode(200);
        assertAccessDenied(replicaIdentity(accessKeyId, "parent." + domain, "AWS_SES_EU_WEST_1"));
        assertAccessDenied(replicaIdentity(accessKeyId, "other." + domain, "AWS_SES_US_WEST_2"));
        replicaIdentity(accessKeyId, "plain." + domain, null).then().statusCode(200);
        replicaIdentity(accessKeyId, "external." + domain, "EXTERNAL").then().statusCode(200);

        String elsewhere = userWithPolicy(policy.formatted(ACCOUNT, domain, "eu-west-1"));
        assertAccessDenied(replicaIdentity(elsewhere, "parent." + domain, "AWS_SES_US_WEST_2"));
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
     * A v2 send naming no identity ARN is checked on the identity of the address its {@code FromEmailAddress} sends
     * from, as AWS refused one in a published measurement on {@code identity/<FromEmailAddress>}: a statement scoped to
     * that identity reaches a send from it and from no other, its display name aside, and one naming that identity by
     * {@code FromEmailAddressIdentityArn} is checked on it. The refusal is worded as that measurement records it, as v1
     * words one: "User '<caller>' is not authorized to perform 'ses:SendEmail' on resource '<identity ARN>'".
     */
    @Test
    void aV2SendNamingNoIdentityIsCheckedOnTheIdentityItSendsFrom() {
        String allowed = identity();
        String other = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail",
                  "Resource":"%s"}]}""".formatted(identityArn(allowed)));

        endpointSend(accessKeyId, allowed, null, false).then().statusCode(200);
        endpointSend(accessKeyId, "Allowed <" + allowed + ">", null, false).then().statusCode(200);
        Response refused = endpointSend(accessKeyId, other, null, false);
        assertAccessDenied(refused);
        refused.then().body("message", equalTo("User '" + userArn(accessKeyId)
                + "' is not authorized to perform 'ses:SendEmail' on resource '" + identityArn(other) + "'"));
        trackingSend(accessKeyId, allowed, null, false).then().statusCode(200);
        assertAccessDenied(trackingSend(accessKeyId, other, null, false));
    }

    /**
     * A v2 send naming no configuration set uses its sending identity's default, which SES checks permission for on
     * every send, as the developer guide's transactional email page grants it; a send naming a set is checked on that
     * set instead, and one from an identity with no default on no set.
     */
    @Test
    void aV2SendNamingNoConfigurationSetIsCheckedOnItsIdentitysDefault() {
        String defaulted = createConfigurationSet();
        String other = createConfigurationSet();
        String from = identity();
        String plain = identity();
        putDefaultConfigurationSet(from, defaulted);
        String identities = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail",
                  "Resource":"arn:aws:ses:us-east-1:%s:identity/*"}]}""".formatted(ACCOUNT));
        String withDefault = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail",
                  "Resource":["arn:aws:ses:us-east-1:%1$s:identity/*",
                              "arn:aws:ses:us-east-1:%1$s:configuration-set/%2$s"]}]}""".formatted(ACCOUNT, defaulted));

        endpointSend(identities, plain, null, false).then().statusCode(200);
        endpointSend(identities, from, null, false).then().statusCode(403)
            .body("__type", equalTo("AccessDeniedException"))
            .body("message", containsString(":configuration-set/" + defaulted + "'"));
        endpointSend(withDefault, from, null, false).then().statusCode(200);
        configuredSend(withDefault, from, defaulted).then().statusCode(200);
        assertAccessDenied(configuredSend(withDefault, from, other));
    }

    /**
     * A v1 send naming no configuration set uses its sending identity's default as a v2 one does, the developer
     * guide's page on configuration sets applying it "to all messages that you send from the email identity": each of
     * v1's sends is checked on it, a raw one from its message's From line, and is sent once the policy grants it.
     */
    @Test
    void aV1SendNamingNoConfigurationSetIsCheckedOnItsIdentitysDefault() {
        String defaulted = createConfigurationSet();
        String from = identity();
        putDefaultConfigurationSet(from, defaulted);
        createTemplateV1("bulk-recipients");
        String sends = "[\"ses:SendEmail\",\"ses:SendRawEmail\",\"ses:SendTemplatedEmail\","
                + "\"ses:SendBulkTemplatedEmail\"]";
        String identities = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":%1$s,
                  "Resource":["arn:aws:ses:us-east-1:%2$s:identity/*",
                              "arn:aws:ses:us-east-1:%2$s:template/*"]}]}""".formatted(sends, ACCOUNT));
        String withDefault = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":%1$s,
                  "Resource":["arn:aws:ses:us-east-1:%2$s:identity/*", "arn:aws:ses:us-east-1:%2$s:template/*",
                              "arn:aws:ses:us-east-1:%2$s:configuration-set/%3$s"]}]}"""
                .formatted(sends, ACCOUNT, defaulted));

        for (String accessKeyId : List.of(identities, withDefault)) {
            List<Response> sent = List.of(sendV1(accessKeyId, from, "to@example.com", null),
                    rawSendV1(accessKeyId, raw(from, "X-Mailer: test"), null), templatedSendV1(accessKeyId, from),
                    bulkSendV1(accessKeyId, from, "a@example.com", "b@example.com"));
            for (Response response : sent) {
                if (accessKeyId.equals(withDefault)) {
                    response.then().statusCode(200);
                    continue;
                }
                assertDeniedV1(response);
                response.then().body("ErrorResponse.Error.Message",
                        containsString(":configuration-set/" + defaulted + "'"));
            }
        }
        // Members a SendEmail does not read, a raw message naming another set and another account's FromArn, leave the
        // default its send uses checked.
        Response stray = given()
            .formParam("Action", "SendEmail").formParam("Version", "2010-12-01").formParam("Source", from)
            .formParam("Destination.ToAddresses.member.1", "to@example.com")
            .formParam("Message.Subject.Data", "s").formParam("Message.Body.Text.Data", "b")
            .formParam("FromArn", "arn:aws:ses:us-east-1:111122223333:identity/" + from)
            .formParam("RawMessage.Data", raw(from, "X-SES-CONFIGURATION-SET: " + createConfigurationSet()))
            .header("Authorization", auth(identities, "ses"))
        .when().post("/");
        assertDeniedV1(stray);
        stray.then().body("ErrorResponse.Error.Message", containsString(":configuration-set/" + defaulted + "'"));
    }

    /**
     * A v2 raw send whose message names a configuration set in its {@code X-SES-CONFIGURATION-SET} header is sent
     * with that set, as SES "only defaults to the assigned configuration set when no other set is specified at the time
     * of sending", so it is not checked on its identity's default; one naming none in its header is.
     */
    @Test
    void aV2RawSendNamingASetInItsHeaderIsNotCheckedOnItsIdentitysDefault() {
        String defaulted = createConfigurationSet();
        String named = createConfigurationSet();
        String from = identity();
        putDefaultConfigurationSet(from, defaulted);
        String identities = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:SendEmail","ses:SendRawEmail"],
                  "Resource":"arn:aws:ses:us-east-1:%s:identity/*"}]}""".formatted(ACCOUNT));
        String sender = ",\"FromEmailAddress\":\"" + from + "\"";

        rawSendV2With(identities, raw(from, "X-SES-CONFIGURATION-SET: " + named), sender).then().statusCode(200);
        Response refused = rawSendV2With(identities, raw(from, "X-Mailer: test"), sender);
        refused.then().statusCode(403)
            .body("__type", equalTo("AccessDeniedException"))
            .body("message", containsString(":configuration-set/" + defaulted + "'"));
    }

    /**
     * A v2 send carries the developer guide's sending keys too, read from the members the SES API v2 reference gives
     * each address: {@code ses:FromAddress} and {@code ses:FromDisplayName} from its {@code FromEmailAddress}, the
     * "From" address, {@code ses:Recipients} from its {@code Destination}'s "To", "CC" and "BCC" recipients, and
     * {@code ses:FeedbackAddress} from its {@code FeedbackForwardingEmailAddress}, where bounces and complaints go.
     */
    @Test
    void aV2SendIsCheckedWithItsAddresses() {
        String from = identity();
        String other = identity();
        String bounce = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail","Resource":"*",
                  "Condition":{"StringEquals":{"ses:FromAddress":"%s","ses:FromDisplayName":"Team"},
                               "ForAllValues:StringLike":{"ses:Recipients":"*@example.com"}}},
                 {"Effect":"Deny","Action":"ses:SendEmail","Resource":"*",
                  "Condition":{"StringEquals":{"ses:FeedbackAddress":"%s"}}}]}""".formatted(from, bounce));

        addressSend(accessKeyId, "Team <" + from + ">", "\"CcAddresses\":[\"cc@example.com\"]", null)
                .then().statusCode(200);
        assertAccessDenied(addressSend(accessKeyId, "Team <" + other + ">", null, null));
        assertAccessDenied(addressSend(accessKeyId, "Other <" + from + ">", null, null));
        assertAccessDenied(addressSend(accessKeyId, from, null, null));
        assertAccessDenied(addressSend(accessKeyId, "Team <" + from + ">",
                "\"BccAddresses\":[\"x@elsewhere.test\"]", null));
        assertAccessDenied(addressSend(accessKeyId, "Team <" + from + ">", null, bounce));
        addressSend(accessKeyId, "Team <" + from + ">", null, from).then().statusCode(200);
    }

    /**
     * A v2 simple send from {@code from} to {@code to@example.com} and the {@code more} destination members, none for
     * null, its feedback forwarded to {@code feedback}, none for null.
     */
    private static Response addressSend(String accessKeyId, String from, String more, String feedback) {
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("{\"FromEmailAddress\":\"" + from + "\",\"Destination\":{\"ToAddresses\":[\"to@example.com\"]"
                    + (more == null ? "" : "," + more) + "},\"Content\":{\"Simple\":{\"Subject\":{\"Data\":\"s\"},"
                    + "\"Body\":{\"Text\":{\"Data\":\"b\"}}}}"
                    + (feedback == null ? "" : ",\"FeedbackForwardingEmailAddress\":\"" + feedback + "\"") + "}")
        .when().post("/v2/email/outbound-emails");
    }

    /**
     * A v1 send is checked with the address its Source sends from as {@code ses:FromAddress}, its display name aside,
     * as the AWS emulator's check of a real signed send gates it: a statement scoped to one address reaches a send from
     * it and from no other, an address in a comment after the mailbox being no address it sends from.
     */
    @Test
    void aV1SendIsCheckedWithTheAddressItSendsFrom() {
        String allowed = identity();
        String other = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail","Resource":"*",
                  "Condition":{"StringEquals":{"ses:FromAddress":"%s"}}}]}""".formatted(allowed));

        sendV1(accessKeyId, allowed, "to@example.com", null).then().statusCode(200);
        sendV1(accessKeyId, "\"Allowed\" <" + allowed + ">", "to@example.com", null).then().statusCode(200);
        assertDeniedV1(sendV1(accessKeyId, other, "to@example.com", null));
        assertDeniedV1(sendV1(accessKeyId, "Other <" + other + "> (note <" + allowed + ">)", "to@example.com", null));
    }

    /**
     * A v1 send naming no identity ARN is checked on the identity of the address it sends from, as the AWS emulator
     * checks one: a statement scoped to that identity reaches a send from it and from no other, a raw send's From line
     * standing in for the Source it leaves out; one whose SourceArn names that identity is checked on it.
     */
    @Test
    void aV1SendNamingNoIdentityIsCheckedOnTheIdentityItSendsFrom() {
        String allowed = identity();
        String other = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:SendEmail","ses:SendRawEmail"],
                  "Resource":"%s"}]}""".formatted(identityArn(allowed)));

        sendV1(accessKeyId, "Allowed <" + allowed + ">", "to@example.com", null).then().statusCode(200);
        assertDeniedV1(sendV1(accessKeyId, other, "to@example.com", null));
        rawSendV1(accessKeyId, raw(allowed, "X-Note: n"), null).then().statusCode(200);
        assertDeniedV1(rawSendV1(accessKeyId, raw(other, "X-Note: n"), null));
        rawSendV1(accessKeyId, raw(allowed, "X-Note: n"), identityArn(allowed)).then().statusCode(200);
    }

    /**
     * A deny on the identity of a From address holds whatever the send's SourceArn gives: one naming no identity names
     * none, so the send is still checked on its From address's. A FromArn covers the message's From line alone, so a
     * send from a Source is checked on the Source's identity whatever identity its FromArn names. A blank Source is
     * left out, and a From line listing several mailboxes is sent from its first, as the send reads both.
     */
    @Test
    void aDenyOnTheFromIdentityHoldsWhateverTheSourceArnGives() {
        String denied = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendRawEmail","Resource":"*"},
                 {"Effect":"Deny","Action":"ses:SendRawEmail","Resource":"%s"}]}""".formatted(identityArn(denied)));

        assertDeniedV1(rawSendV1(accessKeyId, raw(denied, "X-Note: n"), null));
        assertDeniedV1(rawSendV1(accessKeyId, raw(denied, "X-Note: n"), "not-an-identity-arn"));
        assertDeniedV1(rawSendV1(accessKeyId, raw(denied, "X-Note: n"), identityArn(denied)));
        String other = identity();
        assertDeniedV1(given()
            .formParam("Action", "SendRawEmail").formParam("Version", "2010-12-01")
            .formParam("Source", denied)
            .formParam("RawMessage.Data", raw(other, "X-SES-FROM-ARN: " + identityArn(other)))
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/"));
        assertDeniedV1(given()
            .formParam("Action", "SendRawEmail").formParam("Version", "2010-12-01")
            .formParam("Source", "")
            .formParam("RawMessage.Data", raw(denied, "X-Note: n"))
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/"));
        assertDeniedV1(rawSendV1(accessKeyId, raw(denied + ", " + other, "X-Note: n"), null));
    }

    /**
     * {@code ses:FromDisplayName} is the display name in front of the Source's address, {@code ses:Recipients} every
     * address the send's destinations name, and {@code ses:FeedbackAddress} its ReturnPath's address.
     */
    @Test
    void aV1SendIsCheckedWithItsDisplayNameRecipientsAndFeedbackAddress() {
        String from = identity();
        String bounce = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail","Resource":"*",
                  "Condition":{"StringEquals":{"ses:FromDisplayName":"Team"},
                               "ForAllValues:StringLike":{"ses:Recipients":"*@example.com"}}},
                 {"Effect":"Deny","Action":"ses:SendEmail","Resource":"*",
                  "Condition":{"StringEquals":{"ses:FeedbackAddress":"%s"}}}]}""".formatted(bounce));

        sendV1(accessKeyId, "Team <" + from + ">", "to@example.com", null).then().statusCode(200);
        assertDeniedV1(sendV1(accessKeyId, "Other <" + from + ">", "to@example.com", null));
        assertDeniedV1(sendV1(accessKeyId, from, "to@example.com", null));
        assertDeniedV1(sendV1(accessKeyId, "Team <" + from + ">", "to@example.com", "x@elsewhere.test"));
        assertDeniedV1(sendV1(accessKeyId, "Team <" + from + ">", "to@example.com", null, bounce));
    }

    /**
     * A v1 send declaring another Version, or none, is sent as v1's, so it is read as one and a deny on its From
     * address holds; each refusal is worded as v1 words it, naming the caller, the action and the From identity
     * quoted, with no reason, as AWS's evaluation suite records SES answering ("User '{user_arn}' is not authorized to
     * perform 'ses:SendEmail' on resource 'arn:aws:ses:{region}:{account}:identity/{denied}'").
     */
    @Test
    void aV1SendDeclaringAnotherVersionIsReadAsV1s() {
        String denied = identity();
        String other = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail","Resource":"*"},
                 {"Effect":"Deny","Action":"ses:SendEmail","Resource":"*",
                  "Condition":{"StringEquals":{"ses:FromAddress":"%s"}}}]}""".formatted(denied));

        for (String version : new String[] {"2010-12-01", null, "2011-01-01"}) {
            sendV1Declaring(accessKeyId, other, version).then().statusCode(200);
            Response refused = sendV1Declaring(accessKeyId, denied, version);
            assertDeniedV1(refused);
            refused.then().body("ErrorResponse.Error.Message", equalTo("User '" + userArn(accessKeyId)
                    + "' is not authorized to perform 'ses:SendEmail' on resource '" + identityArn(denied) + "'"));
        }
    }

    private static Response sendV1Declaring(String accessKeyId, String source, String version) {
        RequestSpecification request = given()
            .formParam("Action", "SendEmail").formParam("Source", source)
            .formParam("Destination.ToAddresses.member.1", "to@example.com")
            .formParam("Message.Subject.Data", "s").formParam("Message.Body.Text.Data", "b")
            .header("Authorization", auth(accessKeyId, "ses"));
        if (version != null) {
            request.formParam("Version", version);
        }
        return request.when().post("/");
    }

    /** A bulk send's recipients are every destination's addresses. */
    @Test
    void aBulkSendIsCheckedWithEveryDestinationsRecipients() {
        String from = identity();
        createTemplateV1("bulk-recipients");
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendBulkTemplatedEmail",
                  "Resource":"*","Condition":{"ForAllValues:StringLike":{"ses:Recipients":"*@example.com"}}}]}""");

        bulkSendV1(accessKeyId, from, "a@example.com", "b@example.com").then().statusCode(200);
        assertDeniedV1(bulkSendV1(accessKeyId, from, "a@example.com", "b@elsewhere.test"));
    }

    /**
     * A bulk send is checked with the destinations it sends to: one numbered 0 is refused rather than passed over, and
     * one numbered bare is sent to, so a recipient the policy weighed is never left out of the send.
     */
    @Test
    void aBulkSendIsCheckedWithTheDestinationsItSendsTo() {
        String from = identity();
        createTemplateV1("bulk-recipients");
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendBulkTemplatedEmail",
                  "Resource":"*","Condition":{"ForAnyValue:StringEquals":{"ses:Recipients":"allowed@example.com"}}}]}""");

        given()
            .formParam("Action", "SendBulkTemplatedEmail").formParam("Version", "2010-12-01")
            .formParam("Source", from).formParam("Template", "bulk-recipients").formParam("DefaultTemplateData", "{}")
            .formParam("Destinations.member.0.Destination.ToAddresses.member.1", "allowed@example.com")
            .formParam("Destinations.member.1.Destination.ToAddresses.member.1", "blocked@elsewhere.test")
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/")
        .then().statusCode(400).body("ErrorResponse.Error.Code", equalTo("MalformedInput"));
        given()
            .formParam("Action", "SendBulkTemplatedEmail").formParam("Version", "2010-12-01")
            .formParam("Source", from).formParam("Template", "bulk-recipients").formParam("DefaultTemplateData", "{}")
            .formParam("Destinations.1.Destination.ToAddresses.member.1", "allowed@example.com")
            .formParam("Destinations.member.2.Destination.ToAddresses.member.1", "blocked@elsewhere.test")
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/")
        .then().statusCode(200)
            .body("SendBulkTemplatedEmailResponse.SendBulkTemplatedEmailResult.Status.member.size()", equalTo(2));
    }

    /**
     * A sending-authorization ARN is read as written, as the send is checked on it: one whose identity's name holds a
     * comment, a display name or padding beside the address names no identity covering the address, so a send from a
     * denied identity cannot leave the deny behind by spelling its ARN another way.
     */
    @Test
    void anIdentityArnIsReadAsWrittenSoADenyOnTheIdentityItNamesHolds() {
        String denied = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendRawEmail","Resource":"*"},
                 {"Effect":"Deny","Action":"ses:SendRawEmail","Resource":"%s"}]}""".formatted(identityArn(denied)));

        for (String spelled : List.of(identityArn(denied) + "(note)", identityArn("Me <" + denied + ">"),
                identityArn(denied) + " ")) {
            rawSendV1(accessKeyId, raw(denied, "X-Note: n"), spelled).then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                .body("ErrorResponse.Error.Message", equalTo("The address '" + denied
                        + "' does not align with the given ARN '" + spelled + "'."));
        }
    }

    /**
     * A raw send naming no Source is checked with its message's From line, and one naming no Destinations with every
     * address its To, Cc and Bcc lines list.
     */
    @Test
    void aRawSendNamingNoSourceIsCheckedWithItsMessagesLines() {
        String allowed = identity();
        String other = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendRawEmail","Resource":"*",
                  "Condition":{"StringEquals":{"ses:FromAddress":"%s"},
                               "ForAllValues:StringLike":{"ses:Recipients":"*@example.com"}}}]}""".formatted(allowed));

        rawSendV1(accessKeyId, raw(allowed, "X-Note: n"), null).then().statusCode(200);
        assertDeniedV1(rawSendV1(accessKeyId, raw(other, "X-Note: n"), null));
        assertDeniedV1(rawSendV1(accessKeyId, raw(allowed, "Cc: x@elsewhere.test"), null));
        assertDeniedV1(rawSendV1(accessKeyId, raw(allowed, "Bcc: x@elsewhere.test"), null));
        assertDeniedV1(rawSendV1(accessKeyId, Base64.getEncoder().encodeToString(("From: " + allowed
                + "\r\nTo: x@elsewhere.test\r\nSubject: s\r\n\r\nbody").getBytes(StandardCharsets.UTF_8)), null));
    }

    /**
     * {@code ses:TenantName} is read from a v2 send's body, and not from a TenantName parameter a v1 send's form adds:
     * each request is read in its own API's protocol.
     */
    @Test
    void theTenantNameIsReadFromAV2SendAlone() {
        String from = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail","Resource":"*"},
                 {"Effect":"Deny","Action":"ses:SendEmail","Resource":"*",
                  "Condition":{"StringEquals":{"ses:TenantName":"blocked"}}}]}""");

        assertAccessDenied(given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("""
                {"FromEmailAddress":"%s","Destination":{"ToAddresses":["to@example.com"]},"TenantName":"blocked",
                  "Content":{"Simple":{"Subject":{"Data":"s"},"Body":{"Text":{"Data":"b"}}}}}""".formatted(from))
        .when().post("/v2/email/outbound-emails"));
        sendV1(accessKeyId, from, "to@example.com", null).then().statusCode(200);
        given()
            .formParam("Action", "SendEmail").formParam("Version", "2010-12-01").formParam("Source", from)
            .formParam("Destination.ToAddresses.member.1", "to@example.com")
            .formParam("Message.Subject.Data", "s").formParam("Message.Body.Text.Data", "b")
            .formParam("TenantName", "blocked")
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/").then().statusCode(200);
    }

    /**
     * A v2 templated send is checked on the template its {@code Content.Template} names, by name or by ARN, beside the
     * identity it sends from: a grant on one template reaches a send with that template and no other.
     */
    @Test
    void aV2TemplatedSendIsCheckedOnTheTemplateItNames() {
        String sender = identity();
        String allowed = template();
        String other = template();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendEmail",
                  "Resource":["arn:aws:ses:us-east-1:%s:template/%s","%s"]}]}"""
                .formatted(ACCOUNT, allowed, identityArn(sender)));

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
                  "Resource":["arn:aws:ses:us-east-1:%1$s:template/%2$s","arn:aws:ses:us-east-1:%1$s:identity/*"]}]}"""
                .formatted(ACCOUNT, allowed));

        bulkSend(accessKeyId, sender, "\"TemplateName\":\"" + allowed + "\"").then().statusCode(200);
        bulkSend(accessKeyId, sender, "\"TemplateArn\":\"arn:aws:ses:us-east-1:" + ACCOUNT + ":template/"
                + allowed + "\"").then().statusCode(200);
        assertAccessDenied(bulkSend(accessKeyId, sender, "\"TemplateName\":\"" + other + "\""));
    }

    /**
     * A v2 bulk send is checked on the identity and configuration set it uses as a v2 send is, as the SES developer
     * guide grants "ses:SendEmail or ses:SendBulkEmail on the identity and configuration set that the request uses":
     * the identity of its {@code FromEmailAddress}, or the one its {@code FromEmailAddressIdentityArn} names, and,
     * naming no configuration set, its sending identity's default, the refusal naming that resource.
     */
    @Test
    void aV2BulkSendIsCheckedOnTheIdentityAndConfigurationSetItUses() {
        String allowed = identity();
        String other = identity();
        String from = identity();
        String defaulted = createConfigurationSet();
        putDefaultConfigurationSet(from, defaulted);
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendBulkEmail",
                  "Resource":["%s","%s"]}]}""".formatted(identityArn(allowed), identityArn(from)));
        String withDefault = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ses:SendBulkEmail",
                  "Resource":["%s","arn:aws:ses:us-east-1:%s:configuration-set/%s"]}]}"""
                .formatted(identityArn(from), ACCOUNT, defaulted));

        endpointSend(accessKeyId, allowed, null, true).then().statusCode(200);
        trackingSend(accessKeyId, allowed, null, true).then().statusCode(200);
        Response refused = endpointSend(accessKeyId, other, null, true);
        assertAccessDenied(refused);
        refused.then().body("message", containsString(" ses:SendBulkEmail on resource: " + identityArn(other) + " "));
        assertAccessDenied(trackingSend(accessKeyId, other, null, true));
        endpointSend(accessKeyId, from, null, true).then().statusCode(403)
            .body("__type", equalTo("AccessDeniedException"))
            .body("message", containsString(":configuration-set/" + defaulted + " "));
        endpointSend(withDefault, from, null, true).then().statusCode(200);
    }

    /**
     * A v2 raw send leaving its {@code FromEmailAddress} out sends from its message's From line, and one leaving its
     * {@code Destination} out to its To, Cc and Bcc lines, as a capture on AWS shows ("a From header alone reaches the
     * sender gate naming that address and an explicit FromEmailAddress overrides the header"): it is checked on the
     * identity of that line and its default configuration set, and with the sending keys read from those lines, the
     * request's members winning where it gives them.
     */
    @Test
    void aV2RawSendLeavingItsAddressesOutIsCheckedWithItsMessagesLines() {
        String allowed = identity();
        String other = identity();
        String from = identity();
        String defaulted = createConfigurationSet();
        putDefaultConfigurationSet(from, defaulted);
        String onIdentity = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:SendEmail","ses:SendRawEmail"],
                  "Resource":["%s","%s"]}]}""".formatted(identityArn(allowed), identityArn(from)));
        String keyed = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ses:SendEmail","ses:SendRawEmail"],
                  "Resource":"*","Condition":{"StringEquals":{"ses:FromAddress":"%s"},
                               "ForAllValues:StringLike":{"ses:Recipients":"*@example.com"}}}]}""".formatted(allowed));

        rawSendV2With(onIdentity, raw(allowed, "X-Note: n"), "").then().statusCode(200);
        Response refused = rawSendV2With(onIdentity, raw(other, "X-Note: n"), "");
        assertAccessDenied(refused);
        refused.then().body("message", containsString(" on resource '" + identityArn(other) + "'"));
        rawSendV2With(onIdentity, raw(other, "X-Note: n"), ",\"FromEmailAddress\":\"" + allowed + "\"")
                .then().statusCode(200);
        rawSendV2With(onIdentity, raw(from, "X-Note: n"), "").then().statusCode(403)
            .body("__type", equalTo("AccessDeniedException"))
            .body("message", containsString(":configuration-set/" + defaulted + "'"));

        rawSendV2With(keyed, raw(allowed, "X-Note: n"), "").then().statusCode(200);
        assertAccessDenied(rawSendV2With(keyed, raw(other, "X-Note: n"), ""));
        assertAccessDenied(rawSendV2With(keyed, raw(allowed, "Cc: x@elsewhere.test"), ""));
        rawSendV2With(keyed, raw(allowed, "Cc: x@elsewhere.test"),
                ",\"Destination\":{\"ToAddresses\":[\"to@example.com\"]}").then().statusCode(200);
    }

    /**
     * A send carrying a tracking override is also authorized as {@code ses:ApplyTrackingConfigurationOverrides}, on
     * {@code *}, with each tracking setting it gives as its key, as the SES developer guide says ("A request that
     * contains a Tracking override requires both of the following", "Each key carries the value that the request
     * supplied"): a Deny on {@code ses:ClickTrackingEnabled} {@code ENABLED} refuses such a send or bulk send outright,
     * while one with no override, click tracking {@code DISABLED} or open tracking alone sends, and a caller allowed to
     * send but not the override's action sends only without one.
     */
    @Test
    void aSendCarryingATrackingOverrideIsAuthorizedAsTheOverridesAction() {
        String sender = identity();
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["ses:SendEmail","ses:SendBulkEmail"],"Resource":"%s"},
                  {"Effect":"Allow","Action":"ses:ApplyTrackingConfigurationOverrides","Resource":"*"},
                  {"Effect":"Deny","Action":"ses:ApplyTrackingConfigurationOverrides","Resource":"*",
                    "Condition":{"StringEquals":{"ses:ClickTrackingEnabled":"ENABLED"}}}]}"""
                .formatted(identityArn(sender)));
        String sendOnly = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":["ses:SendEmail","ses:SendBulkEmail"],"Resource":"%s"}]}""".formatted(identityArn(sender)));

        for (boolean bulk : new boolean[] {false, true}) {
            trackingSend(accessKeyId, sender, null, bulk).then().statusCode(200);
            trackingSend(accessKeyId, sender, "{\"ClickTrackingEnabled\":\"DISABLED\"}", bulk).then().statusCode(200);
            trackingSend(accessKeyId, sender, "{\"OpenTrackingEnabled\":\"ENABLED\"}", bulk).then().statusCode(200);
            Response refused = trackingSend(accessKeyId, sender, "{\"ClickTrackingEnabled\":\"ENABLED\"}", bulk);
            assertAccessDenied(refused);
            refused.then().body("message", equalTo("User '" + userArn(accessKeyId)
                    + "' is not authorized to perform 'ses:ApplyTrackingConfigurationOverrides'"));

            trackingSend(sendOnly, sender, null, bulk).then().statusCode(200);
            assertAccessDenied(trackingSend(sendOnly, sender, "{\"OpenTrackingEnabled\":\"DISABLED\"}", bulk));
        }
    }

    /**
     * A ListContacts giving names in {@code AttributesToGet}, or an {@code AttributeFilter}, is also authorized as
     * {@code ses:GetContact} on the contact list, as the SES v2 model says of each member ("also requires permission
     * for ses:GetContact on the contact list, in addition to ses:ListContacts"), while an empty list of names, or
     * another filter, needs {@code ses:ListContacts} alone.
     */
    @Test
    void aListReadingContactAttributesIsAlsoAuthorizedAsGetContact() {
        String list = contactList();
        String listOnly = userWithPolicy(contactPolicy("\"ses:ListContacts\"", list));
        String both = userWithPolicy(contactPolicy("\"ses:ListContacts\",\"ses:GetContact\"", list));
        String getOnAnother = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ses:ListContacts","Resource":"*"},
                  {"Effect":"Allow","Action":"ses:GetContact","Resource":"%s"}]}""".formatted(contactListArn("another")));
        String named = "{\"AttributesToGet\":[\"plan\"]}";
        String all = "{\"AttributesToGet\":[\"*\"]}";
        String filtered = "{\"Filter\":{\"AttributeFilter\":{\"LogicalOperator\":\"AND\",\"FilterGroups\":[{"
                + "\"LogicalOperator\":\"AND\",\"Expressions\":[{\"StringExpression\":{\"AttributeName\":\"plan\","
                + "\"Operator\":\"EQUALS\",\"Values\":[\"pro\"]}}]}]}}}";

        for (String body : List.of(named, all, filtered)) {
            listContacts(both, list, body).then().statusCode(200);
            assertAccessDenied(listContacts(getOnAnother, list, body));
            Response refused = listContacts(listOnly, list, body);
            assertAccessDenied(refused);
            refused.then().body("message", containsString("ses:GetContact"));
        }
        for (String body : List.of("{}", "{\"AttributesToGet\":[]}",
                "{\"Filter\":{\"FilteredStatus\":\"OPT_IN\"}}")) {
            listContacts(listOnly, list, body).then().statusCode(200);
        }
    }

    private static String contactPolicy(String actions, String list) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[" + actions
                + "],\"Resource\":\"" + contactListArn(list) + "\"}]}";
    }

    private static String contactListArn(String list) {
        return "arn:aws:ses:us-east-1:" + ACCOUNT + ":contact-list/" + list;
    }

    private static Response listContacts(String accessKeyId, String list, String body) {
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body(body)
        .when().post("/v2/email/contact-lists/" + list + "/contacts/list");
    }

    /** The account's one contact list, whose contacts may have a {@code plan} attribute, deleted after the test. */
    private String contactList() {
        String name = "sesv2-iam-" + UUID.randomUUID().toString().substring(0, 8);
        given()
            .contentType("application/json")
            .header("Authorization", auth(ACCOUNT, "ses"))
            .body("{\"ContactListName\":\"" + name + "\",\"AttributesSchema\":{\"plan\":\"STRING\"}}")
        .when().post("/v2/email/contact-lists")
        .then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth(ACCOUNT, "ses"))
            .when().delete("/v2/email/contact-lists/" + name).then().statusCode(200));
        return name;
    }

    /**
     * A v2 send, or bulk send, from {@code from} through the multi-region endpoint {@code endpoint}, none for null.
     */
    private static Response endpointSend(String accessKeyId, String from, String endpoint, boolean bulk) {
        String content = bulk
                ? "\"DefaultContent\":{\"Template\":{\"TemplateContent\":{\"Subject\":\"s\",\"Text\":\"b\"},"
                + "\"TemplateData\":\"{}\"}},\"BulkEmailEntries\":[{\"Destination\":{\"ToAddresses\":"
                + "[\"to@example.com\"]}}]"
                : "\"Destination\":{\"ToAddresses\":[\"to@example.com\"]},\"Content\":{\"Simple\":{\"Subject\":"
                + "{\"Data\":\"s\"},\"Body\":{\"Text\":{\"Data\":\"b\"}}}}";
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("{\"FromEmailAddress\":\"" + from + "\"," + content
                    + (endpoint == null ? "" : ",\"EndpointId\":\"" + endpoint + "\"") + "}")
        .when().post(bulk ? "/v2/email/outbound-bulk-emails" : "/v2/email/outbound-emails");
    }

    /**
     * A v2 send, or bulk send, from {@code from}, naming its identity, with the tracking override {@code tracking},
     * none for null.
     */
    private static Response trackingSend(String accessKeyId, String from, String tracking, boolean bulk) {
        String overrides = tracking == null ? "" : ",\"ConfigurationOverrides\":{\"Tracking\":" + tracking + "}";
        String content = bulk
                ? "\"DefaultContent\":{\"Template\":{\"TemplateContent\":{\"Subject\":\"s\",\"Text\":\"b\"},"
                + "\"TemplateData\":\"{}\"}},\"BulkEmailEntries\":[{\"Destination\":{\"ToAddresses\":"
                + "[\"to@example.com\"]}}]"
                : "\"Destination\":{\"ToAddresses\":[\"to@example.com\"]},\"Content\":{\"Simple\":{\"Subject\":"
                + "{\"Data\":\"s\"},\"Body\":{\"Text\":{\"Data\":\"b\"}}}}";
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("{\"FromEmailAddress\":\"" + from + "\",\"FromEmailAddressIdentityArn\":\"" + identityArn(from)
                    + "\"," + content + overrides + "}")
        .when().post(bulk ? "/v2/email/outbound-bulk-emails" : "/v2/email/outbound-emails");
    }

    /** A v2 send from {@code from} naming the configuration set {@code configurationSet}. */
    private static Response configuredSend(String accessKeyId, String from, String configurationSet) {
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("""
                {"FromEmailAddress":"%s","ConfigurationSetName":"%s","Destination":{"ToAddresses":["to@example.com"]},
                  "Content":{"Simple":{"Subject":{"Data":"s"},"Body":{"Text":{"Data":"b"}}}}}"""
                    .formatted(from, configurationSet))
        .when().post("/v2/email/outbound-emails");
    }

    /** Makes {@code configurationSet} the default configuration set of the identity {@code identity}. */
    private static void putDefaultConfigurationSet(String identity, String configurationSet) {
        given()
            .contentType("application/json")
            .header("Authorization", auth(ACCOUNT, "ses"))
            .body("{\"ConfigurationSetName\":\"" + configurationSet + "\"}")
        .when().put("/v2/email/identities/" + identity + "/configuration-set")
        .then().statusCode(200);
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

    private static Response sendV1(String accessKeyId, String source, String to, String cc) {
        return sendV1(accessKeyId, source, to, cc, null);
    }

    private static Response sendV1(String accessKeyId, String source, String to, String cc, String returnPath) {
        RequestSpecification request = given()
            .formParam("Action", "SendEmail").formParam("Version", "2010-12-01").formParam("Source", source)
            .formParam("Destination.ToAddresses.member.1", to)
            .formParam("Message.Subject.Data", "s").formParam("Message.Body.Text.Data", "b")
            .header("Authorization", auth(accessKeyId, "ses"));
        if (cc != null) {
            request.formParam("Destination.CcAddresses.member.1", cc);
        }
        if (returnPath != null) {
            request.formParam("ReturnPath", returnPath);
        }
        return request.when().post("/");
    }

    private static void createTemplateV1(String name) {
        given()
            .formParam("Action", "CreateTemplate").formParam("Version", "2010-12-01")
            .formParam("Template.TemplateName", name).formParam("Template.SubjectPart", "s")
            .formParam("Template.TextPart", "b")
            .header("Authorization", auth(ACCOUNT, "ses"))
        .when().post("/");
    }

    private static Response templatedSendV1(String accessKeyId, String from) {
        return given()
            .formParam("Action", "SendTemplatedEmail").formParam("Version", "2010-12-01")
            .formParam("Source", from).formParam("Template", "bulk-recipients").formParam("TemplateData", "{}")
            .formParam("Destination.ToAddresses.member.1", "to@example.com")
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/");
    }

    private static Response bulkSendV1(String accessKeyId, String from, String first, String second) {
        return given()
            .formParam("Action", "SendBulkTemplatedEmail").formParam("Version", "2010-12-01")
            .formParam("Source", from).formParam("Template", "bulk-recipients").formParam("DefaultTemplateData", "{}")
            .formParam("Destinations.member.1.Destination.ToAddresses.member.1", first)
            .formParam("Destinations.member.2.Destination.ToAddresses.member.1", second)
            .header("Authorization", auth(accessKeyId, "ses"))
        .when().post("/");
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

    /**
     * A CreateEmailIdentity of {@code identity}, its DKIM signing attributes' origin {@code origin}, none for null.
     */
    private static Response replicaIdentity(String accessKeyId, String identity, String origin) {
        return given()
            .contentType("application/json")
            .header("Authorization", auth(accessKeyId, "ses"))
            .body("{\"EmailIdentity\":\"" + identity + "\"" + (origin == null ? ""
                    : ",\"DkimSigningAttributes\":{\"DomainSigningAttributesOrigin\":\"" + origin + "\"}") + "}")
        .when().post("/v2/email/identities");
    }

    /** The ID of a new endpoint from {@code primary} to {@code secondary}. */
    private String multiRegionEndpoint(String primary, String secondary) {
        String name = "sesv2-iam-" + UUID.randomUUID().toString().substring(0, 8);
        String authorization = auth(ACCOUNT, primary, "ses");
        String id = given().contentType("application/json").header("Authorization", authorization)
            .body("{\"EndpointName\":\"" + name + "\",\"Details\":{\"RoutesDetails\":[{\"Region\":\"" + secondary
                    + "\"}]}}")
        .when().post("/v2/email/multi-region-endpoints")
        .then().statusCode(200).extract().path("EndpointId");
        cleanup.register(() -> given().header("Authorization", authorization)
            .when().delete("/v2/email/multi-region-endpoints/" + name).then().statusCode(200));
        return id;
    }

    private static String identity() {
        return identity("us-east-1");
    }

    private static String identity(String region) {
        String identity = "sesv2-iam-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        given()
            .contentType("application/json")
            .header("Authorization", auth(ACCOUNT, region, "ses"))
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

    private static void assertDeniedV1(Response response) {
        response.then().statusCode(403).body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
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
        users.put(accessKeyId, user);
        if (policy != null) {
            given().formParam("Action", "PutUserPolicy").formParam("UserName", user).formParam("PolicyName", "p")
                    .formParam("PolicyDocument", policy)
                    .header("Authorization", auth(ACCOUNT, "iam")).when().post("/").then().statusCode(200);
        }
        return accessKeyId;
    }

    /** The ARN of the user {@link #userWithPolicy} made with the access key {@code accessKeyId}. */
    private String userArn(String accessKeyId) {
        return "arn:aws:iam::" + ACCOUNT + ":user/" + users.get(accessKeyId);
    }

}
