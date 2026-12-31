package io.floci.aws.services.appintegrations;

import io.floci.aws.testing.PartitionMatrix;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

/** Applications, served on the path AppConfig has too, and data integration associations. */
@QuarkusTest
class AppIntegrationsApplicationsIntegrationTest {

    @Test
    void anApplicationLivesBesideAppConfigsApplications() {
        String appConfigName = "beside-" + UUID.randomUUID();
        String appConfigId = given().contentType("application/json").body("{\"Name\":\"" + appConfigName + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        String id = null;
        try {
            String arn = signed().body("""
                    {
                      "Name": "Order desk",
                      "Namespace": "example.orders",
                      "ApplicationSourceConfig": {"ExternalUrlConfig": {"AccessUrl": "https://orders.example.com"}},
                      "Permissions": ["User.Details.View"],
                      "InitializationTimeout": 5000,
                      "Tags": {"team": "orders"}
                    }
                    """).post("/applications").then().statusCode(200).body("Id", notNullValue())
                    .body("Arn", containsString(":application/")).extract().path("Arn");
            id = arn.substring(arn.lastIndexOf('/') + 1);
            String path = "/applications/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);

            signed().urlEncodingEnabled(false).get(path).then().statusCode(200)
                    .body("Id", equalTo(id)).body("Name", equalTo("Order desk"))
                    .body("Namespace", equalTo("example.orders")).body("ApplicationType", equalTo("STANDARD"))
                    .body("ApplicationSourceConfig.ExternalUrlConfig.AccessUrl", equalTo("https://orders.example.com"))
                    .body("Permissions", equalTo(List.of("User.Details.View")))
                    .body("InitializationTimeout", equalTo(5000)).body("LastModifiedRegion", equalTo("us-east-1"))
                    .body("CreatedTime", notNullValue()).body("Tags.team", equalTo("orders"));
            signed().body("{\"Description\":\"desk\",\"ApplicationType\":\"SERVICE\"}").patch("/applications/" + id)
                    .then().statusCode(200);
            signed().get("/applications/" + id).then().statusCode(200).body("Description", equalTo("desk"))
                    .body("IsService", equalTo(true));
            signed().queryParam("applicationType", "SERVICE").get("/applications").then().statusCode(200)
                    .body("Applications.Id", hasItem(id)).body("Applications.Id", not(hasItem(appConfigId)));
            signed().queryParam("applicationType", "MCP_SERVER").get("/applications").then().statusCode(200)
                    .body("Applications.Id", not(hasItem(id)));
            signed().queryParam("maxResults", "0").get("/applications").then().statusCode(400)
                    .body("__type", equalTo("InvalidRequestException"));
            signed().queryParam("maxResults", "ten").get("/applications").then().statusCode(400)
                    .body("__type", equalTo("SerializationException"));
            signed().queryParam("force", "maybe").delete("/applications/" + id).then().statusCode(400)
                    .body("__type", equalTo("SerializationException"));
            signed().get("/applications/" + id + "/associations").then().statusCode(200)
                    .body("ApplicationAssociations", hasSize(0));
            signed().get("/tags/{arn}", arn).then().statusCode(200).body("tags.team", equalTo("orders"));

            signed().queryParam("force", true).delete("/applications/" + id).then().statusCode(200);
            signed().get("/applications/" + id).then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"));
            given().get("/applications/" + appConfigId).then().statusCode(200)
                    .body("Name", equalTo(appConfigName));
        } finally {
            given().delete("/applications/" + appConfigId).then().statusCode(204);
            if (id != null) {
                signed().queryParam("force", true).delete("/applications/" + id);
            }
        }
    }

    @Test
    void anAssociationIsListedAndUpdated() {
        // AppIntegrations has no operation that deletes an association, so its data integration stays.
        String id = signed().body("{\"Name\":\"data-" + UUID.randomUUID() + "\",\"KmsKey\":\"key/abc\"}")
                .post("/dataIntegrations")
                .then().statusCode(200).extract().path("Id");
        String associations = "/dataIntegrations/" + id + "/associations";
        String associationId = signed().body("""
                {
                  "ClientId": "client",
                  "DestinationURI": "s3://bucket/prefix",
                  "ExecutionConfiguration": {
                    "ExecutionMode": "ON_DEMAND",
                    "OnDemandConfiguration": {"StartTime": "1735689600000"}
                  }
                }
                """).post(associations).then().statusCode(200)
                .body("DataIntegrationArn", containsString(":data-integration/" + id))
                .extract().path("DataIntegrationAssociationId");

        signed().body("""
                {"ExecutionConfiguration": {
                  "ExecutionMode": "SCHEDULED", "ScheduleConfiguration": {"ScheduleExpression": "rate(1 hour)"}}}
                """).patch(associations + "/" + associationId).then().statusCode(200);
        signed().get(associations).then().statusCode(200).body("DataIntegrationAssociations", hasSize(1))
                .body("DataIntegrationAssociations[0].DataIntegrationAssociationArn",
                        containsString(":data-integration-association/" + id + "/" + associationId))
                .body("DataIntegrationAssociations[0].ClientId", equalTo("client"))
                .body("DataIntegrationAssociations[0].DestinationURI", equalTo("s3://bucket/prefix"))
                .body("DataIntegrationAssociations[0].ExecutionConfiguration.ExecutionMode", equalTo("SCHEDULED"));
        signed().body("{\"ExecutionConfiguration\":{}}").patch(associations + "/" + associationId).then()
                .statusCode(400).body("__type", equalTo("InvalidRequestException"));
        signed().delete("/dataIntegrations/" + id).then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
    }

    private static RequestSpecification signed() {
        return given().header("Authorization", PartitionMatrix.sigV4Auth("us-east-1", "app-integrations"))
                .contentType("application/json");
    }
}
