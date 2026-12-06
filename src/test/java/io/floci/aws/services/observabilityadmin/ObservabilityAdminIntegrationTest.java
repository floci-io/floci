package io.floci.aws.services.observabilityadmin;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;

/** The resource tags for telemetry feature, and the Resource Explorer managed view and index its start creates. */
@QuarkusTest
class ObservabilityAdminIntegrationTest {
    // An account of its own, so the managed view and index the feature creates show in no other test's account.
    private static final String ACCOUNT = "717171717171";

    @Test
    void theFeatureStartsWithItsManagedViewAndStopsKeepingIt() {
        String region = "eu-west-3";
        post(region, "/GetTelemetryEnrichmentStatus")
                .then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));

        String viewArn = post(region, "/StartTelemetryEnrichment")
                .then().statusCode(202)
                .body("Status", equalTo("Running"))
                .body("AwsResourceExplorerManagedViewArn", matchesPattern("arn:aws:resource-explorer-2:" + region
                        + ":" + ACCOUNT + ":managed-view/AWSManagedViewForResourceTagsForTelemetry/[0-9a-f-]{36}"))
                .extract().path("AwsResourceExplorerManagedViewArn");
        post(region, "/GetTelemetryEnrichmentStatus")
                .then().statusCode(200)
                .body("Status", equalTo("Running"))
                .body("AwsResourceExplorerManagedViewArn", equalTo(viewArn));

        resourceExplorer(region, "/GetManagedView", "{\"ManagedViewArn\":\"" + viewArn + "\"}")
                .then().statusCode(200)
                .body("ManagedView.ManagedViewArn", equalTo(viewArn))
                .body("ManagedView.ManagedViewName", equalTo("AWSManagedViewForResourceTagsForTelemetry"))
                .body("ManagedView.TrustedService", equalTo("telemetry-enablement.observabilityadmin.amazonaws.com"))
                .body("ManagedView.Owner", equalTo(ACCOUNT))
                .body("ManagedView.Scope", equalTo("arn:aws:iam::" + ACCOUNT + ":root"))
                .body("ManagedView.IncludedProperties[0].Name", equalTo("tags"));
        resourceExplorer(region, "/ListManagedViews",
                "{\"ServicePrincipal\":\"telemetry-enablement.observabilityadmin.amazonaws.com\"}")
                .then().statusCode(200)
                .body("ManagedViews", contains(viewArn));
        resourceExplorer(region, "/ListManagedViews", "{\"ServicePrincipal\":\"ssm.amazonaws.com\"}")
                .then().statusCode(200)
                .body("ManagedViews", empty());
        resourceExplorer(region, "/ListIndexes", "{\"Regions\":[\"" + region + "\"]}")
                .then().statusCode(200)
                .body("Indexes.Region", hasItem(region));

        post(region, "/StopTelemetryEnrichment")
                .then().statusCode(202)
                .body("Status", equalTo("Stopped"))
                .body("$", not(hasKey("AwsResourceExplorerManagedViewArn")));
        post(region, "/StopTelemetryEnrichment")
                .then().statusCode(202)
                .body("Status", equalTo("Stopped"));
        post(region, "/GetTelemetryEnrichmentStatus")
                .then().statusCode(200)
                .body("Status", equalTo("Stopped"))
                .body("$", not(hasKey("AwsResourceExplorerManagedViewArn")));
        resourceExplorer(region, "/GetManagedView", "{\"ManagedViewArn\":\"" + viewArn + "\"}")
                .then().statusCode(200);

        post(region, "/StartTelemetryEnrichment")
                .then().statusCode(202)
                .body("AwsResourceExplorerManagedViewArn", equalTo(viewArn));
    }

    @Test
    void stoppingAFeatureNeverStartedChangesNothing() {
        String region = "ap-southeast-4";
        post(region, "/StopTelemetryEnrichment")
                .then().statusCode(202)
                .body("Status", equalTo("Stopped"));

        post(region, "/GetTelemetryEnrichmentStatus")
                .then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    private static Response post(String region, String path) {
        return given()
                .header("Authorization", auth(region, "observabilityadmin"))
                .when().post(path);
    }

    private static Response resourceExplorer(String region, String path, String body) {
        return given()
                .header("Authorization", auth(region, "resource-explorer-2"))
                .contentType("application/json")
                .body(body)
                .when().post(path);
    }

    private static String auth(String region, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/" + region + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
