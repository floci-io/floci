package io.floci.aws.services.detective;

import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class DetectiveIntegrationTest {
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=AKID/20260904/us-east-1/detective/aws4_request";

    /** A Region of its own, so the graph the organization test leaves behind is not this one. */
    private static final String OTHER_REGION =
            "AWS4-HMAC-SHA256 Credential=AKID/20260904/eu-west-1/detective/aws4_request";

    @Inject
    OrganizationsService organizationsService;

    private boolean createdOrganization;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /**
     * Organizations state is shared by every test in the JVM and keyed by the management account,
     * so an organization left behind here makes the next class that creates one under
     * {@code 000000000000} (e.g. {@code OrganizationsIntegrationTest}) fail with
     * AlreadyInOrganizationException.
     */
    @AfterEach
    void deleteTheOrganizationThisTestCreated() {
        if (createdOrganization) {
            organizationsService.deleteOrganization("000000000000");
        }
    }

    @Test
    void organizationGraphAndMemberLifecycleMatchesAwsContract() {
        organizationsService.createOrganization("000000000000", "ALL");
        createdOrganization = true;
        String enableBody = post("/orgs/enableAdminAccount", "{\"AccountId\":\"000000000000\"}")
                .statusCode(200).extract().asString();
        assertTrue(enableBody.isEmpty());

        String graphArn = post("/graphs/list", "{\"MaxResults\":200}")
                .statusCode(200)
                .body("GraphList", hasSize(1))
                .extract().path("GraphList[0].Arn");

        String updateBody = post("/orgs/updateOrganizationConfiguration",
                "{\"GraphArn\":\"" + graphArn + "\",\"AutoEnable\":true}")
                .statusCode(200).extract().asString();
        assertTrue(updateBody.isEmpty());
        post("/orgs/updateOrganizationConfiguration", "{\"GraphArn\":\"" + graphArn + "\"}")
                .statusCode(200);
        post("/orgs/describeOrganizationConfiguration", "{\"GraphArn\":\"" + graphArn + "\"}")
                .statusCode(200).body("AutoEnable", equalTo(true));

        post("/graph/members", "{\"GraphArn\":\"" + graphArn
                + "\",\"Accounts\":[{\"AccountId\":\"444444444444\"},{\"AccountId\":\"bad\"}]}")
                .statusCode(400).body("__type", equalTo("ValidationException"));
        post("/graph/members/list", "{\"GraphArn\":\"" + graphArn + "\"}")
                .statusCode(200).body("MemberDetails", hasSize(0));

        String create = "{\"GraphArn\":\"" + graphArn
                + "\",\"Accounts\":[{\"AccountId\":\"111111111111\"}]}";
        post("/graph/members", create)
                .statusCode(200)
                .body("Members[0].Status", equalTo("ACCEPTED_BUT_DISABLED"))
                .body("UnprocessedAccounts", hasSize(0));
        post("/graph/members", create)
                .statusCode(200)
                .body("Members", hasSize(0))
                .body("UnprocessedAccounts[0].AccountId", equalTo("111111111111"));

        String monitoringBody = post("/graph/member/monitoringstate",
                "{\"GraphArn\":\"" + graphArn + "\",\"AccountId\":\"111111111111\"}")
                .statusCode(200).extract().asString();
        assertTrue(monitoringBody.isEmpty());
        post("/graph/members/list", "{\"GraphArn\":\"" + graphArn + "\",\"MaxResults\":200}")
                .statusCode(200).body("MemberDetails[0].Status", equalTo("ENABLED"));
    }

    @Test
    void graphAndItsTagsLifecycle() {
        String arn = create("{\"Tags\":{\"team\":\"floci\"}}");
        try {
            assertEquals(arn, create("{}"));
            send(OTHER_REGION, "/graphs/list", "{}").statusCode(200)
                    .body("GraphList.Arn", equalTo(List.of(arn)))
                    .body("GraphList[0].CreatedTime", matchesPattern("\\d{4}-\\d\\d-\\d\\dT[\\d:]{8}\\.\\d{3}Z"))
                    .body("$", hasKey("NextToken")).body("NextToken", nullValue());

            send(OTHER_REGION, "/tags/" + arn, "{\"Tags\":{\"env\":\"dev\"}}").statusCode(204);
            tags(arn).body("Tags", equalTo(Map.of("team", "floci", "env", "dev")));
            signed(OTHER_REGION).when().delete("/tags/" + arn + "?tagKeys=team&tagKeys=missing").then().statusCode(204);
            tags(arn).body("Tags", equalTo(Map.of("env", "dev")));

            send(OTHER_REGION, "/tags/" + arn, "{\"Tags\":{\"AWS:reserved\":\"v\"}}").statusCode(400)
                    .body("__type", equalTo("BadRequestException"))
                    .body("message", equalTo("Invalid tag key. Customers cannot set tag keys starting with aws: "
                            + "(case insensitive)"));
            send(OTHER_REGION, "/tags/" + arn, "{\"Tags\":{\"a key\":\"v\"}}").statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("TagResourceRequest.Tags.key did not match the pattern."));
            send(OTHER_REGION, "/tags/" + arn, "{}").statusCode(400)
                    .body("message", equalTo("TagResourceRequest.Tags must not be null."));
            send(OTHER_REGION, "/tags/" + arn, "[]").statusCode(400)
                    .body("__type", equalTo("SerializationException"));
            signed(OTHER_REGION).when().delete("/tags/" + arn).then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
            tags(arn).body("Tags", equalTo(Map.of("env", "dev")));
        } finally {
            assertTrue(send(OTHER_REGION, "/graph/removal", graph(arn)).statusCode(200).extract().asString().isEmpty());
        }
        send(OTHER_REGION, "/graphs/list", "{}").statusCode(200).body("GraphList", hasSize(0));
        send(OTHER_REGION, "/graph/removal", graph(arn)).statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("$", hasKey("message")).body("message", nullValue());
        send(OTHER_REGION, "/graph/members/list", graph(arn)).statusCode(404)
                .body("message", equalTo("Graph not found"));
        signed(OTHER_REGION).when().get("/tags/" + arn).then().statusCode(404);
    }

    @Test
    void aMalformedGraphRequestIsRefused() {
        send(OTHER_REGION, "/graph", "{\"Tags\":{}}").statusCode(400)
                .body("message", equalTo("CreateGraphRequest.Tags must have between 1 and 50 members."));
        send(OTHER_REGION, "/graph", "{\"Tags\":{\"k\":1}}").statusCode(400)
                .body("__type", equalTo("SerializationException"));
        send(OTHER_REGION, "/graph/removal", graph("not-an-arn")).statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("DeleteGraphRequest.GraphArn did not match the pattern."));
        send(OTHER_REGION, "/graph/removal", "{}").statusCode(400)
                .body("message", equalTo("DeleteGraphRequest.GraphArn must not be null."));
        send(OTHER_REGION, "/graphs/list", "{}").statusCode(200).body("GraphList", hasSize(0));
    }

    @Test
    void invalidAdminAccountIdReturnsValidationError() {
        post("/orgs/enableAdminAccount", "{\"AccountId\":\"bad\"}")
                .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    private static String create(String body) {
        return send(OTHER_REGION, "/graph", body).statusCode(200).extract().path("GraphArn");
    }

    private static String graph(String arn) {
        return "{\"GraphArn\":\"" + arn + "\"}";
    }

    private static ValidatableResponse tags(String arn) {
        return signed(OTHER_REGION).when().get("/tags/" + arn).then().statusCode(200);
    }

    private static ValidatableResponse post(String path, String body) {
        return send(AUTH, path, body);
    }

    private static ValidatableResponse send(String authorization, String path, String body) {
        return signed(authorization).contentType("application/json").body(body).post(path).then();
    }

    private static RequestSpecification signed(String authorization) {
        return given().header("Authorization", authorization);
    }
}
