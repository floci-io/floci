package io.floci.aws.services.bedrockagentcorecontrol;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BedrockAgentCoreTaggingIdentityIntegrationTest {

    private static final String CREATE_RUNTIME = """
            {
              "agentRuntimeName": "tagAgent",
              "agentRuntimeArtifact": {"containerConfiguration": {"containerUri": "x:latest"}},
              "networkConfiguration": {"networkMode": "PUBLIC"},
              "roleArn": "arn:aws:iam::000000000000:role/agent"
            }""";

    private static String runtimeArn;
    private static String workloadIdentityArn;

    @Test
    @Order(1)
    void createRuntimeCapturesArns() {
        ExtractableResponse<Response> resp = given().contentType("application/json").body(CREATE_RUNTIME)
                .when().put("/runtimes/")
                .then().statusCode(202)
                .body("workloadIdentityDetails.workloadIdentityArn", notNullValue())
                .extract();
        runtimeArn = resp.path("agentRuntimeArn");
        workloadIdentityArn = resp.path("workloadIdentityDetails.workloadIdentityArn");
    }

    @Test
    @Order(2)
    void tagUntagRoundTrip() {
        given().contentType("application/json").body("{\"tags\":{\"env\":\"prod\"}}")
                .when().post("/tags/{arn}", runtimeArn)
                .then().statusCode(204);

        given().when().get("/tags/{arn}", runtimeArn)
                .then().statusCode(200)
                .body("tags.env", equalTo("prod"));

        given().queryParam("tagKeys", "env").when().delete("/tags/{arn}", runtimeArn)
                .then().statusCode(204);

        given().when().get("/tags/{arn}", runtimeArn)
                .then().statusCode(200)
                .body("tags.env", nullValue());
    }

    @Test
    @Order(2)
    void aForeignAccountOrRegionInTheArnDoesNotReachTheLocalResource() {
        // Both services resolve from the id suffix alone, so without an identity check these
        // reach the same local runtime and expose its tags through someone else's ARN.
        String foreignAccount = runtimeArn.replace(":000000000000:", ":111111111111:");
        String foreignRegion = runtimeArn.replace(":us-east-1:", ":eu-west-1:");

        given().when().get("/tags/{arn}", foreignAccount).then().statusCode(404);
        given().when().get("/tags/{arn}", foreignRegion).then().statusCode(404);

        given().contentType("application/json").body("{\"tags\":{\"env\":\"stolen\"}}")
                .when().post("/tags/{arn}", foreignAccount)
                .then().statusCode(404);
    }

    @Test
    void aClientTokenReplayKeepsTheTagsOfTheOriginalCreate() {
        String clientToken = "replay-create-runtime-tags-token-0001";
        String firstArn = createRuntimeWithTags(clientToken, "{\"team\":\"ml\"}");
        String replayArn = createRuntimeWithTags(clientToken, "{\"env\":\"dev\"}");

        assertEquals(firstArn, replayArn);
        given().when().get("/tags/{arn}", firstArn)
                .then().statusCode(200)
                .body("tags.team", equalTo("ml"))
                .body("tags.env", nullValue());
    }

    private static String createRuntimeWithTags(String clientToken, String tags) {
        return given().contentType("application/json")
                .body("""
                        {
                          "agentRuntimeName": "replayTagAgent",
                          "agentRuntimeArtifact": {"containerConfiguration": {"containerUri": "x:latest"}},
                          "networkConfiguration": {"networkMode": "PUBLIC"},
                          "roleArn": "arn:aws:iam::000000000000:role/agent",
                          "clientToken": "%s",
                          "tags": %s
                        }""".formatted(clientToken, tags))
                .when().put("/runtimes/")
                .then().statusCode(202)
                .extract().path("agentRuntimeArn");
    }

    @Test
    void nonDefaultAccountCanTagItsMemoryAndRejectsForeignIdentity() {
        String authorization = "AWS4-HMAC-SHA256 Credential=111111111111/20261028/us-east-1/bedrock-agentcore/aws4_request";
        String arn = given().header("Authorization", authorization).contentType("application/json")
                .body("{\"name\":\"accountTagMem\",\"eventExpiryDuration\":30}")
                .when().post("/memories/create").then().statusCode(202).extract().path("memory.arn");
        try {
            given().header("Authorization", authorization).contentType("application/json")
                    .body("{\"tags\":{\"env\":\"dev\"}}")
                    .when().post("/tags/{arn}", arn).then().statusCode(204);
            given().header("Authorization", authorization).when().get("/tags/{arn}", arn)
                    .then().statusCode(200).body("tags.env", equalTo("dev"));
            given().header("Authorization", authorization).queryParam("tagKeys", "env")
                    .when().delete("/tags/{arn}", arn)
                    .then().statusCode(204);
            given().header("Authorization", authorization).when().get("/tags/{arn}", arn)
                    .then().statusCode(200).body("tags.env", nullValue());

            for (String foreign : new String[] {arn.replace(":111111111111:", ":222222222222:"),
                    arn.replace(":us-east-1:", ":eu-west-1:")}) {
                given().header("Authorization", authorization).when().get("/tags/{arn}", foreign)
                        .then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
                given().header("Authorization", authorization).contentType("application/json")
                        .body("{\"tags\":{\"env\":\"stolen\"}}")
                        .when().post("/tags/{arn}", foreign).then().statusCode(404)
                        .body("__type", equalTo("ResourceNotFoundException"));
                given().header("Authorization", authorization).queryParam("tagKeys", "env")
                        .when().delete("/tags/{arn}", foreign)
                        .then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
            }
        } finally {
            String memoryId = arn.substring(arn.lastIndexOf('/') + 1);
            given().header("Authorization", authorization).when().delete("/memories/" + memoryId + "/delete")
                    .then().statusCode(202);
        }
    }

    @Test
    @Order(3)
    void workloadIdentityCrud() {
        given().contentType("application/json").body("{\"name\":\"wid_test_1\"}")
                .when().post("/identities/CreateWorkloadIdentity")
                .then().statusCode(201)
                .body("name", equalTo("wid_test_1"))
                .body("workloadIdentityArn", notNullValue());

        given().contentType("application/json").body("{\"name\":\"wid_test_1\"}")
                .when().post("/identities/GetWorkloadIdentity")
                .then().statusCode(200)
                .body("name", equalTo("wid_test_1"));

        given().contentType("application/json").body("{}")
                .when().post("/identities/ListWorkloadIdentities")
                .then().statusCode(200)
                .body("workloadIdentities.name", hasItem("wid_test_1"));

        given().contentType("application/json").body("{\"name\":\"wid_test_1\"}")
                .when().post("/identities/DeleteWorkloadIdentity")
                .then().statusCode(204);
    }

    @Test
    @Order(4)
    void runtimeWorkloadIdentityResolves() {
        String name = workloadIdentityArn.substring(workloadIdentityArn.lastIndexOf('/') + 1);
        given().contentType("application/json").body("{\"name\":\"" + name + "\"}")
                .when().post("/identities/GetWorkloadIdentity")
                .then().statusCode(200)
                .body("name", equalTo(name));
    }

    @Test
    @Order(5)
    void gatewayTagRoundTrip() {
        // Regression for issue #9: gateways are AWS-taggable.
        String gwArn = given().contentType("application/json")
                .body("{\"name\":\"tagGw\",\"authorizerType\":\"AWS_IAM\","
                        + "\"roleArn\":\"arn:aws:iam::000000000000:role/gw\",\"tags\":{\"team\":\"core\"}}")
                .when().post("/gateways/")
                .then().statusCode(202)
                .extract().path("gatewayArn");

        // tags provided at create time are retained
        given().when().get("/tags/{arn}", gwArn)
                .then().statusCode(200).body("tags.team", equalTo("core"));

        given().contentType("application/json").body("{\"tags\":{\"env\":\"prod\"}}")
                .when().post("/tags/{arn}", gwArn).then().statusCode(204);
        given().when().get("/tags/{arn}", gwArn)
                .then().statusCode(200)
                .body("tags.env", equalTo("prod"))
                .body("tags.team", equalTo("core"));

        given().queryParam("tagKeys", "env").when().delete("/tags/{arn}", gwArn).then().statusCode(204);
        given().when().get("/tags/{arn}", gwArn)
                .then().statusCode(200)
                .body("tags.env", nullValue())
                .body("tags.team", equalTo("core"));
    }

    @Test
    @Order(6)
    void memoryTagRoundTrip() {
        // Memories are AWS-taggable; CreateMemory accepts a tags map.
        String memArn = given().contentType("application/json")
                .body("{\"name\":\"tagMem\",\"eventExpiryDuration\":30,\"tags\":{\"team\":\"core\"}}")
                .when().post("/memories/create")
                .then().statusCode(202)
                .extract().path("memory.arn");

        // tags provided at create time are retained
        given().when().get("/tags/{arn}", memArn)
                .then().statusCode(200).body("tags.team", equalTo("core"));

        given().contentType("application/json").body("{\"tags\":{\"env\":\"prod\"}}")
                .when().post("/tags/{arn}", memArn).then().statusCode(204);
        given().when().get("/tags/{arn}", memArn)
                .then().statusCode(200)
                .body("tags.env", equalTo("prod"))
                .body("tags.team", equalTo("core"));

        given().queryParam("tagKeys", "env").when().delete("/tags/{arn}", memArn).then().statusCode(204);
        given().when().get("/tags/{arn}", memArn)
                .then().statusCode(200)
                .body("tags.env", nullValue())
                .body("tags.team", equalTo("core"));

        // The identity guard covers memories too: a foreign-account ARN must not resolve.
        String foreignAccount = memArn.replace(":000000000000:", ":111111111111:");
        given().when().get("/tags/{arn}", foreignAccount).then().statusCode(404);
    }

    @Test
    @Order(6)
    void taggingNonexistentMemoryReturns404() {
        given().contentType("application/json").body("{\"tags\":{\"x\":\"y\"}}")
                .when().post("/tags/{arn}",
                        "arn:aws:bedrock-agentcore:us-east-1:000000000000:memory/nosuchmem-abc1234567")
                .then().statusCode(404);
    }

    @Test
    @Order(7)
    void taggingUnsupportedResourceReturns400() {
        // Workload identity ARNs are not taggable (AWS: runtime, gateway, memory, and the
        // built-in tool resources only).
        given().contentType("application/json").body("{\"tags\":{\"x\":\"y\"}}")
                .when().post("/tags/{arn}", "arn:aws:bedrock-agentcore:us-east-1:000000000000:"
                        + "workload-identity-directory/default/workload-identity/wid_test_1")
                .then().statusCode(400);
    }
}
