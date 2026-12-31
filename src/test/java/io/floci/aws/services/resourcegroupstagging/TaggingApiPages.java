package io.floci.aws.services.resourcegroupstagging;

import io.restassured.path.json.JsonPath;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.core.common.AwsJson11Controller.CONTENT_TYPE_AWS_JSON_1_1;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TaggingApiPages {
    private static final int MAX_PAGES = 100;

    private TaggingApiPages() {}

    static List<String> readAll(String action, String listPath) {
        List<String> values = new ArrayList<>();
        Set<String> seenTokens = new HashSet<>();
        Map<String, String> request = Map.of();
        for (int pageNumber = 1; pageNumber <= MAX_PAGES; pageNumber++) {
            JsonPath page = given()
                .header("X-Amz-Target", "ResourceGroupsTaggingAPI_20170126." + action)
                .contentType(CONTENT_TYPE_AWS_JSON_1_1)
                .body(request)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().jsonPath();
            values.addAll(page.getList(listPath, String.class));

            String token = page.getString("PaginationToken");
            if (token == null || token.isEmpty()) {
                return values;
            }
            boolean newToken = seenTokens.add(token);
            assertTrue(newToken, action + " returned a repeated pagination token");
            request = Map.of("PaginationToken", token);
        }
        throw new AssertionError(action + " still returned a pagination token after " + MAX_PAGES + " pages");
    }
}
