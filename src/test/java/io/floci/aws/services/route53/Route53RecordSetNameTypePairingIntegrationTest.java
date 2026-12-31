package io.floci.aws.services.route53;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.route53.Route53HostedZoneTestSupport.createZone;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Route 53 reads {@code StartRecordType} as a refinement of {@code StartRecordName}, so a listing that
 * names a type without a name has nothing to refine and the API reference answers it with InvalidInput.
 *
 * <p>The reference says: "Constraint: Specifying `type` without specifying `name` returns an
 * `InvalidInput` error."
 */
@QuarkusTest
class Route53RecordSetNameTypePairingIntegrationTest {

    @Test
    void typeWithoutNameIsRejectedAsInvalidInput() {
        String zoneId = createZone("pairing.example.com.", "ref-pairing");

        given().get("/2013-04-01/hostedzone/" + zoneId + "/rrset?type=A")
                .then()
                .statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidInput"))
                // AWS answers this one with a code and no message.
                .body(containsString("<Message></Message>"));
    }

    @Test
    void aNameWithOrWithoutATypeStillLists() {
        String zoneId = createZone("paired.example.com.", "ref-paired");

        given().get("/2013-04-01/hostedzone/" + zoneId + "/rrset?name=paired.example.com.")
                .then().statusCode(200)
                .body(containsString("<Type>SOA</Type>"));
        given().get("/2013-04-01/hostedzone/" + zoneId + "/rrset?name=paired.example.com.&type=NS")
                .then().statusCode(200)
                .body(containsString("<Type>NS</Type>"));
    }
}
