package io.floci.aws.services.wafv2;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class WafV2ApiKeyIntegrationTest {

    private final String suffix = UUID.randomUUID().toString().substring(0, 8) + ".example.com";

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void lifecycleAnswersAsWafDoes() {
        String key = create("b-" + suffix, "a-" + suffix);
        try {
            assertEquals(key, create("a-" + suffix, "b-" + suffix));
            call("GetDecryptedAPIKey", withKey(key), 200)
                    .body("TokenDomains", equalTo(List.of("a-" + suffix, "b-" + suffix)))
                    .body("CreationTimestamp", instanceOf(Integer.class));
            String summary = "APIKeySummaries.find { it.APIKey == '" + key + "' }";
            call("ListAPIKeys", "{\"Scope\":\"REGIONAL\"}", 200)
                    .body(summary + ".Version", equalTo(1))
                    .body(summary + ".TokenDomains", equalTo(List.of("a-" + suffix, "b-" + suffix)))
                    .body("ApplicationIntegrationURL", startsWith("https://"));
        } finally {
            call("DeleteAPIKey", withKey(key), 200);
        }
        call("GetDecryptedAPIKey", withKey(key), 400).body("__type", equalTo("WAFNonexistentItemException"));
        call("DeleteAPIKey", withKey(key), 400).body("__type", equalTo("WAFNonexistentItemException"));
    }

    @Test
    void listPagesThroughEveryKeyOnce() {
        List<String> created = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                created.add(create("page-" + i + "-" + suffix));
            }
            List<String> listed = new ArrayList<>();
            String marker = null;
            do {
                ValidatableResponse page = call("ListAPIKeys", "{\"Scope\":\"REGIONAL\",\"Limit\":1"
                        + (marker == null ? "" : ",\"NextMarker\":\"" + marker + "\"") + "}", 200)
                        .body("APIKeySummaries", hasSize(1));
                listed.add(page.extract().path("APIKeySummaries[0].APIKey"));
                marker = page.extract().path("NextMarker");
            } while (marker != null);
            listed.retainAll(created);
            assertEquals(created, listed);
        } finally {
            created.forEach(key -> call("DeleteAPIKey", withKey(key), 200));
        }
    }

    @Test
    void requestsWafCannotTakeAreRefusedInItsWords() {
        call("CreateAPIKey", "{\"Scope\":\"REGIONAL\",\"TokenDomains\":[\"not a domain\"]}", 400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value '[not a domain]' at 'tokenDomains' "
                        + "failed to satisfy constraint: Member must satisfy constraint: [Member must have length "
                        + "less than or equal to 253, Member must have length greater than or equal to 1, Member "
                        + "must satisfy regular expression pattern: ^[\\w\\.\\-/]+$]"));
        call("GetDecryptedAPIKey", withKey("   "), 400)
                .body("message", equalTo("1 validation error detected: Value '   ' at 'aPIKey' failed to satisfy "
                        + "constraint: Member must satisfy regular expression pattern: .*\\S.*"));
        call("GetDecryptedAPIKey", withKey(" k "), 400)
                .body("__type", equalTo("WAFInvalidParameterException"))
                .body("Parameter", equalTo(" k "))
                .body("message", equalTo("Error reason: The parameter contains formatting that is not valid., field: "
                        + "null, parameter:  k "));
        call("ListAPIKeys", "{\"Scope\":\"REGIONAL\",\"NextMarker\":\"\"}", 400)
                .body("message", equalTo("2 validation errors detected: Value '' at 'nextMarker' failed to satisfy "
                        + "constraint: Member must satisfy regular expression pattern: .*\\S.*; Value '' at "
                        + "'nextMarker' failed to satisfy constraint: Member must have length greater than or equal "
                        + "to 1"));
        call("ListAPIKeys", "{\"Scope\":\"REGIONAL\",\"NextMarker\":\"made-up\"}", 400)
                .body("__type", equalTo("WAFInvalidParameterException"))
                .body("Parameter", equalTo("made-up"));
        call("ListAPIKeys", "{\"Scope\":\"regional\"}", 400)
                .body("message", equalTo("1 validation error detected: Value 'regional' at 'scope' failed to satisfy "
                        + "constraint: Member must satisfy enum value set: [CLOUDFRONT, REGIONAL]"));
    }

    private static String create(String... domains) {
        return call("CreateAPIKey", "{\"Scope\":\"REGIONAL\",\"TokenDomains\":[\"" + String.join("\",\"", domains)
                + "\"]}", 200).extract().path("APIKey");
    }

    private static String withKey(String key) {
        return "{\"Scope\":\"REGIONAL\",\"APIKey\":\"" + key + "\"}";
    }

    private static ValidatableResponse call(String action, String body, int status) {
        return given().contentType("application/x-amz-json-1.1").header("X-Amz-Target", "AWSWAF_20190729." + action)
                .body(body).when().post("/").then().statusCode(status);
    }
}
