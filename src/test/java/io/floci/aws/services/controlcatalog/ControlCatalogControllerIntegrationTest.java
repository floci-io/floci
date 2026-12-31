package io.floci.aws.services.controlcatalog;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class ControlCatalogControllerIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void getControlReturnsRcpMetadataForEnterprisePerimeterControl() {
        String arn = "arn:aws:controlcatalog:::control/7mo7a2h2ebsq71l8k6uzr96ou";

        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{\"ControlArn\":\"" + arn + "\"}")
                .when()
                .post("/get-control")
                .then()
                .statusCode(200)
                .body("Arn", equalTo(arn))
                .body("Aliases", hasItem("CT.S3.PV.5"))
                .body("Behavior", equalTo("PREVENTIVE"))
                .body("RegionConfiguration.Scope", equalTo("GLOBAL"))
                .body("Implementation.Type", equalTo("AWS::Organizations::Policy::RESOURCE_CONTROL_POLICY"))
                .body("Parameters.Name", hasItem("ExemptedPrincipalArns"));
    }

    @Test
    void getControlDistinguishesLegacyScpFromDetectiveConfigRule() {
        given()
                .contentType("application/json")
                .header("Authorization", auth("us-west-2"))
                .body("{\"ControlArn\":\"arn:aws:controltower:us-west-2::control/AWS-GR_RESTRICT_ROOT_USER\"}")
                .when()
                .post("/get-control")
                .then()
                .statusCode(200)
                .body("Behavior", equalTo("PREVENTIVE"))
                .body("RegionConfiguration.Scope", equalTo("GLOBAL"))
                .body("Implementation.Type", equalTo("AWS::Organizations::Policy::SERVICE_CONTROL_POLICY"));

        given()
                .contentType("application/json")
                .header("Authorization", auth("us-west-2"))
                .body("{\"ControlArn\":\"arn:aws:controltower:us-west-2::control/AWS-GR_RDS_STORAGE_ENCRYPTED\"}")
                .when()
                .post("/get-control")
                .then()
                .statusCode(200)
                .body("Behavior", equalTo("DETECTIVE"))
                .body("RegionConfiguration.Scope", equalTo("REGIONAL"))
                .body("RegionConfiguration.DeployableRegions[0]", equalTo("us-west-2"))
                .body("Implementation.Type", equalTo("AWS::Config::ConfigRule"));
    }

    @Test
    void getControlRejectsMissingAndMalformedArn() {
        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{}")
                .when()
                .post("/get-control")
                .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"));

        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{\"ControlArn\":\"not-an-arn-but-long-enough-to-pass-length-check\"}")
                .when()
                .post("/get-control")
                .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"));
    }

    @Test
    void getControlReturnsResourceNotFoundForUnknownWellFormedControl() {
        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{\"ControlArn\":\"arn:aws:controlcatalog:::control/aaaaaaaaaaaaaaaaaaaaaaaaa\"}")
                .when()
                .post("/get-control")
                .then()
                .statusCode(404)
                .body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void listControlsSupportsImplementationFilterAndPagination() {
        String filter = "{\"Filter\":{\"Implementations\":{\"Types\":[\"AWS::Organizations::Policy::RESOURCE_CONTROL_POLICY\"]}}}";
        Response firstPage = given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body(filter)
                .when()
                .post("/list-controls?maxResults=2")
                .then()
                .statusCode(200)
                .body("Controls.size()", equalTo(2))
                .body("Controls[0].Implementation.Type", equalTo("AWS::Organizations::Policy::RESOURCE_CONTROL_POLICY"))
                .body("NextToken", notNullValue())
                .extract().response();

        List<String> allArns = new ArrayList<>(firstPage.path("Controls.Arn"));
        Response secondPage = given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body(filter)
                .when()
                .post("/list-controls?maxResults=2&nextToken=" + firstPage.path("NextToken"))
                .then()
                .statusCode(200)
                .body("Controls.size()", equalTo(2))
                .body("NextToken", notNullValue())
                .extract().response();
        allArns.addAll(secondPage.path("Controls.Arn"));

        Response finalPage = given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body(filter)
                .when()
                .post("/list-controls?maxResults=2&nextToken=" + secondPage.path("NextToken"))
                .then()
                .statusCode(200)
                .body("Controls.size()", equalTo(1))
                .body("NextToken", nullValue())
                .extract().response();
        allArns.addAll(finalPage.path("Controls.Arn"));
        assertEquals(5, allArns.size());
        assertEquals(5, new HashSet<>(allArns).size());

        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{}")
                .when()
                .post("/list-controls?maxResults=0")
                .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"));
    }

    @Test
    void listControlsSupportsIdentifierAndProviderFilters() {
        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{\"Filter\":{\"Implementations\":{\"Identifiers\":[\"S3_BUCKET_VERSIONING_ENABLED\"]},\"GovernedProviders\":[\"AWS\"]}}")
                .when()
                .post("/list-controls")
                .then()
                .statusCode(200)
                .body("Controls.size()", equalTo(1))
                .body("Controls[0].Implementation.Identifier", equalTo("S3_BUCKET_VERSIONING_ENABLED"))
                .body("Controls[0].GovernedProviders[0]", equalTo("AWS"));

        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{\"Filter\":{\"GovernedProviders\":[\"invalid\"]}}")
                .when()
                .post("/list-controls")
                .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"));
    }

    @Test
    void listsControlMappingsByFilterAndPage() {
        String arn = "arn:aws:controlcatalog:::control/1038h7d21e6g8i10g6v3xsssi";
        String filter = "{\"Filter\":{\"ControlArns\":[\"" + arn + "\"]}}";
        String token = given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body(filter)
                .when()
                .post("/list-control-mappings?maxResults=30")
                .then()
                .statusCode(200)
                .body("ControlMappings.size()", equalTo(30))
                .body("ControlMappings.ControlArn", everyItem(equalTo(arn)))
                .extract().path("NextToken");
        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .queryParam("nextToken", token)
                .body(filter)
                .when()
                .post("/list-control-mappings")
                .then()
                .statusCode(200)
                .body("ControlMappings.size()", equalTo(3))
                .body("NextToken", nullValue());
        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{\"Filter\":{\"MappingTypes\":[\"OTHER\"]}}")
                .when()
                .post("/list-control-mappings")
                .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"));
    }

    @Test
    void listsTheOntologyByFilterAndPage() {
        String domain = given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .when()
                .post("/domains?maxResults=5")
                .then()
                .statusCode(200)
                .body("Domains.size()", equalTo(5))
                .body("Domains[0].CreateTime", equalTo(1710288000))
                .body("NextToken", notNullValue())
                .extract().path("Domains[0].Arn");

        String objective = given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{\"ObjectiveFilter\":{\"Domains\":[{\"Arn\":\"" + domain + "\"}]}}")
                .when()
                .post("/objectives")
                .then()
                .statusCode(200)
                .body("Objectives.Domain.Arn", everyItem(equalTo(domain)))
                .extract().path("Objectives[0].Arn");

        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{\"CommonControlFilter\":{\"Objectives\":[{\"Arn\":\"" + objective + "\"}]}}")
                .when()
                .post("/common-controls")
                .then()
                .statusCode(200)
                .body("CommonControls.size()", greaterThan(0))
                .body("CommonControls.Objective.Arn", everyItem(equalTo(objective)));

        given()
                .contentType("application/json")
                .header("Authorization", auth("us-east-1"))
                .body("{}")
                .when()
                .post("/common-controls?nextToken=made-up")
                .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"));
    }

    @Test
    void listsRefuseABodyThatIsNotAnObject() {
        for (String path : List.of("/objectives", "/common-controls", "/list-controls", "/list-control-mappings")) {
            for (String body : List.of("[]", "\"text\"", "null")) {
                given()
                        .contentType("application/json")
                        .header("Authorization", auth("us-east-1"))
                        .body(body)
                        .when()
                        .post(path)
                        .then()
                        .statusCode(400)
                        .body("__type", containsString("SerializationException"));
            }
        }
    }

    @Test
    void healthReportsControlCatalogService() {
        given()
                .when()
                .get("/_floci/health")
                .then()
                .statusCode(200)
                .body(containsString("controlcatalog"));
    }

    private static String auth(String region) {
        return "AWS4-HMAC-SHA256 Credential=000000000000/20260904/" + region + "/controlcatalog/aws4_request";
    }
}
