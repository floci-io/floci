package io.floci.aws.services.bedrock;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BedrockIntegrationTest {

    private static String guardrailId;
    private static String guardrailArn;
    private static String guardrailVersion;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createGuardrail() {
        ExtractableResponse<Response> response = given()
            .contentType("application/json")
            .body("""
                {
                  "name": "integration-guardrail",
                  "description": "blocks the loud stuff",
                  "blockedInputMessaging": "input blocked",
                  "blockedOutputsMessaging": "output blocked",
                  "topicPolicyConfig": {
                    "topicsConfig": [
                      {"name": "Investments", "definition": "Investment advice", "type": "DENY"}
                    ]
                  },
                  "contentPolicyConfig": {
                    "filtersConfig": [
                      {"type": "HATE", "inputStrength": "HIGH", "outputStrength": "HIGH"}
                    ]
                  },
                  "wordPolicyConfig": {
                    "wordsConfig": [{"text": "forbidden"}],
                    "managedWordListsConfig": [{"type": "PROFANITY"}]
                  },
                  "sensitiveInformationPolicyConfig": {
                    "piiEntitiesConfig": [{"type": "EMAIL", "action": "BLOCK"}]
                  },
                  "tags": [{"key": "team", "value": "ai"}]
                }
                """)
        .when()
            .post("/guardrails")
        .then()
            .statusCode(202)
            .body("guardrailId", notNullValue())
            .body("guardrailArn", containsString(":bedrock:"))
            .body("guardrailArn", containsString(":guardrail/"))
            .body("version", equalTo("DRAFT"))
            .body("createdAt", notNullValue())
            .extract();
        guardrailId = response.path("guardrailId");
        guardrailArn = response.path("guardrailArn");
    }

    @Test
    @Order(2)
    void getGuardrailReturnsReadyAndEchoesRequest() {
        given()
        .when()
            .get("/guardrails/" + guardrailId)
        .then()
            .statusCode(200)
            .body("guardrailId", equalTo(guardrailId))
            .body("guardrailArn", equalTo(guardrailArn))
            .body("name", equalTo("integration-guardrail"))
            .body("description", equalTo("blocks the loud stuff"))
            .body("version", equalTo("DRAFT"))
            .body("status", equalTo("READY"))
            .body("blockedInputMessaging", equalTo("input blocked"))
            .body("blockedOutputsMessaging", equalTo("output blocked"))
            .body("topicPolicy.topics[0].name", equalTo("Investments"))
            .body("topicPolicy.topics[0].type", equalTo("DENY"))
            .body("contentPolicy.filters[0].type", equalTo("HATE"))
            .body("contentPolicy.filters[0].inputStrength", equalTo("HIGH"))
            .body("wordPolicy.words[0].text", equalTo("forbidden"))
            .body("wordPolicy.managedWordLists[0].type", equalTo("PROFANITY"))
            .body("sensitiveInformationPolicy.piiEntities[0].type", equalTo("EMAIL"))
            .body("createdAt", notNullValue())
            .body("updatedAt", notNullValue());
    }

    @Test
    @Order(3)
    void getGuardrailByArnResolvesTheSameResource() {
        String encodedArn = URLEncoder.encode(guardrailArn, StandardCharsets.UTF_8);
        given()
            .urlEncodingEnabled(false)
        .when()
            .get("/guardrails/" + encodedArn)
        .then()
            .statusCode(200)
            .body("guardrailId", equalTo(guardrailId))
            .body("status", equalTo("READY"));
    }

    @Test
    @Order(4)
    void listGuardrailsIncludesTheDraft() {
        given()
        .when()
            .get("/guardrails")
        .then()
            .statusCode(200)
            .body("guardrails.id", hasItem(guardrailId))
            .body("guardrails.find { it.id == '" + guardrailId + "' }.status", equalTo("READY"))
            .body("guardrails.find { it.id == '" + guardrailId + "' }.version", equalTo("DRAFT"))
            .body("guardrails.find { it.id == '" + guardrailId + "' }.arn", equalTo(guardrailArn));
    }

    @Test
    @Order(5)
    void listTagsForGuardrail() {
        given()
            .contentType("application/json")
            .body("{\"resourceARN\": \"" + guardrailArn + "\"}")
        .when()
            .post("/listTagsForResource")
        .then()
            .statusCode(200)
            .body("tags.find { it.key == 'team' }.value", equalTo("ai"));
    }

    @Test
    @Order(6)
    void tagAndUntagGuardrail() {
        given()
            .contentType("application/json")
            .body("{\"resourceARN\": \"" + guardrailArn + "\", \"tags\": [{\"key\": \"env\", \"value\": \"test\"}]}")
        .when()
            .post("/tagResource")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("{\"resourceARN\": \"" + guardrailArn + "\"}")
        .when()
            .post("/listTagsForResource")
        .then()
            .statusCode(200)
            .body("tags.find { it.key == 'env' }.value", equalTo("test"));

        given()
            .contentType("application/json")
            .body("{\"resourceARN\": \"" + guardrailArn + "\", \"tagKeys\": [\"env\"]}")
        .when()
            .post("/untagResource")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("{\"resourceARN\": \"" + guardrailArn + "\"}")
        .when()
            .post("/listTagsForResource")
        .then()
            .statusCode(200)
            .body("tags.find { it.key == 'env' }", nullValue())
            .body("tags.find { it.key == 'team' }.value", equalTo("ai"));
    }

    @Test
    @Order(7)
    void updateGuardrail() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "name": "integration-guardrail",
                  "description": "now with fewer topics",
                  "blockedInputMessaging": "input blocked v2",
                  "blockedOutputsMessaging": "output blocked v2",
                  "contentPolicyConfig": {
                    "filtersConfig": [
                      {"type": "VIOLENCE", "inputStrength": "MEDIUM", "outputStrength": "LOW"}
                    ]
                  }
                }
                """)
        .when()
            .put("/guardrails/" + guardrailId)
        .then()
            .statusCode(202)
            .body("guardrailId", equalTo(guardrailId))
            .body("guardrailArn", equalTo(guardrailArn))
            .body("version", equalTo("DRAFT"))
            .body("updatedAt", notNullValue());

        given()
        .when()
            .get("/guardrails/" + guardrailId)
        .then()
            .statusCode(200)
            .body("description", equalTo("now with fewer topics"))
            .body("blockedInputMessaging", equalTo("input blocked v2"))
            .body("contentPolicy.filters[0].type", equalTo("VIOLENCE"))
            .body("topicPolicy", nullValue())
            .body("status", equalTo("READY"));
    }

    @Test
    @Order(8)
    void createGuardrailVersion() {
        guardrailVersion = given()
            .contentType("application/json")
            .body("{\"description\": \"first cut\"}")
        .when()
            .post("/guardrails/" + guardrailId)
        .then()
            .statusCode(202)
            .body("guardrailId", equalTo(guardrailId))
            .body("version", equalTo("1"))
            .extract().path("version");

        given()
            .queryParam("guardrailVersion", guardrailVersion)
        .when()
            .get("/guardrails/" + guardrailId)
        .then()
            .statusCode(200)
            .body("version", equalTo("1"))
            .body("status", equalTo("READY"))
            .body("description", equalTo("first cut"))
            .body("contentPolicy.filters[0].type", equalTo("VIOLENCE"));
    }

    @Test
    @Order(9)
    void listGuardrailsByIdentifierReturnsEveryVersion() {
        given()
            .queryParam("guardrailIdentifier", guardrailId)
        .when()
            .get("/guardrails")
        .then()
            .statusCode(200)
            .body("guardrails.version", hasItem("DRAFT"))
            .body("guardrails.version", hasItem("1"));
    }

    @Test
    @Order(10)
    void listGuardrailsHonoursMaxResultsAndNextToken() {
        String token = given()
            .queryParam("guardrailIdentifier", guardrailId)
            .queryParam("maxResults", 1)
        .when()
            .get("/guardrails")
        .then()
            .statusCode(200)
            .body("guardrails.size()", equalTo(1))
            .body("guardrails[0].version", equalTo("1"))
            .body("nextToken", notNullValue())
            .extract().path("nextToken");

        given()
            .queryParam("guardrailIdentifier", guardrailId)
            .queryParam("maxResults", 1)
            .queryParam("nextToken", token)
        .when()
            .get("/guardrails")
        .then()
            .statusCode(200)
            .body("guardrails.size()", equalTo(1))
            .body("guardrails[0].version", equalTo("DRAFT"))
            .body("nextToken", nullValue());
    }

    @Test
    @Order(11)
    void deletingTheDraftVersionReturnsValidationException() {
        given()
            .queryParam("guardrailVersion", "DRAFT")
        .when()
            .delete("/guardrails/" + guardrailId)
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    @Order(12)
    void getMissingGuardrailReturnsResourceNotFound() {
        given()
        .when()
            .get("/guardrails/doesnotexist1")
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(13)
    void duplicateNameReturnsConflict() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "name": "integration-guardrail",
                  "blockedInputMessaging": "input blocked",
                  "blockedOutputsMessaging": "output blocked",
                  "wordPolicyConfig": {"wordsConfig": [{"text": "blocked"}]}
                }
                """)
        .when()
            .post("/guardrails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConflictException"));
    }

    @Test
    @Order(14)
    void createWithoutRequiredMessagingReturnsValidationException() {
        given()
            .contentType("application/json")
            .body("{\"name\": \"missing-messaging\"}")
        .when()
            .post("/guardrails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    @Order(15)
    void deleteSingleVersionLeavesTheDraft() {
        given()
            .queryParam("guardrailVersion", "1")
        .when()
            .delete("/guardrails/" + guardrailId)
        .then()
            .statusCode(202);

        given()
            .queryParam("guardrailVersion", "1")
        .when()
            .get("/guardrails/" + guardrailId)
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));

        given()
        .when()
            .get("/guardrails/" + guardrailId)
        .then()
            .statusCode(200)
            .body("version", equalTo("DRAFT"));
    }

    @Test
    @Order(16)
    void deleteGuardrail() {
        given()
        .when()
            .delete("/guardrails/" + guardrailId)
        .then()
            .statusCode(202);

        given()
        .when()
            .get("/guardrails/" + guardrailId)
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(17)
    void deleteMissingGuardrailReturnsResourceNotFound() {
        given()
        .when()
            .delete("/guardrails/" + guardrailId)
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(18)
    void createRejectsAnOverLongDescriptionAndBlockedMessaging() {
        given()
            .contentType("application/json")
            .body("{\"name\": \"over-long-description\","
                + " \"description\": \"" + "d".repeat(201) + "\","
                + " \"blockedInputMessaging\": \"in\","
                + " \"blockedOutputsMessaging\": \"out\"}")
        .when()
            .post("/guardrails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
            .contentType("application/json")
            .body("{\"name\": \"over-long-messaging\","
                + " \"blockedInputMessaging\": \"" + "i".repeat(501) + "\","
                + " \"blockedOutputsMessaging\": \"out\"}")
        .when()
            .post("/guardrails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    @Order(19)
    void kmsKeyIdIsReadBackAsAFullKeyArn() {
        String keyId = given()
            .header("X-Amz-Target", "TrentService.CreateKey")
            .contentType("application/x-amz-json-1.1")
            .body("{\"Description\": \"bedrock-guardrail-key\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("KeyMetadata.KeyId");

        given()
            .header("X-Amz-Target", "TrentService.CreateAlias")
            .contentType("application/x-amz-json-1.1")
            .body("{\"AliasName\": \"alias/bedrock-guardrails\", \"TargetKeyId\": \"" + keyId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        String expectedArn = "arn:aws:kms:us-east-1:000000000000:key/" + keyId;

        // A bare key id, an alias and a full ARN all land on the one KmsKeyArn shape
        // that the GetGuardrail response model declares.
        for (String submitted : new String[] {keyId, "alias/bedrock-guardrails", expectedArn}) {
            String id = given()
                .contentType("application/json")
                .body("{\"name\": \"kms-" + submitted.hashCode() + "\","
                    + " \"blockedInputMessaging\": \"in\","
                    + " \"blockedOutputsMessaging\": \"out\","
                    + " \"wordPolicyConfig\": {\"wordsConfig\": [{\"text\": \"blocked\"}]},"
                    + " \"kmsKeyId\": \"" + submitted + "\"}")
            .when()
                .post("/guardrails")
            .then()
                .statusCode(202)
                .extract().path("guardrailId");

            given()
            .when()
                .get("/guardrails/" + id)
            .then()
                .statusCode(200)
                .body("kmsKeyArn", equalTo(expectedArn));
        }
    }

    @Test
    @Order(20)
    void createRejectsAKmsKeyThatDoesNotExist() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "name": "kms-unknown",
                  "blockedInputMessaging": "in",
                  "blockedOutputsMessaging": "out",
                  "wordPolicyConfig": {"wordsConfig": [{"text": "blocked"}]},
                  "kmsKeyId": "alias/does-not-exist"
                }
                """)
        .when()
            .post("/guardrails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    @Order(21)
    void createRejectsATagListOverTheModelItemCap() {
        given()
            .contentType("application/json")
            .body("{\"name\": \"tags-over-item-cap\","
                + " \"blockedInputMessaging\": \"in\","
                + " \"blockedOutputsMessaging\": \"out\","
                + " \"wordPolicyConfig\": {\"wordsConfig\": [{\"text\": \"blocked\"}]},"
                + " \"tags\": " + tagListJson("key-", 201) + "}")
        .when()
            .post("/guardrails")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    @Order(22)
    void tagResourceRejectsMoreTagsThanOneResourceMayHold() {
        String arn = given()
            .contentType("application/json")
            .body("{\"name\": \"tags-per-resource\","
                + " \"blockedInputMessaging\": \"in\","
                + " \"blockedOutputsMessaging\": \"out\","
                + " \"wordPolicyConfig\": {\"wordsConfig\": [{\"text\": \"blocked\"}]}}")
        .when()
            .post("/guardrails")
        .then()
            .statusCode(202)
            .extract().path("guardrailArn");

        given()
            .contentType("application/json")
            .body("{\"resourceARN\": \"" + arn + "\", \"tags\": " + tagListJson("key-", 50) + "}")
        .when()
            .post("/tagResource")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("{\"resourceARN\": \"" + arn + "\", \"tags\": [{\"key\": \"one-too-many\", \"value\": \"x\"}]}")
        .when()
            .post("/tagResource")
        .then()
            .statusCode(400)
            .body("__type", equalTo("TooManyTagsException"))
            .body("resourceName", equalTo(arn));
    }

    @Test
    @Order(23)
    void updateRejectingTheKmsKeyLeavesTheGuardrailUnchanged() {
        String id = given()
            .contentType("application/json")
            .body("{\"name\": \"kms-update-rejected\","
                + " \"blockedInputMessaging\": \"in\","
                + " \"blockedOutputsMessaging\": \"out\","
                + " \"wordPolicyConfig\": {\"wordsConfig\": [{\"text\": \"blocked\"}]}}")
        .when()
            .post("/guardrails")
        .then()
            .statusCode(202)
            .extract().path("guardrailId");

        given()
            .contentType("application/json")
            .body("""
                {
                  "name": "kms-update-renamed",
                  "blockedInputMessaging": "in v2",
                  "blockedOutputsMessaging": "out v2",
                  "wordPolicyConfig": {"wordsConfig": [{"text": "blocked"}]},
                  "kmsKeyId": "alias/does-not-exist"
                }
                """)
        .when()
            .put("/guardrails/" + id)
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
        .when()
            .get("/guardrails/" + id)
        .then()
            .statusCode(200)
            .body("name", equalTo("kms-update-rejected"))
            .body("blockedInputMessaging", equalTo("in"))
            .body("blockedOutputsMessaging", equalTo("out"));
    }

    private static String tagListJson(String prefix, int count) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append("{\"key\": \"").append(prefix).append(i).append("\", \"value\": \"v").append(i).append("\"}");
        }
        return json.append(']').toString();
    }
}
