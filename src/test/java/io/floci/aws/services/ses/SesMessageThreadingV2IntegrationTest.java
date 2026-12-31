package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.ses.SesV2Requests.getConfigurationSet;
import static io.floci.aws.services.ses.SesV2Requests.post;
import static io.floci.aws.services.ses.SesV2Requests.v2;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * {@code MessageThreading} in the tracking options of a configuration set. The messages, the merge
 * and the order of the checks were probed against real SES in us-west-2 on 2026-12-25, except where
 * a test says otherwise.
 */
@QuarkusTest
class SesMessageThreadingV2IntegrationTest {

    private static final String SETS = "/v2/email/configuration-sets";
    private static final String SET = "threading-cs";
    private static final String UPDATE = "/v2/email/update-configuration-sets";
    private static final String DOMAIN = "threading-track.floci.test";
    private static final String RULE_SET = ":mailmanager-rule-set/rs-abcdefghijklmnopqrstuvwx";
    private static final String ARN = "arn:aws:ses:us-east-1:000000000000" + RULE_SET;
    private static final String FULL = "{\"Status\":\"ENABLED\",\"ReplyToLocalPartPrefix\":\"support\","
            + "\"ReplyToDisplayName\":\"Example Support\",\"ReplyRuleSetArn\":\"" + ARN + "\"}";
    private static final Map<String, String> STORED = Map.of("Status", "ENABLED", "ReplyToLocalPartPrefix",
            "support", "ReplyToDisplayName", "Example Support", "ReplyRuleSetArn", ARN);

    private static final String NO_STATUS = "MessageThreading.Status must be specified.";
    private static final String NO_RULE_SET = "MessageThreading.ReplyRuleSetArn must be specified when "
            + "MessageThreading.Status is ENABLED.";
    private static final String NO_DOMAIN = "CustomRedirectDomain must be specified.";
    private static final String NEITHER = "Either CustomRedirectDomain or MessageThreading must be specified.";
    private static final String OTHER_REGION =
            "Invalid MessageThreading ReplyRuleSetArn, must be in region <us-east-1>.";
    private static final String AT = "Value at 'trackingOptions.messageThreading.";
    private static final String FAILED = "' failed to satisfy constraint: Member must ";
    private static final String BAD_NAME = AT + "replyToDisplayName" + FAILED
            + "satisfy regular expression pattern: \\A[^\\r\\n\"\\\\]*\\z";
    private static final String BAD_PREFIX = AT + "replyToLocalPartPrefix" + FAILED
            + "satisfy regular expression pattern: \\A([A-Za-z0-9]([A-Za-z0-9_-]*[A-Za-z0-9])?)?\\z";
    private static final String BAD_ARN = AT + "replyRuleSetArn" + FAILED
            + "satisfy regular expression pattern: arn:(aws|aws-[a-z-]+):ses:[a-z]{2,4}-[a-z-]+-[0-9]:"
            + "[0-9]{1,20}:mailmanager-rule-set/rs-[a-z0-9]{24,62}";
    private static final String SHORT_ARN = AT + "replyRuleSetArn" + FAILED
            + "have length greater than or equal to 20";
    private static final String BAD_STATUS = AT + "status" + FAILED + "satisfy enum value set: [ENABLED, DISABLED]";

    @AfterEach
    void cleanUp() {
        v2().when().delete(SETS + "/" + SET);
        v2().when().delete("/v2/email/identities/" + DOMAIN);
    }

    @Test
    void createConfigurationSet_storesMessageThreadingWithoutARedirectDomain() {
        create(threading(FULL)).statusCode(200);

        getConfigurationSet(SET).body("TrackingOptions.MessageThreading", equalTo(STORED))
                .body("TrackingOptions.HttpsPolicy", equalTo("OPTIONAL"))
                .body("TrackingOptions", hasEntry("CustomRedirectDomain", null));
    }

    @Test
    void createConfigurationSet_disabled_needsNoRuleSet() {
        create(threading("{\"Status\":\"DISABLED\"}")).statusCode(200);

        getConfigurationSet(SET).body("TrackingOptions.MessageThreading", equalTo(stored("DISABLED", null)));
    }

    @Test
    void createConfigurationSet_storesTheHttpsPolicyBesideMessageThreading() {
        create("{\"HttpsPolicy\":\"REQUIRE\",\"CustomRedirectDomain\":\"\",\"MessageThreading\":" + FULL + "}")
                .statusCode(200);

        getConfigurationSet(SET).body("TrackingOptions.HttpsPolicy", equalTo("REQUIRE"))
                .body("TrackingOptions.CustomRedirectDomain", equalTo(""));
    }

