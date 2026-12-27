package io.floci.aws.services.aps;

import io.floci.aws.testing.LogsRequests;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class ApsControllerIntegrationTest {

    /** No Cortex starts: namespaces and definitions are stored as without Docker. */
    @InjectMock
    CortexAdminClient cortex;

    /** The workspaces the test created, deleted after it, as an account's workspaces in a Region are counted. */
    private final List<String> created = new ArrayList<>();

    // Region comes from the SigV4 credential scope; requests without the header use the default us-east-1.
    private static String auth(String region) {
        return "AWS4-HMAC-SHA256 Credential=AKID/20260827/" + region
                + "/aps/aws4_request, SignedHeaders=host, Signature=abc";
    }

    @AfterEach
    void deleteCreatedWorkspaces() {
        created.forEach(workspaceId -> ApsSignedRequests.deleteWorkspace(auth("us-east-1"), workspaceId));
    }

    private String createWorkspace(String alias) {
        String workspaceId = given()
            .contentType("application/json")
            .body("""
                {"alias": "%s", "tags": {"team": "devops"}, "clientToken": "%s"}
                """.formatted(alias, UUID.randomUUID()))
        .when()
            .post("/workspaces")
        .then()
            .statusCode(202)
            .body("workspaceId", startsWith("ws-"))
            .body("arn", containsString(":workspace/ws-"))
            .body("status.statusCode", equalTo("ACTIVE"))
            .body("tags.team", equalTo("devops"))
            .extract().path("workspaceId");
        created.add(workspaceId);
        return workspaceId;
    }

    @Test
    void workspaceLifecycleRoundTrip() {
        String workspaceId = createWorkspace("lifecycle-test");

        given()
        .when()
            .get("/workspaces/{workspaceId}", workspaceId)
        .then()
            .statusCode(200)
            .body("workspace.workspaceId", equalTo(workspaceId))
            .body("workspace.alias", equalTo("lifecycle-test"))
            .body("workspace.status.statusCode", equalTo("ACTIVE"))
            // The default endpoint strategy names Floci's own aps-workspaces host, on the base URL's port.
            .body("workspace.prometheusEndpoint", equalTo("http://aps-workspaces.us-east-1.localhost.floci.io:4566"
                    + "/workspaces/" + workspaceId + "/"))
            // Epoch-seconds number, not an ISO string: restJson1 timestamps with no
            // timestampFormat trait fail SDK deserialization as strings.
            .body("workspace.createdAt", notNullValue())
            .body("workspace.tags.team", equalTo("devops"));

        given()
        .when()
            .get("/workspaces")
        .then()
            .statusCode(200)
            .body("workspaces.workspaceId", hasItem(workspaceId))
            // The WorkspaceSummary shape never carries prometheusEndpoint.
            .body("workspaces.find { it.workspaceId == '" + workspaceId + "' }.prometheusEndpoint",
                    equalTo(null));

        // The model documents "an HTTP 202 response with an empty HTTP body" for the delete.
        given()
        .when()
            .delete("/workspaces/{workspaceId}", workspaceId)
        .then()
            .statusCode(202)
            .body(is(emptyString()));

        // The terraform/pulumi provider's delete waiter matches the typed error via the
        // X-Amzn-Errortype header; assert the wire contract, not just the status.
        given()
        .when()
            .get("/workspaces/{workspaceId}", workspaceId)
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void listWorkspacesFiltersByAliasPrefix() {
        String matching = createWorkspace("prefix-match-a");
        createWorkspace("other-alias");

        given()
        .when()
            .get("/workspaces?alias=prefix-match")
        .then()
            .statusCode(200)
            .body("workspaces.workspaceId", hasItem(matching))
            .body("workspaces.alias", not(hasItem("other-alias")));
    }

    @Test
    void listWorkspacesRejectsZeroMaxResults() {
        given()
        .when()
            .get("/workspaces?maxResults=0")
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", equalTo("ValidationException"))
            .body("reason", equalTo("FIELD_VALIDATION_FAILED"))
            .body("fieldList[0].name", equalTo("maxResults"));
    }

    @Test
    void updateWorkspaceAliasReturns204AndPersists() {
        String workspaceId = createWorkspace("alias-before");

        given()
            .contentType("application/json")
            .body("{\"alias\": \"alias-after\"}")
        .when()
            .post("/workspaces/{workspaceId}/alias", workspaceId)
        .then()
            .statusCode(204);

        given()
        .when()
            .get("/workspaces/{workspaceId}", workspaceId)
        .then()
            .statusCode(200)
            .body("workspace.alias", equalTo("alias-after"));
    }

    @Test
    void workspacesAreIsolatedBetweenRegions() {
        String workspaceId = createWorkspace("region-isolation-test");

        // The same workspace id does not exist when the request is signed for another region.
        given()
            .header("Authorization", auth("eu-west-1"))
        .when()
            .get("/workspaces/{workspaceId}", workspaceId)
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));

        given()
            .header("Authorization", auth("eu-west-1"))
        .when()
            .get("/workspaces")
        .then()
            .statusCode(200)
            .body("workspaces.workspaceId", not(hasItem(workspaceId)));

        given()
            .header("Authorization", auth("eu-west-1"))
        .when()
            .delete("/workspaces/{workspaceId}", workspaceId)
        .then()
            .statusCode(404);

        // Still present in its own region after the cross-region delete attempt.
        given()
        .when()
            .get("/workspaces/{workspaceId}", workspaceId)
        .then()
            .statusCode(200);
    }

    @Test
    void deleteWorkspaceUnknownIdReturns404() {
        given()
        .when()
            .delete("/workspaces/{workspaceId}", "ws-missing")
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void tagsRoundTripThroughSharedTagsDispatcher() {
        String workspaceId = createWorkspace("tags-test");
        String arn = given()
            .when().get("/workspaces/{workspaceId}", workspaceId)
            .then().statusCode(200)
            .extract().path("workspace.arn");

        given()
        .when()
            .get("/tags/{arn}", arn)
        .then()
            .statusCode(200)
            .body("tags.team", equalTo("devops"));

        // AMP defines TagResource/UntagResource with 200 responses, not the dispatcher's
        // default 204.
        given()
            .contentType("application/json")
            .body("{\"tags\": {\"env\": \"test\"}}")
        .when()
            .post("/tags/{arn}", arn)
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/tags/{arn}", arn)
        .then()
            .statusCode(200)
            .body("tags.team", equalTo("devops"))
            .body("tags.env", equalTo("test"));

        given()
        .when()
            .delete("/tags/{arn}?tagKeys=team", arn)
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/tags/{arn}", arn)
        .then()
            .statusCode(200)
            .body("tags.env", equalTo("test"))
            .body("tags", not(Matchers.hasKey("team")));
    }

    private static final String RULES = Base64.getEncoder().encodeToString(
            "groups:\n- name: alerts\n  rules: []\n".getBytes(StandardCharsets.UTF_8));

    @Test
    void ruleGroupsNamespaceLifecycleRoundTrip() {
        String workspaceId = createWorkspace("rules-lifecycle");

        String arn = given()
            .contentType("application/json")
            .body("""
                {"name": "alerts", "data": "%s", "tags": {"team": "devops"}, "clientToken": "token-123"}
                """.formatted(RULES))
        .when()
            .post("/workspaces/{workspaceId}/rulegroupsnamespaces", workspaceId)
        .then()
            .statusCode(202)
            .body("name", equalTo("alerts"))
            .body("arn", containsString(":rulegroupsnamespace/" + workspaceId + "/alerts"))
            .body("status.statusCode", equalTo("ACTIVE"))
            .body("tags.team", equalTo("devops"))
            .extract().path("arn");

        given()
        .when()
            .get("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}", workspaceId, "alerts")
        .then()
            .statusCode(200)
            .body("ruleGroupsNamespace.name", equalTo("alerts"))
            .body("ruleGroupsNamespace.arn", equalTo(arn))
            .body("ruleGroupsNamespace.status.statusCode", equalTo("ACTIVE"))
            .body("ruleGroupsNamespace.data", equalTo(RULES))
            .body("ruleGroupsNamespace.createdAt", notNullValue())
            .body("ruleGroupsNamespace.modifiedAt", notNullValue());

        given()
        .when()
            .get("/workspaces/{workspaceId}/rulegroupsnamespaces", workspaceId)
        .then()
            .statusCode(200)
            .body("ruleGroupsNamespaces.name", hasItem("alerts"))
            .body("ruleGroupsNamespaces.find { it.name == 'alerts' }.data", equalTo(null));

        String updated = Base64.getEncoder().encodeToString(
                "groups:\n- name: updated\n  rules: []\n".getBytes(StandardCharsets.UTF_8));
        given()
            .contentType("application/json")
            .body("{\"data\": \"%s\"}".formatted(updated))
        .when()
            .put("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}", workspaceId, "alerts")
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("ACTIVE"));

        given()
        .when()
            .get("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}", workspaceId, "alerts")
        .then()
            .statusCode(200)
            .body("ruleGroupsNamespace.data", equalTo(updated));

        given()
        .when()
            .delete("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}", workspaceId, "alerts")
        .then()
            .statusCode(202)
            .body(is(emptyString()));

        given()
        .when()
            .get("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}", workspaceId, "alerts")
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void createRuleGroupsNamespaceRejectsDuplicateNameWithConflict() {
        String workspaceId = createWorkspace("rules-duplicate");
        String body = """
            {"name": "alerts", "data": "%s"}
            """.formatted(RULES);

        given().contentType("application/json").body(body)
            .when().post("/workspaces/{workspaceId}/rulegroupsnamespaces", workspaceId)
            .then().statusCode(202);

        given().contentType("application/json").body(body)
        .when()
            .post("/workspaces/{workspaceId}/rulegroupsnamespaces", workspaceId)
        .then()
            .statusCode(409)
            .header("X-Amzn-Errortype", equalTo("ConflictException"));
    }

    @Test
    void ruleGroupsNamespaceRoutesRejectAnUnknownWorkspace() {
        given()
        .when()
            .get("/workspaces/{workspaceId}/rulegroupsnamespaces", "ws-missing")
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void deletingAWorkspaceDeletesItsRuleGroupsNamespaces() {
        String workspaceId = createWorkspace("rules-cascade");
        given()
            .contentType("application/json")
            .body("{\"name\": \"alerts\", \"data\": \"%s\"}".formatted(RULES))
            .when().post("/workspaces/{workspaceId}/rulegroupsnamespaces", workspaceId)
            .then().statusCode(202);

        given().when().delete("/workspaces/{workspaceId}", workspaceId).then().statusCode(202);

        given()
        .when()
            .get("/workspaces/{workspaceId}/rulegroupsnamespaces/{name}", workspaceId, "alerts")
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    // Catches: a token in a body or a query string not reaching the service, so a retry repeats its request: a put
    // undoing a later one, an alias set again, a delete of a deleted workspace answered 404.
    @Test
    void aRetryWithItsClientTokenAnswersWhatTheRequestDidAndChangesNothing() {
        String workspaceId = createWorkspace("retries");
        String path = "/workspaces/{workspaceId}/rulegroupsnamespaces/{name}";
        String updated = Base64.getEncoder().encodeToString(
                "groups:\n- name: updated\n  rules: []\n".getBytes(StandardCharsets.UTF_8));
        given().contentType("application/json").body("{\"name\": \"alerts\", \"data\": \"%s\"}".formatted(RULES))
            .when().post("/workspaces/{workspaceId}/rulegroupsnamespaces", workspaceId)
            .then().statusCode(202);
        String first = "{\"data\": \"%s\", \"clientToken\": \"put-1\"}".formatted(RULES);
        given().contentType("application/json").body(first)
            .when().put(path, workspaceId, "alerts").then().statusCode(202);
        given().contentType("application/json")
            .body("{\"data\": \"%s\", \"clientToken\": \"put-2\"}".formatted(updated))
            .when().put(path, workspaceId, "alerts").then().statusCode(202);

        given().contentType("application/json").body(first)
        .when().put(path, workspaceId, "alerts")
        .then()
            .statusCode(202)
            .body("arn", containsString(":rulegroupsnamespace/" + workspaceId + "/alerts"))
            .body("status.statusCode", equalTo("ACTIVE"));

        given().when().get(path, workspaceId, "alerts")
            .then().statusCode(200).body("ruleGroupsNamespace.data", equalTo(updated));
        given().contentType("application/json")
            .body("{\"data\": \"%s\", \"clientToken\": \"put-1\"}".formatted(updated))
        .when().put(path, workspaceId, "alerts")
        .then()
            .statusCode(409)
            .header("X-Amzn-Errortype", equalTo("ConflictException"));

        String alias = "/workspaces/{workspaceId}/alias";
        given().contentType("application/json").body("{\"alias\": \"second\", \"clientToken\": \"alias-1\"}")
            .when().post(alias, workspaceId).then().statusCode(204);
        given().contentType("application/json").body("{\"alias\": \"third\", \"clientToken\": \"alias-2\"}")
            .when().post(alias, workspaceId).then().statusCode(204);
        given().contentType("application/json").body("{\"alias\": \"second\", \"clientToken\": \"alias-1\"}")
            .when().post(alias, workspaceId).then().statusCode(204);
        given().when().get("/workspaces/{workspaceId}", workspaceId)
            .then().statusCode(200).body("workspace.alias", equalTo("third"));

        // A token of this workspace's own: a DeleteWorkspace receipt outlives the workspace, for its account's Region.
        String delete = "/workspaces/{workspaceId}?clientToken=delete-" + workspaceId;
        given().when().delete(delete, workspaceId)
            .then().statusCode(202);
        given().when().delete(delete, workspaceId)
            .then().statusCode(202).body(emptyString());
        given().when().get("/workspaces/{workspaceId}", workspaceId)
            .then().statusCode(404);
    }

    // Catches: a client token the controller does not hand on for a namespace's create or delete, the alert manager
    // definition's create, put or delete, or a workspace configuration update, so a retry is taken as a new request:
    // 409 for what its first try made, 404 for what it deleted, or a later update undone.
    @Test
    void aRetryOfEachOperationWithAClientTokenIsAnsweredAsItsFirstTry() {
        String workspaceId = createWorkspace("token-paths");
        String namespaces = "/workspaces/{workspaceId}/rulegroupsnamespaces";
        String create = "{\"name\": \"alerts\", \"data\": \"%s\", \"clientToken\": \"create-1\"}".formatted(RULES);
        for (int attempt = 0; attempt < 2; attempt++) {
            given().contentType("application/json").body(create)
                .when().post(namespaces, workspaceId).then().statusCode(202);
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            given().when().delete(namespaces + "/{name}?clientToken=delete-1", workspaceId, "alerts")
                .then().statusCode(202);
        }
        given().when().get(namespaces + "/{name}", workspaceId, "alerts").then().statusCode(404);

        String definition = "/workspaces/{workspaceId}/alertmanager/definition";
        String pager = Base64.getEncoder().encodeToString(new String(Base64.getDecoder().decode(DEFINITION),
                StandardCharsets.UTF_8).replace("default", "pager").getBytes(StandardCharsets.UTF_8));
        String first = "{\"data\": \"%s\", \"clientToken\": \"create-1\"}".formatted(DEFINITION);
        for (int attempt = 0; attempt < 2; attempt++) {
            given().contentType("application/json").body(first)
                .when().post(definition, workspaceId).then().statusCode(202);
        }
        String toPager = "{\"data\": \"%s\", \"clientToken\": \"put-1\"}".formatted(pager);
        given().contentType("application/json").body(toPager)
            .when().put(definition, workspaceId).then().statusCode(202);
        given().contentType("application/json")
            .body("{\"data\": \"%s\", \"clientToken\": \"put-2\"}".formatted(DEFINITION))
            .when().put(definition, workspaceId).then().statusCode(202);
        given().contentType("application/json").body(toPager)
            .when().put(definition, workspaceId).then().statusCode(202);
        given().when().get(definition, workspaceId)
            .then().statusCode(200).body("alertManagerDefinition.data", equalTo(DEFINITION));
        for (int attempt = 0; attempt < 2; attempt++) {
            given().when().delete(definition + "?clientToken=delete-1", workspaceId)
                .then().statusCode(202);
        }
        given().when().get(definition, workspaceId).then().statusCode(404);

        String configuration = "/workspaces/{workspaceId}/configuration";
        String thirty = "{\"retentionPeriodInDays\": 30, \"clientToken\": \"update-1\"}";
        given().contentType("application/json").body(thirty)
            .when().patch(configuration, workspaceId).then().statusCode(202);
        given().contentType("application/json").body("{\"retentionPeriodInDays\": 60, \"clientToken\": \"update-2\"}")
            .when().patch(configuration, workspaceId).then().statusCode(202);
        given().contentType("application/json").body(thirty)
            .when().patch(configuration, workspaceId).then().statusCode(202);
        given().when().get(configuration, workspaceId)
            .then().statusCode(200).body("workspaceConfiguration.retentionPeriodInDays", equalTo(60));
    }

    @Test
    void ruleGroupsNamespaceTagsRoundTripThroughSharedTagsDispatcher() {
        String workspaceId = createWorkspace("rules-tags");
        String arn = given()
            .contentType("application/json")
            .body("{\"name\": \"alerts\", \"data\": \"%s\", \"tags\": {\"team\": \"devops\"}}".formatted(RULES))
            .when().post("/workspaces/{workspaceId}/rulegroupsnamespaces", workspaceId)
            .then().statusCode(202)
            .extract().path("arn");

        given()
            .contentType("application/json")
            .body("{\"tags\": {\"env\": \"test\"}}")
        .when()
            .post("/tags/{arn}", arn)
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/tags/{arn}", arn)
        .then()
            .statusCode(200)
            .body("tags.team", equalTo("devops"))
            .body("tags.env", equalTo("test"));
    }

    private static final String DEFINITION = Base64.getEncoder().encodeToString("""
            alertmanager_config: |
              route:
                receiver: default
              receivers:
                - name: default
                  sns_configs:
                    - topic_arn: arn:aws:sns:us-east-1:000000000000:alerts
                      sigv4:
                        region: us-east-1
            """.getBytes(StandardCharsets.UTF_8));

    @Test
    void alertManagerDefinitionLifecycleRoundTrip() {
        String workspaceId = createWorkspace("definition-lifecycle");
        String path = "/workspaces/{workspaceId}/alertmanager/definition";

        given().contentType("application/json").body("{\"data\": \"%s\"}".formatted(DEFINITION))
        .when().post(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("ACTIVE"));

        given().contentType("application/json").body("{\"data\": \"%s\"}".formatted(DEFINITION))
        .when().post(path, workspaceId)
        .then()
            .statusCode(409)
            .header("X-Amzn-Errortype", equalTo("ConflictException"));

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(200)
            .body("alertManagerDefinition.status.statusCode", equalTo("ACTIVE"))
            .body("alertManagerDefinition.data", equalTo(DEFINITION))
            .body("alertManagerDefinition.createdAt", notNullValue())
            .body("alertManagerDefinition.modifiedAt", notNullValue());

        given().contentType("application/json").body("{\"data\": \"%s\"}".formatted(DEFINITION))
        .when().put(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("ACTIVE"));

        given()
        .when().delete(path + "?clientToken=delete-1", workspaceId)
        .then()
            .statusCode(202)
            .body(emptyString());

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void anAlertManagerDefinitionWithAReceiverAmpDoesNotSupportIsRefused() {
        String workspaceId = createWorkspace("definition-webhook");
        String webhook = Base64.getEncoder().encodeToString("""
                alertmanager_config: |
                  route:
                    receiver: hook
                  receivers:
                    - name: hook
                      webhook_configs:
                        - url: http://example.com
                """.getBytes(StandardCharsets.UTF_8));

        given().contentType("application/json").body("{\"data\": \"%s\"}".formatted(webhook))
        .when().post("/workspaces/{workspaceId}/alertmanager/definition", workspaceId)
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", equalTo("ValidationException"));
    }

    @Test
    void workspaceConfigurationHasAmpsDefaultsAndIsUpdatedMemberByMember() {
        String workspaceId = createWorkspace("configuration");
        String path = "/workspaces/{workspaceId}/configuration";

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(200)
            .body("workspaceConfiguration.status.statusCode", equalTo("ACTIVE"))
            .body("workspaceConfiguration.retentionPeriodInDays", equalTo(150))
            .body("workspaceConfiguration.outOfOrderTimeWindowInSeconds", equalTo(60))
            .body("workspaceConfiguration.ruleQueryOffsetInSeconds", equalTo(60))
            .body("workspaceConfiguration.limitsPerLabelSet", Matchers.empty());

        given().contentType("application/json")
            .body("""
                {"limitsPerLabelSet": [{"limits": {"maxSeries": 1000}, "labelSet": {"team": "metrics"}},
                                       {"limits": {}, "labelSet": {}}],
                 "retentionPeriodInDays": 30, "clientToken": "update-1"}
                """)
        .when().patch(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("ACTIVE"));

        given().contentType("application/json").body("{\"outOfOrderTimeWindowInSeconds\": 300}")
        .when().patch(path, workspaceId)
        .then().statusCode(202);

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(200)
            .body("workspaceConfiguration.retentionPeriodInDays", equalTo(30))
            .body("workspaceConfiguration.outOfOrderTimeWindowInSeconds", equalTo(300))
            .body("workspaceConfiguration.ruleQueryOffsetInSeconds", equalTo(60))
            .body("workspaceConfiguration.limitsPerLabelSet[0].limits.maxSeries", equalTo(1000))
            .body("workspaceConfiguration.limitsPerLabelSet[0].labelSet.team", equalTo("metrics"))
            .body("workspaceConfiguration.limitsPerLabelSet[1].labelSet", equalTo(Map.of()));
    }

    // Catches: an entry of limitsPerLabelSet missing a member it requires refused as the list, not as that member.
    @Test
    void aLabelSetLimitMissingAMemberIsRefusedAsThatMember() {
        String workspaceId = createWorkspace("configuration-entry");

        Map.of("{\"limits\": {}}", "limitsPerLabelSet.labelSet", "{\"labelSet\": {}}", "limitsPerLabelSet.limits")
            .forEach((entry, field) -> given().contentType("application/json")
                .body("{\"limitsPerLabelSet\": [" + entry + "]}")
            .when().patch("/workspaces/{workspaceId}/configuration", workspaceId)
            .then()
                .statusCode(400)
                .header("X-Amzn-Errortype", equalTo("ValidationException"))
                .body("reason", equalTo("FIELD_VALIDATION_FAILED"))
                .body("fieldList[0].name", equalTo(field)));
    }

    @Test
    void aWorkspaceConfigurationPastAQuotaIsRefusedWithItsCode() {
        String workspaceId = createWorkspace("configuration-quota");

        given().contentType("application/json").body("{\"outOfOrderTimeWindowInSeconds\": 601}")
        .when().patch("/workspaces/{workspaceId}/configuration", workspaceId)
        .then()
            .statusCode(402)
            .header("X-Amzn-Errortype", equalTo("ServiceQuotaExceededException"))
            .body("quotaCode", equalTo("L-719BEE64"))
            .body("serviceCode", equalTo("aps"))
            .body("resourceId", equalTo(workspaceId));

        given().contentType("application/json").body("{}")
        .when().patch("/workspaces/{workspaceId}/configuration", workspaceId)
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", equalTo("ValidationException"));
    }

    @Test
    void tagResourceRejectsReservedAwsKeyPrefix() {
        String workspaceId = createWorkspace("aws-prefix-test");
        String arn = given()
            .when().get("/workspaces/{workspaceId}", workspaceId)
            .then().statusCode(200)
            .extract().path("workspace.arn");

        // The shared /tags route resolves the error-header protocol from the SigV4 credential
        // scope, so this request carries one the way a real SDK call would.
        given()
            .header("Authorization", auth("us-east-1"))
            .contentType("application/json")
            .body("{\"tags\": {\"aws:cloudformation:stack\": \"x\"}}")
        .when()
            .post("/tags/{arn}", arn)
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", equalTo("ValidationException"));
    }

    private static String createLogGroup(String name) {
        LogsRequests.logs("CreateLogGroup", "{\"logGroupName\":\"" + name + "\"}").then().statusCode(200);
        return "arn:aws:logs:us-east-1:000000000000:log-group:" + name + ":*";
    }

    @Test
    void loggingConfigurationLifecycleRoundTrip() {
        String workspaceId = createWorkspace("logging-lifecycle");
        String logGroupArn = createLogGroup("/aws/vendedlogs/amp-" + workspaceId);
        String path = "/workspaces/{workspaceId}/logging";

        given().contentType("application/json")
            .body("{\"logGroupArn\": \"%s\", \"clientToken\": \"create-1\"}".formatted(logGroupArn))
        .when().post(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("ACTIVE"))
            .body("status.statusReason", nullValue());

        given().contentType("application/json")
            .body("{\"logGroupArn\": \"%s\", \"clientToken\": \"create-2\"}".formatted(logGroupArn))
        .when().post(path, workspaceId)
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", equalTo("ValidationException"));

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(200)
            .body("loggingConfiguration.status.statusCode", equalTo("ACTIVE"))
            .body("loggingConfiguration.workspace", equalTo(workspaceId))
            .body("loggingConfiguration.logGroupArn", equalTo(logGroupArn))
            .body("loggingConfiguration.createdAt", notNullValue())
            .body("loggingConfiguration.modifiedAt", notNullValue());

        String missingUpdate = ("{\"logGroupArn\": \"arn:aws:logs:us-east-1:000000000000:log-group:missing-%s:*\","
                + " \"clientToken\": \"update-1\"}").formatted(workspaceId);
        given().contentType("application/json")
            .body(missingUpdate)
        .when().put(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("UPDATE_FAILED"))
            .body("status.statusReason", equalTo("Destination log group missing-" + workspaceId
                    + " does not exist."));

        given().contentType("application/json")
            .body("{\"logGroupArn\": \"%s\", \"clientToken\": \"update-2\"}".formatted(logGroupArn))
        .when().put(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("ACTIVE"));

        // A late retry of the first update answers as it did and leaves the second one's destination.
        given().contentType("application/json")
            .body(missingUpdate)
        .when().put(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("UPDATE_FAILED"));

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(200)
            .body("loggingConfiguration.status.statusCode", equalTo("ACTIVE"))
            .body("loggingConfiguration.logGroupArn", equalTo(logGroupArn));

        given()
        .when().delete(path + "?clientToken=delete-1", workspaceId)
        .then()
            .statusCode(202)
            .body(emptyString());

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aLogGroupArnThatDoesNotNameTheGroupsStreamsIsRefusedAsTheModelSays() {
        String workspaceId = createWorkspace("logging-arn");

        given().contentType("application/json")
            .body("{\"logGroupArn\": \"arn:aws:logs:us-east-1:000000000000:log-group:amp\"}")
        .when().post("/workspaces/{workspaceId}/logging", workspaceId)
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", equalTo("ValidationException"))
            .body("reason", equalTo("FIELD_VALIDATION_FAILED"));
    }

    @Test
    void queryLoggingConfigurationLifecycleRoundTrip() {
        String workspaceId = createWorkspace("query-logging-lifecycle");
        String logGroupArn = createLogGroup("/aws/vendedlogs/amp-queries-" + workspaceId);
        String path = "/workspaces/{workspaceId}/logging/query";
        String destinations = """
                {"destinations": [{"cloudWatchLogs": {"logGroupArn": "%s"}, "filters": {"qspThreshold": %d}}]}
                """;

        given().contentType("application/json").body(destinations.formatted(logGroupArn, 1000))
        .when().post(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("ACTIVE"));

        given().contentType("application/json").body(destinations.formatted(logGroupArn, 5))
        .when().put(path, workspaceId)
        .then()
            .statusCode(202)
            .body("status.statusCode", equalTo("ACTIVE"));

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(200)
            .body("queryLoggingConfiguration.status.statusCode", equalTo("ACTIVE"))
            .body("queryLoggingConfiguration.workspace", equalTo(workspaceId))
            .body("queryLoggingConfiguration.destinations[0].cloudWatchLogs.logGroupArn", equalTo(logGroupArn))
            .body("queryLoggingConfiguration.destinations[0].filters.qspThreshold", equalTo(5))
            .body("queryLoggingConfiguration.createdAt", notNullValue());

        given().contentType("application/json").body("{\"destinations\": []}")
        .when().put(path, workspaceId)
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", equalTo("ValidationException"));

        given()
        .when().delete(path, workspaceId)
        .then()
            .statusCode(202);

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void resourcePolicyRevisionsRoundTrip() {
        String workspaceId = createWorkspace("resource-policy");
        String path = "/workspaces/{workspaceId}/policy";
        String policy = "{\\\"Version\\\":\\\"2012-10-17\\\",\\\"Statement\\\":[]}";

        String first = given().contentType("application/json")
            .body("{\"policyDocument\": \"%s\", \"revisionId\": \"NO_POLICY\"}".formatted(policy))
        .when().put(path, workspaceId)
        .then()
            .statusCode(202)
            .body("policyStatus", equalTo("ACTIVE"))
            .body("revisionId", notNullValue())
            .extract().path("revisionId");

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(200)
            .body("policyDocument", equalTo("{\"Version\":\"2012-10-17\",\"Statement\":[]}"))
            .body("policyStatus", equalTo("ACTIVE"))
            .body("revisionId", equalTo(first));

        String second = given().contentType("application/json")
            .body("{\"policyDocument\": \"%s\", \"revisionId\": \"%s\"}".formatted(policy, first))
        .when().put(path, workspaceId)
        .then()
            .statusCode(202)
            .extract().path("revisionId");

        given()
        .when().delete(path + "?revisionId=" + first, workspaceId)
        .then()
            .statusCode(409)
            .header("X-Amzn-Errortype", equalTo("ConflictException"));

        given()
        .when().delete(path + "?clientToken=delete-1&revisionId=" + second, workspaceId)
        .then()
            .statusCode(202);

        // A retry of the delete answers as the delete did.
        given()
        .when().delete(path + "?clientToken=delete-1&revisionId=" + second, workspaceId)
        .then()
            .statusCode(202);

        given().contentType("application/json")
            .body("{\"policyDocument\": \"not-json\"}")
        .when().put(path, workspaceId)
        .then()
            .statusCode(400)
            .header("X-Amzn-Errortype", equalTo("ValidationException"))
            .body("reason", equalTo("FIELD_VALIDATION_FAILED"));

        given()
        .when().get(path, workspaceId)
        .then()
            .statusCode(404)
            .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }
}
