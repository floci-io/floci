package io.floci.aws.services.textract;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Adapters over HTTP, with the refusals AWS was recorded giving. */
@QuarkusTest
class TextractAdapterIntegrationTest {

    private static final String ACCOUNT = "471200000047";
    private static final String REGION = "us-east-1";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anAdapterIsCreatedReadUpdatedAndDeleted() {
        String name = name();
        String id = create("""
                {"AdapterName":"%s","FeatureTypes":["QUERIES"],"Description":"probe adapter v1"}""".formatted(name));

        call("GetAdapter", byId(id)).statusCode(200)
                .body("AdapterId", equalTo(id))
                .body("AdapterName", equalTo(name))
                .body("AutoUpdate", equalTo("DISABLED"))
                .body("Description", equalTo("probe adapter v1"))
                .body("FeatureTypes", equalTo(List.of("QUERIES")))
                .body("$", hasKey("CreationTime"))
                .body("$", not(hasKey("Tags")));
        call("UpdateAdapter", """
                {"AdapterId":"%s","Description":"probe adapter v2","AutoUpdate":"ENABLED"}""".formatted(id))
                .statusCode(200)
                .body("AdapterName", equalTo(name))
                .body("AutoUpdate", equalTo("ENABLED"))
                .body("Description", equalTo("probe adapter v2"));
        call("GetAdapter", byId(id)).statusCode(200).body("Description", equalTo("probe adapter v2"));

        call("DeleteAdapter", byId(id)).statusCode(200).body("$", anEmptyMap());
        for (String action : List.of("GetAdapter", "DeleteAdapter", "UpdateAdapter")) {
            refused("ResourceNotFoundException", "Adapter Id not found.", action, byId(id));
        }
    }

    @Test
    void adaptersAreListedByPage() {
        Set<String> created = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            created.add(create(named(name())));
        }

        Set<String> listed = new HashSet<>();
        String token = null;
        do {
            ValidatableResponse page = call("ListAdapters", token == null ? "{\"MaxResults\":2}"
                    : "{\"MaxResults\":2,\"NextToken\":\"" + token + "\"}").statusCode(200);
            List<Map<String, Object>> adapters = page.extract().jsonPath().getList("Adapters");
            assertTrue(adapters.size() <= 2, adapters.toString());
            for (Map<String, Object> adapter : adapters) {
                assertEquals(Set.of("AdapterId", "AdapterName", "CreationTime", "FeatureTypes"), adapter.keySet());
                assertTrue(listed.add((String) adapter.get("AdapterId")), adapter.toString());
            }
            token = page.extract().path("NextToken");
        } while (token != null);
        assertTrue(listed.containsAll(created), listed.toString());

        refused("InvalidParameterException", "Request has invalid parameters",
                "ListAdapters", "{\"NextToken\":\"sim2real\"}");
        refused("ValidationException", "Request has invalid time range.",
                "ListAdapters", "{\"AfterCreationTime\":1893456000,\"BeforeCreationTime\":1577836800}");
    }

    @Test
    void aTokenRepeatsOneCreationOnly() {
        String request = "{\"AdapterName\":\"%s\",\"FeatureTypes\":[\"QUERIES\"],\"ClientRequestToken\":\"%s\"}";
        String name = name();
        String token = name();
        String id = create(request.formatted(name, token));

        call("CreateAdapter", request.formatted(name, token)).statusCode(200).body("AdapterId", equalTo(id));
        refused("ValidationException", "ClientRequestToken already sent with different parameters.",
                "CreateAdapter", request.formatted(name + "-different", token));
        call("ListAdapters", "{}").statusCode(200)
                .body("Adapters.AdapterName", hasItem(name))
                .body("Adapters.AdapterName", not(hasItem(name + "-different")));
    }

    @Test
    void aRequestThatBreaksAConstraintMakesNothing() {
        refused("InvalidParameterException", "Request has invalid parameters", "CreateAdapter", named("no name!!"));
        refused("InvalidParameterException", "Request has invalid parameters",
                "CreateAdapter", "{\"AdapterName\":\"no-types\"}");
        call("CreateAdapter", "{\"AdapterName\":7,\"FeatureTypes\":[\"QUERIES\"]}").statusCode(400)
                .body("__type", equalTo("SerializationException"));
        call("ListAdapters", "{}").statusCode(200)
                .body("Adapters.AdapterName", not(hasItem("no name!!")))
                .body("Adapters.AdapterName", not(hasItem("no-types")));
    }

    @Test
    void anAdapterCarriesTags() {
        String id = create("""
                {"AdapterName":"%s","FeatureTypes":["QUERIES"],"Tags":{"env":"probe"}}""".formatted(name()));
        String arn = "arn:aws:textract:" + REGION + ":" + ACCOUNT + ":/adapters/" + id;

        call("TagResource", tag(arn)).statusCode(200).body("$", anEmptyMap());
        call("GetAdapter", byId(id)).statusCode(200)
                .body("Tags", equalTo(Map.of("env", "probe", "team", "textract")));
        call("UntagResource", untag(arn)).statusCode(200).body("$", anEmptyMap());
        call("ListTagsForResource", byArn(arn)).statusCode(200).body("Tags", equalTo(Map.of("team", "textract")));

        String missing = arn.replace(id, "000000000000notreal");
        refused("ResourceNotFoundException", "Adapter Id not found", "TagResource", tag(missing));
        refused("ResourceNotFoundException", "Adapter Id not found", "UntagResource", untag(missing));
        refused("ResourceNotFoundException", "Adapter Id not found", "ListTagsForResource", byArn(missing));
    }

    /** Creates an adapter that is gone when the test ends. */
    private String create(String request) {
        String id = call("CreateAdapter", request).statusCode(200)
                .body("AdapterId", matchesPattern("[0-9a-f]{12}")).extract().path("AdapterId");
        cleanup.register(() -> call("DeleteAdapter", byId(id)));
        return id;
    }

    private static void refused(String code, String message, String action, String request) {
        call(action, request).statusCode(400).body("__type", equalTo(code)).body("message", equalTo(message));
    }

    private static ValidatableResponse call(String action, String request) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "Textract." + action)
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, REGION, "textract"))
                .body(request)
                .when().post("/").then();
    }

    private static String named(String name) {
        return "{\"AdapterName\":\"" + name + "\",\"FeatureTypes\":[\"QUERIES\"]}";
    }

    private static String byId(String id) {
        return "{\"AdapterId\":\"" + id + "\",\"Description\":\"does not matter\"}";
    }

    private static String byArn(String arn) {
        return "{\"ResourceARN\":\"" + arn + "\"}";
    }

    private static String tag(String arn) {
        return "{\"ResourceARN\":\"" + arn + "\",\"Tags\":{\"team\":\"textract\"}}";
    }

    private static String untag(String arn) {
        return "{\"ResourceARN\":\"" + arn + "\",\"TagKeys\":[\"env\"]}";
    }

    private static String name() {
        return "adapter-" + UUID.randomUUID();
    }
}