    // SES refuses this one as a rule set that does not exist, which Floci cannot check.
    @Test
    void createConfigurationSet_acceptsARuleSetFlociDoesNotKnow() {
        create(threading(FULL.replace("rs-abc", "rs-zzz"))).statusCode(200);
    }

    static Stream<Arguments> refusedOnCreate() {
        String enabled = "{\"Status\":\"ENABLED\",\"ReplyRuleSetArn\":\"";
        return Stream.of(
                Arguments.of("{}", NO_DOMAIN),
                Arguments.of(threading("null"), NO_DOMAIN),
                Arguments.of("{\"HttpsPolicy\":\"REQUIRE\"}", NO_DOMAIN),
                Arguments.of(threading("{}"), NO_STATUS),
                Arguments.of(threading("{\"Status\":null,\"ReplyRuleSetArn\":\"" + ARN + "\"}"), NO_STATUS),
                Arguments.of(threading("{\"Status\":\"ENABLED\"}"), NO_RULE_SET),
                Arguments.of(threading(enabled + ARN.replace("us-east-1", "us-west-2") + "\"}"), OTHER_REGION),
                Arguments.of(threading(enabled + ARN.replace("000000000000", "123456789012") + "\"}"),
                        "Invalid MessageThreading ReplyRuleSetArn, cross account is not supported"),
                Arguments.of(threading(enabled + ARN.replace("arn:aws:", "arn:aws-cn:") + "\"}"),
                        "Invalid MessageThreading ReplyRuleSetArn, expected aws partition <aws>."),
                Arguments.of("{\"CustomRedirectDomain\":\"nope.example.com\",\"MessageThreading\":{}}",
                        "Domain <nope.example.com> is not verified under this account."));
    }

    @ParameterizedTest
    @MethodSource("refusedOnCreate")
    void createConfigurationSet_incompleteOrForeign_isRefused(String trackingOptions, String message) {
        create(trackingOptions).statusCode(400).body("__type", equalTo("BadRequestException"))
                .body("message", equalTo(message));
        v2().when().get(SETS + "/" + SET).then().statusCode(404);
    }

    static Stream<Arguments> modelViolations() {
        return Stream.of(
                Arguments.of("{\"Status\":\"enabled\"}", "1 validation error detected: " + BAD_STATUS),
                Arguments.of("{\"ReplyToLocalPartPrefix\":\"-a\"}", "1 validation error detected: " + BAD_PREFIX),
                Arguments.of("{\"ReplyToLocalPartPrefix\":\"" + "a".repeat(17) + "\"}",
                        "1 validation error detected: " + AT + "replyToLocalPartPrefix" + FAILED
                                + "have length less than or equal to 16"),
                Arguments.of("{\"ReplyToDisplayName\":\"" + "a".repeat(65) + "\"}",
                        "1 validation error detected: " + AT + "replyToDisplayName" + FAILED
                                + "have length less than or equal to 64"),
                Arguments.of("{\"ReplyToDisplayName\":\"a\\nb\"}", "1 validation error detected: " + BAD_NAME),
                Arguments.of("{\"ReplyRuleSetArn\":\"" + ARN + "/x\"}", "1 validation error detected: " + BAD_ARN),
                Arguments.of("{\"ReplyRuleSetArn\":\"\"}",
                        "2 validation errors detected: " + BAD_ARN + "; " + SHORT_ARN),
                Arguments.of("{\"Status\":\"X\",\"ReplyToLocalPartPrefix\":\"-\",\"ReplyToDisplayName\":\"\\\"\","
                                + "\"ReplyRuleSetArn\":\"x\"}",
                        "5 validation errors detected: " + String.join("; ",
                                BAD_NAME, BAD_PREFIX, BAD_ARN, SHORT_ARN, BAD_STATUS)));
    }

