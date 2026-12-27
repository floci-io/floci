package io.floci.aws.services.oam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class OamIntegrationTest {

    private static final String MONITORING =
            "AWS4-HMAC-SHA256 Credential=111111111111/20260911/us-east-1/oam/aws4_request";
    private static final String SOURCE =
            "AWS4-HMAC-SHA256 Credential=222222222222/20260911/us-east-1/oam/aws4_request";

    private static final String ORGANIZATION_OWNER = "616161616717";

    private final OrganizationsFixture organizations = new OrganizationsFixture();
    /** Each link a test made by {@link #createLink}, with who made it, and each sink it made by {@link #createSink}. */
    private final Map<String, String> links = new LinkedHashMap<>();
    private final List<String> sinks = new ArrayList<>();

    @AfterEach
    void removeLinksSinksAndOrganizations() {
        links.forEach((link, authorization) -> delete("/DeleteLink", authorization, link));
        sinks.forEach(sink -> delete("/DeleteSink", MONITORING, sink));
        organizations.cleanup();
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void sinkLinkLifecycleWorksAcrossAccounts() {
        String sinkArn = given()
                .header("Authorization", MONITORING)
                .contentType("application/json")
                .body("{\"Name\":\"central-observability\"}")
            .when().post("/CreateSink")
            .then().statusCode(200)
                .body("Name", equalTo("central-observability"))
                .body("Arn", startsWith("arn:aws:oam:us-east-1:111111111111:sink/"))
                .extract().path("Arn");

        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::222222222222:root\"},"
                + "\"Action\":[\"oam:CreateLink\",\"oam:UpdateLink\"],\"Resource\":\"" + sinkArn + "\","
                + "\"Condition\":{\"ForAllValues:StringEquals\":{\"oam:ResourceTypes\":["
                + "\"AWS::CloudWatch::Metric\",\"AWS::Logs::LogGroup\"]}}}]}";

        given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("SinkIdentifier", sinkArn, "Policy", policy))
            .when().post("/PutSinkPolicy")
            .then().statusCode(200).body("SinkArn", equalTo(sinkArn));

        String linkArn = given().header("Authorization", SOURCE).contentType("application/json")
                .body(Map.of(
                        "SinkIdentifier", sinkArn,
                        "LabelTemplate", "source-account",
                        "ResourceTypes", List.of("AWS::CloudWatch::Metric")))
            .when().post("/CreateLink")
            .then().statusCode(200)
                .body("SinkArn", equalTo(sinkArn))
                .body("ResourceTypes", contains("AWS::CloudWatch::Metric"))
                .extract().path("Arn");

        given().header("Authorization", SOURCE).contentType("application/json").body("{}")
            .when().post("/ListLinks")
            .then().statusCode(200).body("Items.Arn", contains(linkArn));

        given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("SinkIdentifier", sinkArn))
            .when().post("/ListAttachedLinks")
            .then().statusCode(200).body("Items.LinkArn", contains(linkArn));

        given().header("Authorization", SOURCE).contentType("application/json")
                .body(Map.of(
                        "Identifier", linkArn,
                        "ResourceTypes", List.of("AWS::CloudWatch::Metric", "AWS::Logs::LogGroup"),
                        "LinkConfiguration", Map.of(
                                "MetricConfiguration", Map.of("Filter", "Namespace LIKE 'AWS/%'"))))
            .when().post("/UpdateLink")
            .then().statusCode(200)
                .body("ResourceTypes.size()", equalTo(2))
                .body("LinkConfiguration.MetricConfiguration.Filter", equalTo("Namespace LIKE 'AWS/%'"));

        given().header("Authorization", SOURCE).contentType("application/json")
                .body(Map.of("Identifier", linkArn))
            .when().post("/DeleteLink")
            .then().statusCode(200);

        given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("Identifier", sinkArn))
            .when().post("/DeleteSink")
            .then().statusCode(200);
    }

    @Test
    void sinkPolicyRejectsUnauthorizedSourceAccount() {
        String sinkArn = given().header("Authorization", MONITORING).contentType("application/json")
                .body("{\"Name\":\"policy-test\"}")
            .when().post("/CreateSink")
            .then().statusCode(200).extract().path("Arn");

        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::333333333333:root\"},"
                + "\"Action\":\"oam:CreateLink\",\"Resource\":\"*\"}]}";
        given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("SinkIdentifier", sinkArn, "Policy", policy))
            .when().post("/PutSinkPolicy")
            .then().statusCode(200);

        given().header("Authorization", SOURCE).contentType("application/json")
                .body(Map.of(
                        "SinkIdentifier", sinkArn,
                        "LabelTemplate", "denied",
                        "ResourceTypes", List.of("AWS::CloudWatch::Metric")))
            .when().post("/CreateLink")
            .then().statusCode(400).body("__type", containsString("InvalidParameterException"));

        given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("Identifier", sinkArn))
            .when().post("/DeleteSink")
            .then().statusCode(200);
    }
    @Test
    void aPolicyNamingAnOrganizationAllowsItsAccountsAlone() {
        // PutSinkPolicy's example "Permission for all accounts in an organization".
        String organization = organizations.request(ORGANIZATION_OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200).extract().path("Organization.Id");
        String member = organizations.createAccount(ORGANIZATION_OWNER, "oam-source@example.com", "source");
        String sinkArn = createSink("org-policy-test");
        putSinkPolicy(sinkArn, "\"StringEquals\":{\"aws:PrincipalOrgID\":\"" + organization + "\"}");

        createLink(SOURCE, sinkArn, "AWS::CloudWatch::Metric")
                .statusCode(400).body("__type", containsString("InvalidParameterException"));
        createLink(auth(member), sinkArn, "AWS::CloudWatch::Metric").statusCode(200);
    }

    @Test
    void aPolicyIsReadWithTheTagsTheLinkIsCreatedWith() {
        String sinkArn = createSink("tag-policy-test");
        putSinkPolicy(sinkArn, "\"StringEquals\":{\"aws:RequestTag/team\":\"observability\"},"
                + "\"ForAllValues:StringEquals\":{\"aws:TagKeys\":[\"team\"]}");

        createLink(SOURCE, sinkArn, "AWS::CloudWatch::Metric").statusCode(400);
        createLink(SOURCE, sinkArn, "AWS::CloudWatch::Metric", Map.of("team", "other")).statusCode(400);
        createLink(SOURCE, sinkArn, "AWS::CloudWatch::Metric", Map.of("team", "observability", "owner", "x"))
                .statusCode(400).body("__type", containsString("InvalidParameterException"));
        createLink(SOURCE, sinkArn, "AWS::CloudWatch::Metric", Map.of("team", "observability")).statusCode(200);
    }

    @Test
    void aPolicyIsReadWithTheRegionOfTheRequest() {
        String sinkArn = createSink("region-policy-test");
        putSinkPolicy(sinkArn, "\"StringEquals\":{\"aws:RequestedRegion\":\"us-east-1\"}");
        String linkArn = createLink(SOURCE, sinkArn, "AWS::CloudWatch::Metric").statusCode(200).extract().path("Arn");

        updateLink(SOURCE.replace("us-east-1", "us-west-2"), linkArn, "AWS::Logs::LogGroup")
                .statusCode(400).body("__type", containsString("InvalidParameterException"));
        updateLink(SOURCE, linkArn, "AWS::Logs::LogGroup").statusCode(200);
    }

    @Test
    void aPolicyIsReadWithTheRequestedTypesAndTheAddressTheRequestCameFrom() {
        String sinkArn = createSink("condition-policy-test");
        putSinkPolicy(sinkArn, "\"IpAddress\":{\"aws:SourceIp\":\"198.51.100.0/24\"}");
        createLink(SOURCE, sinkArn, "AWS::CloudWatch::Metric").statusCode(400);

        putSinkPolicy(sinkArn, "\"IpAddress\":{\"aws:SourceIp\":[\"127.0.0.1/32\",\"::1/128\"]},"
                + "\"ForAllValues:StringEquals\":{\"oam:ResourceTypes\":[\"AWS::CloudWatch::Metric\"]}");
        createLink(SOURCE, sinkArn, "AWS::Logs::LogGroup").statusCode(400);
        String linkArn = createLink(SOURCE, sinkArn, "AWS::CloudWatch::Metric")
                .statusCode(200).extract().path("Arn");
        updateLink(SOURCE, linkArn, "AWS::CloudWatch::Metric", "AWS::Logs::LogGroup")
                .statusCode(400).body("__type", containsString("InvalidParameterException"));
    }

    @Test
    void explicitDenyOverridesMatchingAllow() {
        String sinkArn = given().header("Authorization", MONITORING).contentType("application/json")
                .body("{\"Name\":\"explicit-deny-test\"}")
            .when().post("/CreateSink")
            .then().statusCode(200).extract().path("Arn");

        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"oam:CreateLink\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Principal\":{\"AWS\":\"arn:aws:iam::222222222222:root\"},"
                + "\"Action\":\"oam:CreateLink\",\"Resource\":\"*\"}]}";
        given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("SinkIdentifier", sinkArn, "Policy", policy))
            .when().post("/PutSinkPolicy").then().statusCode(200);

        given().header("Authorization", SOURCE).contentType("application/json")
                .body(Map.of("SinkIdentifier", sinkArn, "LabelTemplate", "source",
                        "ResourceTypes", List.of("AWS::CloudWatch::Metric")))
            .when().post("/CreateLink")
            .then().statusCode(400).body("__type", containsString("InvalidParameterException"));

        given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("Identifier", sinkArn))
            .when().post("/DeleteSink").then().statusCode(200);
    }

    private String createSink(String name) {
        String arn = given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("Name", name))
            .when().post("/CreateSink")
            .then().statusCode(200).extract().path("Arn");
        sinks.add(arn);
        return arn;
    }

    /** A policy allowing every account to link to the sink under {@code condition}. */
    private static void putSinkPolicy(String sinkArn, String condition) {
        given().header("Authorization", MONITORING).contentType("application/json")
                .body(Map.of("SinkIdentifier", sinkArn, "Policy",
                        "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\","
                                + "\"Action\":[\"oam:CreateLink\",\"oam:UpdateLink\"],\"Resource\":\"*\","
                                + "\"Condition\":{" + condition + "}}]}"))
            .when().post("/PutSinkPolicy").then().statusCode(200);
    }

    private ValidatableResponse createLink(String authorization, String sinkArn, String resourceType) {
        return createLink(authorization, sinkArn, resourceType, Map.of());
    }

    private ValidatableResponse createLink(String authorization, String sinkArn, String resourceType,
                                           Map<String, String> tags) {
        ValidatableResponse created = given().header("Authorization", authorization).contentType("application/json")
                .body(Map.of("SinkIdentifier", sinkArn, "LabelTemplate", "source",
                        "ResourceTypes", List.of(resourceType), "Tags", tags))
            .when().post("/CreateLink").then();
        if (created.extract().statusCode() == 200) {
            links.put(created.extract().path("Arn"), authorization);
        }
        return created;
    }

    private static ValidatableResponse updateLink(String authorization, String linkArn, String... resourceTypes) {
        return given().header("Authorization", authorization).contentType("application/json")
                .body(Map.of("Identifier", linkArn, "ResourceTypes", List.of(resourceTypes)))
            .when().post("/UpdateLink").then();
    }

    private static void delete(String path, String authorization, String arn) {
        given().header("Authorization", authorization).contentType("application/json")
                .body(Map.of("Identifier", arn))
            .when().post(path).then().statusCode(200);
    }

    private static String auth(String account) {
        return EnforcementFixtures.auth(account, "oam");
    }
}
