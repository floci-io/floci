package io.floci.aws.services.pricing;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Integration tests for the AWS Pricing (Price List Service) emulation.
 * Validates AWS-compatible wire format using RestAssured.
 * Protocol: JSON 1.1 — Content-Type: application/x-amz-json-1.1,
 *           X-Amz-Target: AWSPriceListService.&lt;Action&gt;
 */
@QuarkusTest
class PricingIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/pricing/aws4_request";
    /** The instance types of the EC2 products the us-east-1 snapshot carries. */
    private static final List<String> EVERY_INSTANCE_TYPE = List.of("c5.large", "m5.large", "t3.micro");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void describeServices_noArgs_returnsBundledServices() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.DescribeServices")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FormatVersion", equalTo("aws_v1"))
            .body("Services.ServiceCode", hasItems("AmazonEC2", "AmazonS3", "AWSLambda"))
            .body("Services.find { it.ServiceCode == 'AmazonEC2' }.AttributeNames",
                    hasItems("instanceType", "location"));
    }

    @Test
    void describeServices_specificServiceCode_returnsSingleEntry() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.DescribeServices")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Services", hasSize(1))
            .body("Services[0].ServiceCode", equalTo("AmazonEC2"));
    }

    @Test
    void describeServices_unknownServiceCode_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.DescribeServices")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonBogus\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void getAttributeValues_instanceType_returnsValues() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetAttributeValues")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"AttributeName\":\"instanceType\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AttributeValues.Value", hasItems("t3.micro", "m5.large"));
    }

    @Test
    void getAttributeValues_missingServiceCode_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetAttributeValues")
            .header("Authorization", AUTH_HEADER)
            .body("{\"AttributeName\":\"instanceType\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value null at 'serviceCode' failed to satisfy "
                    + "constraint: Member must not be null"));
    }

    @Test
    void getAttributeValues_unknownAttribute_returnsEmpty() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetAttributeValues")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"AttributeName\":\"unknownAttr\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AttributeValues", hasSize(0));
    }

    @Test
    void getProducts_filtersByInstanceType() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":[" +
                    "{\"Type\":\"TERM_MATCH\",\"Field\":\"instanceType\",\"Value\":\"t3.micro\"}," +
                    "{\"Type\":\"TERM_MATCH\",\"Field\":\"regionCode\",\"Value\":\"us-east-1\"}]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("FormatVersion", equalTo("aws_v1"))
            .body("PriceList", hasSize(1))
            .body("PriceList[0]", containsString("t3.micro"))
            .body("PriceList[0]", containsString("AmazonEC2"));
    }

    /** The filter types of botocore's FilterType enum, against the three EC2 products of the us-east-1 snapshot. */
    @Test
    void getProducts_appliesEachFilterType() {
        assertEquals(List.of("t3.micro"), instanceTypes("EQUALS", "t3.micro"));
        assertEquals(List.of("c5.large", "m5.large"), instanceTypes("CONTAINS", "5.large"));
        assertEquals(List.of("c5.large", "t3.micro"), instanceTypes("ANY_OF", "t3.micro, c5.large"));
        assertEquals(List.of("m5.large"), instanceTypes("NONE_OF", "t3.micro,c5.large"));
    }

    /** Only an exact regionCode picks a Region's snapshot; any other type filters the products the bundle has. */
    @Test
    void getProducts_appliesANonExactRegionFilterToTheProducts() {
        assertEquals(EVERY_INSTANCE_TYPE, regionFiltered("CONTAINS", "us-east"));
        assertEquals(EVERY_INSTANCE_TYPE, regionFiltered("ANY_OF", "us-east-1,us-west-2"));
        assertEquals(List.of(), regionFiltered("NONE_OF", "us-east-1"));
    }

    /** productFamily, an attribute name DescribeServices lists, sits beside a product's attributes and filters too. */
    @Test
    void getProducts_filtersByProductFamily() {
        assertEquals(EVERY_INSTANCE_TYPE, fieldMatched("productFamily", "Compute Instance"));
        assertEquals(List.of(), fieldMatched("productFamily", "Storage"));
        assertEquals(List.of("t3.micro"), instanceTypesFor(filter("TERM_MATCH", "productFamily", "Compute Instance")
                + "," + filter("TERM_MATCH", "instanceType", "t3.micro")));
    }

    /** Fields match without regard to case, so every spelling of the service code reads the servicecode attribute. */
    @Test
    void getProducts_filtersByServiceCodeInAnyCase() {
        for (String field : List.of("ServiceCode", "serviceCode", "servicecode")) {
            assertEquals(EVERY_INSTANCE_TYPE, fieldMatched(field, "AmazonEC2"), field);
        }
        assertEquals(List.of(), fieldMatched("serviceCode", "AmazonS3"));
    }

    /** No filter type is case sensitive, and an exact regionCode in any case picks its Region's snapshot. */
    @Test
    void getProducts_matchesValuesWithoutRegardToCase() {
        assertEquals(List.of("t3.micro"), instanceTypes("TERM_MATCH", "T3.MICRO"));
        assertEquals(List.of("c5.large", "m5.large"), instanceTypes("CONTAINS", "5.LARGE"));
        assertEquals(List.of("c5.large", "t3.micro"), instanceTypes("ANY_OF", "T3.Micro, C5.LARGE"));
        assertEquals(List.of("m5.large"), instanceTypes("NONE_OF", "T3.MICRO,c5.LARGE"));
        assertEquals(EVERY_INSTANCE_TYPE, fieldMatched("RegionCode", "US-EAST-1"));
    }

    /** A filter on a field no product holds is neither refused nor ignored: it matches nothing. */
    @Test
    void getProducts_aFieldNoProductHoldsMatchesNothing() {
        assertEquals(List.of(), instanceTypesFor(filter("TERM_MATCH", "instanceType", "t3.micro") + ","
                + filter("TERM_MATCH", "noSuchAttribute", "t3.micro")));
    }

    private static List<String> fieldMatched(String field, String value) {
        return instanceTypesFor(filter("TERM_MATCH", field, value));
    }

    private static List<String> regionFiltered(String type, String value) {
        return instanceTypesFor(filter(type, "regionCode", value));
    }

    private static List<String> instanceTypes(String type, String value) {
        return instanceTypesFor(filter(type, "instanceType", value) + ","
                + filter("TERM_MATCH", "regionCode", "us-east-1"));
    }

    private static String filter(String type, String field, String value) {
        return "{\"Type\":\"" + type + "\",\"Field\":\"" + field + "\",\"Value\":\"" + value + "\"}";
    }

    private static List<String> instanceTypesFor(String filters) {
        List<String> priceList = given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":[" + filters + "]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getList("PriceList", String.class);
        return priceList.stream()
            .map(product -> JsonPath.from(product).getString("product.attributes.instanceType"))
            .sorted()
            .toList();
    }

    @Test
    void getProducts_noFilters_returnsAllForDefaultRegion() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceList", hasSize(3));
    }

    @Test
    void getProducts_missingServiceCode_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value null at 'serviceCode' failed to satisfy "
                    + "constraint: Member must not be null"));
    }

    @Test
    void getProducts_unknownServiceCode_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonBogus\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void listPriceLists_returnsMatchingRegion() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"EffectiveDate\":\"2026-01-01T00:00:00Z\"," +
                    "\"CurrencyCode\":\"USD\",\"RegionCode\":\"us-east-1\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceLists", hasSize(1))
            .body("PriceLists[0].RegionCode", equalTo("us-east-1"))
            .body("PriceLists[0].CurrencyCode", equalTo("USD"))
            .body("PriceLists[0].FileFormats", hasItems("json", "csv"));
    }

    @Test
    void listPriceLists_withoutRegion_returnsAll() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"EffectiveDate\":\"2026-01-01T00:00:00Z\"," +
                    "\"CurrencyCode\":\"USD\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceLists", hasSize(2));
    }

    @Test
    void listPriceLists_missingEffectiveDate_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"CurrencyCode\":\"USD\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void getPriceListFileUrl_returnsStubUrl() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetPriceListFileUrl")
            .header("Authorization", AUTH_HEADER)
            .body("{\"PriceListArn\":\"arn:aws:pricing:::price-list/aws/AmazonEC2/USD/20260101000000/us-east-1\"," +
                    "\"FileFormat\":\"json\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Url", startsWith("https://pricing-snapshot.floci.local/"))
            .body("Url", endsWith("/json"));
    }

    @Test
    void getPriceListFileUrl_missingArn_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetPriceListFileUrl")
            .header("Authorization", AUTH_HEADER)
            .body("{\"FileFormat\":\"json\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value null at 'priceListArn' failed to satisfy "
                    + "constraint: Member must not be null"));
    }

    @Test
    void unknownAction_returnsUnknownOperationError() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetBogusAction")
            .header("Authorization", AUTH_HEADER)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("UnknownOperationException"));
    }

    @Test
    void getAttributeValues_rejectsPathTraversalInAttributeName() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetAttributeValues")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"AttributeName\":\"../../../../etc/passwd\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void getProducts_rejectsPathTraversalInRegionFilter() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":[" +
                    "{\"Type\":\"TERM_MATCH\",\"Field\":\"regionCode\",\"Value\":\"../../etc\"}]}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void listPriceLists_selectsNewestVersionAtOrBeforeEffectiveDate() {
        // Before the 2026-04-01 version begins, expect the 2026-01-01 ARN.
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"EffectiveDate\":\"2026-02-15T00:00:00Z\"," +
                    "\"CurrencyCode\":\"USD\",\"RegionCode\":\"us-east-1\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceLists", hasSize(1))
            .body("PriceLists[0].PriceListArn", endsWith("20260101000000/us-east-1"));

        // After the 2026-04-01 version begins, expect that newer ARN.
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"EffectiveDate\":\"2026-06-01T00:00:00Z\"," +
                    "\"CurrencyCode\":\"USD\",\"RegionCode\":\"us-east-1\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceLists", hasSize(1))
            .body("PriceLists[0].PriceListArn", endsWith("20260401000000/us-east-1"));
    }

    @Test
    void listPriceLists_excludesEntriesNotYetEffective() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"EffectiveDate\":\"2025-01-01T00:00:00Z\"," +
                    "\"CurrencyCode\":\"USD\",\"RegionCode\":\"us-east-1\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceLists", hasSize(0));
    }

    @Test
    void listPriceLists_malformedEffectiveDate_returns400() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"EffectiveDate\":\"not-a-date\"," +
                    "\"CurrencyCode\":\"USD\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void listPriceLists_acceptsNumericEpochEffectiveDate() {
        // 1767225600 = 2026-01-01T00:00:00Z; before 2026-04-01, so expect the older ARN.
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"EffectiveDate\":1767225600," +
                    "\"CurrencyCode\":\"USD\",\"RegionCode\":\"us-east-1\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceLists", hasSize(1))
            .body("PriceLists[0].PriceListArn", endsWith("20260101000000/us-east-1"));
    }

    @Test
    void listPriceLists_acceptsFractionalEpochEffectiveDate() {
        // 1775001600 = 2026-04-01T00:00:00Z. 0.5s offset is still past that boundary.
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.ListPriceLists")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"EffectiveDate\":1775001600.5," +
                    "\"CurrencyCode\":\"USD\",\"RegionCode\":\"us-east-1\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceLists", hasSize(1))
            .body("PriceLists[0].PriceListArn", endsWith("20260401000000/us-east-1"));
    }

    @Test
    void getProducts_rejectsFilterWithMissingValue() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":[" +
                    "{\"Type\":\"TERM_MATCH\",\"Field\":\"instanceType\"}]}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void getProducts_rejectsFilterWithMissingField() {
        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":[" +
                    "{\"Type\":\"TERM_MATCH\",\"Value\":\"t3.micro\"}]}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void getProducts_paginationTokenSlicesResults() {
        String next = given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"MaxResults\":2}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceList", hasSize(2))
            .body("NextToken", notNullValue())
            .extract().path("NextToken");

        given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body("{\"ServiceCode\":\"AmazonEC2\",\"MaxResults\":2,\"NextToken\":\"" + next + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("PriceList", hasSize(1))
            .body("NextToken", nullValue());
    }

    /** MaxResults is held to the range botocore models, in the words AWS answers with. */
    @Test
    void getProducts_rejectsMaxResultsOutsideTheModeledRange() {
        getProducts("{\"ServiceCode\":\"AmazonEC2\",\"MaxResults\":101}")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value '101' at 'maxResults' failed to satisfy "
                    + "constraint: Member must have value less than or equal to 100"));

        getProducts("{\"ServiceCode\":\"AmazonEC2\",\"MaxResults\":0}")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value '0' at 'maxResults' failed to satisfy "
                    + "constraint: Member must have value greater than or equal to 1"));
    }

    @Test
    void getProducts_rejectsATokenNoPageWrote() {
        getProducts("{\"ServiceCode\":\"AmazonEC2\",\"NextToken\":\"this-is-not-a-valid-token-either\"}")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidNextTokenException"))
            .body("message", equalTo("NextToken is invalid. "));
    }

    /** The Filters list and each filter's members are held to the shapes botocore models. */
    @Test
    void getProducts_rejectsMoreFiltersThanTheModelAllows() {
        String filter = "{\"Type\":\"TERM_MATCH\",\"Field\":\"instanceType\",\"Value\":\"t3.micro\"}";
        String filters = String.join(",", Collections.nCopies(51, filter));

        getProducts("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":[" + filters + "]}")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value at 'filters' failed to satisfy "
                    + "constraint: Member must have length less than or equal to 50"));
    }

    @Test
    void getProducts_rejectsAFilterFieldLongerThanTheModelAllows() {
        String field = "f".repeat(1025);

        getProducts("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":["
                + "{\"Type\":\"TERM_MATCH\",\"Field\":\"instanceType\",\"Value\":\"t3.micro\"},"
                + "{\"Type\":\"TERM_MATCH\",\"Field\":\"" + field + "\",\"Value\":\"x\"}]}")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value '" + field + "' at "
                    + "'filters.2.member.field' failed to satisfy constraint: "
                    + "Member must have length less than or equal to 1024"));
    }

    @Test
    void getProducts_requiresEachFiltersField() {
        getProducts("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":[{\"Type\":\"TERM_MATCH\",\"Value\":\"t3.micro\"}]}")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value null at 'filters.1.member.field' failed to "
                    + "satisfy constraint: Member must not be null"));
    }

    @Test
    void getProducts_rejectsAnEmptyFilterValue() {
        getProducts("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":["
                + "{\"Type\":\"TERM_MATCH\",\"Field\":\"instanceType\",\"Value\":\"\"}]}")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", equalTo("1 validation error detected: Value '' at 'filters.1.member.value' failed to "
                    + "satisfy constraint: Member must have length greater than or equal to 1"));
    }

    /** AWS's answer, recorded: the member's position in the list, counting from 1. */
    @Test
    void getProducts_refusesAFilterTypeOutsideTheModelAtItsPosition() {
        getProducts("{\"ServiceCode\":\"AmazonEC2\",\"Filters\":["
                + "{\"Type\":\"EXACT\",\"Field\":\"instanceType\",\"Value\":\"t3.micro\"}]}")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"))
            .body("message", startsWith("1 validation error detected: Value 'EXACT' at 'filters.1.member.type' "
                    + "failed to satisfy constraint: Member must satisfy enum value set: ["));
    }

    private static Response getProducts(String body) {
        return given()
            .contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSPriceListService.GetProducts")
            .header("Authorization", AUTH_HEADER)
            .body(body)
        .when()
            .post("/");
    }
}
