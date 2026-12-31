package io.floci.aws.services.route53;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

final class Route53PaginationTestSupport {

    private Route53PaginationTestSupport() {
    }

    static void assertNonPositiveMaxItemsIsInvalidInput(String listPath) {
        for (int maxItems : new int[] {0, -1}) {
            given().queryParam("maxitems", maxItems)
                    .when().get(listPath)
                    .then().statusCode(400)
                    .body(containsString("<Code>InvalidInput</Code>"))
                    .body(containsString("MaxItems"));
        }
    }
}