    @ParameterizedTest
    @MethodSource("modelViolations")
    void modelViolations_areReportedTogetherOnCreateAndUpdate(String messageThreading, String message) {
        create(threading(messageThreading)).statusCode(400).body("message", equalTo(message));
        update(threading(messageThreading)).statusCode(400).body("message", equalTo(message));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\\tb", "  ", "a<b>,c", "日本語"})
    void displayName_acceptsWhatTheModelAllows(String name) {
        create(threading("{\"Status\":\"DISABLED\",\"ReplyToDisplayName\":\"" + name + "\"}")).statusCode(200);

        getConfigurationSet(SET)
                .body("TrackingOptions.MessageThreading.ReplyToDisplayName", equalTo(name.replace("\\t", "\t")));
    }

    @Test
    void createConfigurationSet_checksTheRuleSetBeforeTheDuplicateNameAndTheContactList() {
        create(threading(FULL)).statusCode(200);
        String foreign = threading(FULL.replace("us-east-1", "us-west-2"));

        create(foreign).statusCode(400).body("message", equalTo(OTHER_REGION));
        createWith(foreign, missingList()).statusCode(400).body("message", equalTo(OTHER_REGION));
    }

    @Test
    void createConfigurationSet_checksTheTagsLast() {
        String badTag = "\"Tags\":[{\"Key\":\"aws:x\",\"Value\":\"v\"}]";

        createWith(threading("{\"Status\":\"ENABLED\"}"), badTag).statusCode(400)
                .body("message", equalTo(NO_RULE_SET));
        createWith(threading(FULL), missingList() + "," + badTag).statusCode(404);
        createWith(threading(FULL), badTag).statusCode(400)
                .body("message", equalTo("Caller is an end user and not allowed to mutate system tags"));
        v2().when().get(SETS + "/" + SET).then().statusCode(404);

        create(threading(FULL)).statusCode(200);
        createWith(threading(FULL), badTag).statusCode(400).body("__type", equalTo("AlreadyExistsException"));
    }

    @Test
    void updateConfigurationSet_changesOnlyTheMembersItNames() {
        create(threading(FULL)).statusCode(200);

        update(threading("{\"Status\":\"DISABLED\",\"ReplyToLocalPartPrefix\":null,\"ReplyToDisplayName\":\"\"}"))
                .statusCode(200);

        getConfigurationSet(SET).body("TrackingOptions.MessageThreading", equalTo(Map.of("Status", "DISABLED",
                "ReplyToLocalPartPrefix", "support", "ReplyToDisplayName", "", "ReplyRuleSetArn", ARN)));

        update(threading("{\"Status\":\"ENABLED\"}")).statusCode(200);

        getConfigurationSet(SET).body("TrackingOptions.MessageThreading.Status", equalTo("ENABLED"));
    }

    @Test
    void updateConfigurationSet_addsMessageThreadingWithoutAStatus() {
        create(null).statusCode(200);

        update(threading("{}")).statusCode(200);
        getConfigurationSet(SET).body("TrackingOptions.MessageThreading", equalTo(stored(null, null)));
        update(threading("{\"ReplyToLocalPartPrefix\":\"a\"}")).statusCode(200);
        update(threading("{\"Status\":\"ENABLED\"}")).statusCode(400).body("message", equalTo(NO_RULE_SET));

        getConfigurationSet(SET).body("TrackingOptions.MessageThreading", equalTo(stored(null, "a")));
    }

    @Test
    void updateConfigurationSet_appliesTheHttpsPolicyAndKeepsAnOmittedOne() {
        create(threading(FULL)).statusCode(200);

        update("{\"HttpsPolicy\":\"REQUIRE\",\"MessageThreading\":{}}").statusCode(200);
        update(threading("{\"ReplyToDisplayName\":\"Other\"}")).statusCode(200);

        getConfigurationSet(SET).body("TrackingOptions.HttpsPolicy", equalTo("REQUIRE"))
                .body("TrackingOptions.MessageThreading.ReplyToDisplayName", equalTo("Other"));
    }

    @Test
    void updateConfigurationSet_changesTheRedirectDomainAndKeepsMessageThreading() {
        SesDomainIdentityTestHelper.createVerified(DOMAIN, SesV2Requests.AUTH);
        create(threading(FULL)).statusCode(200);

        update("{\"CustomRedirectDomain\":\"" + DOMAIN + "\"}").statusCode(200);

        getConfigurationSet(SET).body("TrackingOptions.CustomRedirectDomain", equalTo(DOMAIN))
                .body("TrackingOptions.MessageThreading", equalTo(STORED));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"MessageThreading\":null}", "{\"HttpsPolicy\":\"REQUIRE\"}"})
    void updateConfigurationSet_withNeitherADomainNorMessageThreading_isRefused(String trackingOptions) {
        create(threading(FULL)).statusCode(200);

        update(trackingOptions).statusCode(400).body("message", equalTo(NEITHER));
    }

    @Test
    void updateConfigurationSet_nullTrackingOptions_changesNothing() {
        create(threading(FULL)).statusCode(200);

        update("null").statusCode(200);

        getConfigurationSet(SET).body("TrackingOptions.MessageThreading", equalTo(STORED));
    }

    @Test
    void updateConfigurationSet_checksTheRuleSetThenTheSet() {
        update(threading(FULL.replace("us-east-1", "us-west-2"))).statusCode(400)
                .body("message", equalTo(OTHER_REGION));
        update(threading(FULL)).statusCode(404).body("__type", equalTo("NotFoundException"));
    }

