package io.floci.aws.services.opensearch;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The Reserved Instance operations of the legacy Elasticsearch API. */
@QuarkusTest
class ElasticsearchReservedInstanceIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final String OFFERINGS = "/reservedInstanceOfferings";
    private static final String RESERVATIONS = "/reservedInstances";
    private static final String PURCHASE = "/purchaseReservedInstanceOffering";
    private static final String GUID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final String ONE_YEAR_PARTIAL_M5_LARGE = "ReservedElasticsearchInstanceOfferings.find {"
            + " it.ElasticsearchInstanceType == 'm5.large.elasticsearch' && it.Duration == 31536000"
            + " && it.PaymentOption == 'PARTIAL_UPFRONT' }.ReservedElasticsearchInstanceOfferingId";

    private static RequestSpecification es(String region) {
        return given().contentType("application/json").header("Authorization",
                "AWS4-HMAC-SHA256 Credential=AKID/20260101/" + region + "/es/aws4_request");
    }

    private static ValidatableResponse get(String region, String path) {
        return es(region).when().get("/2015-01-01/es" + path).then();
    }

    private static ValidatableResponse purchase(String region, String body) {
        return es(region).body(body).when().post("/2015-01-01/es" + PURCHASE).then();
    }

    private static String purchaseRequest(String offeringId, String name, int count) {
        return "{\"ReservedElasticsearchInstanceOfferingId\":\"" + offeringId + "\",\"ReservationName\":\"" + name
                + "\",\"InstanceCount\":" + count + "}";
    }

    private static String uniqueName() {
        return "legacy-ri-" + UUID.randomUUID();
    }

    @Test
    void offeringsAreListedInTheLegacySpelling() {
        String id = get(REGION, OFFERINGS).statusCode(200)
                .body("ReservedElasticsearchInstanceOfferings", hasSize(36))
                .body("ReservedElasticsearchInstanceOfferings.ElasticsearchInstanceType",
                        everyItem(endsWith(".elasticsearch")))
                .body("ReservedElasticsearchInstanceOfferings.ReservedElasticsearchInstanceOfferingId",
                        everyItem(matchesPattern(GUID)))
                .body("ReservedElasticsearchInstanceOfferings.CurrencyCode", everyItem(equalTo("USD")))
                .body("ReservedElasticsearchInstanceOfferings.UsagePrice", everyItem(equalTo(0.0f)))
                .body("ReservedElasticsearchInstanceOfferings.RecurringCharges.RecurringChargeFrequency.flatten()",
                        everyItem(equalTo("Hourly")))
                .body("NextToken", nullValue())
                .extract().path(ONE_YEAR_PARTIAL_M5_LARGE);

        get(REGION, OFFERINGS + "?offeringId=" + id).statusCode(200)
                .body("ReservedElasticsearchInstanceOfferings", hasSize(1))
                .body("ReservedElasticsearchInstanceOfferings[0].ReservedElasticsearchInstanceOfferingId", equalTo(id))
                .body("ReservedElasticsearchInstanceOfferings[0].Duration", equalTo(31536000))
                .body("ReservedElasticsearchInstanceOfferings[0].FixedPrice", equalTo(417.0f))
                .body("ReservedElasticsearchInstanceOfferings[0].RecurringCharges", hasSize(1))
                .body("ReservedElasticsearchInstanceOfferings[0].RecurringCharges[0].RecurringChargeAmount",
                        equalTo(0.048f));
        // The same offering has another ID in another Region.
        get(OTHER_REGION, OFFERINGS).statusCode(200)
                .body("ReservedElasticsearchInstanceOfferings", hasSize(36))
                .body("ReservedElasticsearchInstanceOfferings.ReservedElasticsearchInstanceOfferingId",
                        not(hasItem(id)));
        for (String region : new String[]{OTHER_REGION, REGION}) {
            String missing = region.equals(REGION) ? UUID.randomUUID().toString() : id;
            get(region, OFFERINGS + "?offeringId=" + missing).statusCode(409)
                    .body("__type", equalTo("ResourceNotFoundException"));
        }
    }

    @Test
    void offeringsArePagedAndTheirQueryIsChecked() {
        List<String> all = get(REGION, OFFERINGS).statusCode(200)
                .extract().path("ReservedElasticsearchInstanceOfferings.ReservedElasticsearchInstanceOfferingId");
        String ids = "ReservedElasticsearchInstanceOfferings.ReservedElasticsearchInstanceOfferingId";
        String token = get(REGION, OFFERINGS + "?maxResults=5").statusCode(200)
                .body(ids, equalTo(all.subList(0, 5)))
                .extract().path("NextToken");
        es(REGION).queryParam("maxResults", 5).queryParam("nextToken", token)
                .when().get("/2015-01-01/es" + OFFERINGS).then().statusCode(200)
                .body(ids, equalTo(all.subList(5, 10)));
        get(REGION, OFFERINGS + "?maxResults=100").statusCode(200).body("NextToken", nullValue());

        // A token belongs to the listing and Region that issued it.
        es(REGION).queryParam("nextToken", token).when().get("/2015-01-01/es" + RESERVATIONS)
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
        es(OTHER_REGION).queryParam("nextToken", token).when().get("/2015-01-01/es" + OFFERINGS)
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
        // An empty ID is an ID that breaks its pattern, not a request for every offering.
        for (String query : new String[]{"?maxResults=101", "?maxResults=many", "?offeringId=not-a-guid",
            "?offeringId=", "?offeringId=&maxResults=5"}) {
            get(REGION, OFFERINGS + query).statusCode(400).body("__type", equalTo("ValidationException"));
        }
        for (String query : new String[]{"?maxResults=101", "?reservationId=not-a-guid", "?reservationId="}) {
            get(REGION, RESERVATIONS + query).statusCode(400).body("__type", equalTo("ValidationException"));
        }
    }

    @Test
    void aPurchasedReservationIsDescribedWithThePricesOfItsOffering() {
        String offeringId = get(REGION, OFFERINGS).statusCode(200).extract().path(ONE_YEAR_PARTIAL_M5_LARGE);
        String name = uniqueName();
        String id = purchase(REGION, purchaseRequest(offeringId, name, 3)).statusCode(200)
                .body("ReservationName", equalTo(name))
                .body("ReservedElasticsearchInstanceId", matchesPattern(GUID))
                .extract().path("ReservedElasticsearchInstanceId");

        get(REGION, RESERVATIONS + "?reservationId=" + id).statusCode(200)
                .body("ReservedElasticsearchInstances", hasSize(1))
                .body("ReservedElasticsearchInstances[0].ReservedElasticsearchInstanceId", equalTo(id))
                .body("ReservedElasticsearchInstances[0].ReservationName", equalTo(name))
                .body("ReservedElasticsearchInstances[0].ReservedElasticsearchInstanceOfferingId",
                        equalTo(offeringId))
                .body("ReservedElasticsearchInstances[0].ElasticsearchInstanceType",
                        equalTo("m5.large.elasticsearch"))
                .body("ReservedElasticsearchInstances[0].ElasticsearchInstanceCount", equalTo(3))
                .body("ReservedElasticsearchInstances[0].Duration", equalTo(31536000))
                .body("ReservedElasticsearchInstances[0].PaymentOption", equalTo("PARTIAL_UPFRONT"))
                .body("ReservedElasticsearchInstances[0].FixedPrice", equalTo(417.0f))
                .body("ReservedElasticsearchInstances[0].UsagePrice", equalTo(0.0f))
                .body("ReservedElasticsearchInstances[0].CurrencyCode", equalTo("USD"))
                .body("ReservedElasticsearchInstances[0].RecurringCharges.RecurringChargeAmount", contains(0.048f))
                .body("ReservedElasticsearchInstances[0].RecurringCharges.RecurringChargeFrequency",
                        contains("Hourly"))
                .body("ReservedElasticsearchInstances[0].State", equalTo("active"))
                .body("ReservedElasticsearchInstances[0].StartTime", instanceOf(Number.class));
        get(REGION, RESERVATIONS).statusCode(200)
                .body("ReservedElasticsearchInstances.ReservedElasticsearchInstanceId", hasItem(id));

        // A reservation belongs to the Region it was bought in.
        get(OTHER_REGION, RESERVATIONS).statusCode(200)
                .body("ReservedElasticsearchInstances.ReservedElasticsearchInstanceId", not(hasItem(id)));
        get(OTHER_REGION, RESERVATIONS + "?reservationId=" + id).statusCode(409)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aPurchaseCountsOneInstanceWhenTheRequestGivesNoCount() {
        String offeringId = get(REGION, OFFERINGS).statusCode(200).extract().path(ONE_YEAR_PARTIAL_M5_LARGE);
        String name = uniqueName();
        String id = purchase(REGION, "{\"ReservedElasticsearchInstanceOfferingId\":\"" + offeringId
                + "\",\"ReservationName\":\"" + name + "\"}").statusCode(200)
                .extract().path("ReservedElasticsearchInstanceId");
        get(REGION, RESERVATIONS + "?reservationId=" + id).statusCode(200)
                .body("ReservedElasticsearchInstances[0].ElasticsearchInstanceCount", equalTo(1));
    }

    @Test
    void aPurchaseIsRefusedForATakenNameAnUnknownOfferingOrAnInvalidRequest() {
        String offeringId = get(REGION, OFFERINGS).statusCode(200).extract().path(ONE_YEAR_PARTIAL_M5_LARGE);
        String name = uniqueName();
        purchase(REGION, purchaseRequest(offeringId, name, 1)).statusCode(200);
        int before = reservationCount();

        purchase(REGION, purchaseRequest(offeringId, name, 1)).statusCode(409)
                .body("__type", equalTo("ResourceAlreadyExistsException"));
        purchase(REGION, purchaseRequest(UUID.randomUUID().toString(), uniqueName(), 1)).statusCode(409)
                .body("__type", equalTo("ResourceNotFoundException"));
        // An offering is bought in its own Region.
        purchase(OTHER_REGION, purchaseRequest(offeringId, uniqueName(), 1)).statusCode(409)
                .body("__type", equalTo("ResourceNotFoundException"));
        for (String body : new String[]{
            purchaseRequest(offeringId, uniqueName(), 0),
            purchaseRequest(offeringId, "four", 1),
            purchaseRequest(offeringId, "n".repeat(65), 1),
            purchaseRequest("not-a-guid", uniqueName(), 1),
            "{\"ReservationName\":\"" + uniqueName() + "\"}",
            "{\"ReservedElasticsearchInstanceOfferingId\":\"" + offeringId + "\"}",
            "{}", "[]"}) {
            purchase(REGION, body).statusCode(400).body("__type", equalTo("ValidationException"));
        }
        assertEquals(before, reservationCount());
    }

    private static int reservationCount() {
        List<Object> reservations = get(REGION, RESERVATIONS + "?maxResults=100").statusCode(200)
                .extract().path("ReservedElasticsearchInstances");
        return reservations.size();
    }
}