    @Test
    void updateConfigurationSet_storesNothingWhenTheContactListIsRefused() {
        create(threading(FULL)).statusCode(200);

        post(UPDATE, "{\"ConfigurationSetName\":\"" + SET + "\",\"TrackingOptions\":"
                + threading("{\"ReplyToDisplayName\":\"Other\"}") + "," + missingList() + "}").statusCode(404);

        getConfigurationSet(SET).body("TrackingOptions.MessageThreading", equalTo(STORED));
    }

    // Probed with an empty body only; a redirect domain keeping MessageThreading is Floci's reading.
    @Test
    void putTrackingOptions_keepsMessageThreading() {
        SesDomainIdentityTestHelper.createVerified(DOMAIN, SesV2Requests.AUTH);
        create(threading(FULL)).statusCode(200);

        putTracking("{\"CustomRedirectDomain\":\"" + DOMAIN + "\",\"HttpsPolicy\":\"REQUIRE\","
                + "\"MessageThreading\":{\"Status\":\"DISABLED\"}}").statusCode(200);
        getConfigurationSet(SET).body("TrackingOptions.CustomRedirectDomain", equalTo(DOMAIN))
                .body("TrackingOptions.MessageThreading", equalTo(STORED));

        putTracking("{}").statusCode(200);
        getConfigurationSet(SET).body("TrackingOptions.CustomRedirectDomain", nullValue())
                .body("TrackingOptions.MessageThreading", equalTo(STORED));
        putTracking("{\"HttpsPolicy\":\"REQUIRE\"}").statusCode(400).body("message", equalTo(NO_DOMAIN));
    }

    // Unprobed: v1 has no MessageThreading, so Floci leaves it alone there as on the v2 PUT.
    @Test
    void v1TrackingOptions_keepMessageThreading() {
        SesDomainIdentityTestHelper.createVerified(DOMAIN, SesV2Requests.AUTH);
        create(threading(FULL)).statusCode(200);

        v1("CreateConfigurationSetTrackingOptions");
        getConfigurationSet(SET).body("TrackingOptions.CustomRedirectDomain", equalTo(DOMAIN))
                .body("TrackingOptions.MessageThreading", equalTo(STORED));
        v1("DeleteConfigurationSetTrackingOptions");
        getConfigurationSet(SET).body("TrackingOptions.CustomRedirectDomain", nullValue())
                .body("TrackingOptions.MessageThreading", equalTo(STORED));
    }

    // Unprobed: an empty domain beside MessageThreading counts as no tracking options in v1.
    @Test
    void v1DescribeConfigurationSet_leavesOutAnEmptyRedirectDomain() {
        create("{\"CustomRedirectDomain\":\"\",\"MessageThreading\":" + FULL + "}").statusCode(200);

        SesV1Requests.query("DescribeConfigurationSet").formParam("ConfigurationSetName", SET)
                .formParam("ConfigurationSetAttributeNames.member.1", "trackingOptions")
                .when().post("/").then().statusCode(200).body(not(containsString("<TrackingOptions>")));
    }

    private static void v1(String action) {
        SesV1Requests.query(action).formParam("ConfigurationSetName", SET)
                .formParam("TrackingOptions.CustomRedirectDomain", DOMAIN)
                .when().post("/").then().statusCode(200);
    }

    private static ValidatableResponse create(String trackingOptions) {
        return post(SETS, "{\"ConfigurationSetName\":\"" + SET + "\",\"TrackingOptions\":" + trackingOptions + "}");
    }

    private static ValidatableResponse createWith(String trackingOptions, String otherMembers) {
        return post(SETS, "{\"ConfigurationSetName\":\"" + SET + "\",\"TrackingOptions\":" + trackingOptions
                + "," + otherMembers + "}");
    }

    private static ValidatableResponse update(String trackingOptions) {
        return post(UPDATE, "{\"ConfigurationSetName\":\"" + SET + "\",\"TrackingOptions\":" + trackingOptions + "}");
    }

    private static ValidatableResponse putTracking(String body) {
        return v2().body(body).when().put(SETS + "/" + SET + "/tracking-options").then();
    }

    /** What a read returns when the display name and the rule set are unset: every member, null included. */
    private static Map<String, String> stored(String status, String prefix) {
        Map<String, String> members = new HashMap<>();
        members.put("Status", status);
        members.put("ReplyToLocalPartPrefix", prefix);
        members.put("ReplyToDisplayName", null);
        members.put("ReplyRuleSetArn", null);
        return members;
    }

    private static String threading(String messageThreading) {
        return "{\"MessageThreading\":" + messageThreading + "}";
    }

    private static String missingList() {
        return "\"ContactListOptions\":{\"ListManagementOptions\":{\"ContactListName\":\"threading-none\"}}";
    }
}
