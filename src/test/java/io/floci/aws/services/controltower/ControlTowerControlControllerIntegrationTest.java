package io.floci.aws.services.controltower;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class ControlTowerControlControllerIntegrationTest {
    private static final String TARGET = "arn:aws:organizations::000000000000:ou/o-example/ou-example-12345678";

    @BeforeAll
    static void configureRestAssured() { RestAssuredJsonUtils.configureAwsContentTypes(); }

    @Test
    void enableListGetUpdateResetAndPoll() {
        String control = "arn:aws:controlcatalog:::control/7mo7a2h2ebsq71l8k6uzr96ou";
        String enabledArn = post("/enable-control", "{\"controlIdentifier\":\"" + control
                + "\",\"targetIdentifier\":\"" + TARGET + "\",\"tags\":{\"managed_by\":\"cloud-launchpad\"}}")
                .then().statusCode(200).body("operationIdentifier", notNullValue()).extract().path("arn");

        post("/list-enabled-controls", "{\"targetIdentifier\":\"" + TARGET + "\"}")
                .then().statusCode(200).body("enabledControls", hasSize(1))
                .body("enabledControls[0].controlIdentifier", equalTo(control));
        post("/get-enabled-control", "{\"enabledControlIdentifier\":\"" + enabledArn + "\"}")
                .then().statusCode(200).body("enabledControlDetails.statusSummary.status", equalTo("SUCCEEDED"));

        String update = post("/update-enabled-control", "{\"enabledControlIdentifier\":\"" + enabledArn
                + "\",\"parameters\":[{\"key\":\"ExemptedPrincipalArns\",\"value\":[\"arn:aws:iam::000000000000:role/Admin\"]}]}")
                .then().statusCode(200).extract().path("operationIdentifier");
        post("/get-control-operation", "{\"operationIdentifier\":\"" + update + "\"}")
                .then().statusCode(200).body("controlOperation.operationType", equalTo("UPDATE_ENABLED_CONTROL"))
                .body("controlOperation.status", equalTo("SUCCEEDED"));

        String reset = post("/reset-enabled-control", "{\"enabledControlIdentifier\":\"" + enabledArn + "\"}")
                .then().statusCode(200).extract().path("operationIdentifier");
        post("/get-control-operation", "{\"operationIdentifier\":\"" + reset + "\"}")
                .then().statusCode(200).body("controlOperation.operationType", equalTo("RESET_ENABLED_CONTROL"));
    }

    @Test
    void disabledControlsAreGoneAndTheirOperationsStayListed() {
        String target = "arn:aws:organizations::000000000000:ou/o-example/ou-example-disable1";
        String first = "arn:aws:controltower:us-east-1::control/AWS-GR_EBS_OPTIMIZED_INSTANCE";
        String second = "arn:aws:controltower:us-east-1::control/AWS-GR_ENCRYPTED_VOLUMES";
        String firstPair = "{\"controlIdentifier\":\"" + first + "\",\"targetIdentifier\":\"" + target + "\"}";
        String secondPair = "{\"controlIdentifier\":\"" + second + "\",\"targetIdentifier\":\"" + target + "\"}";
        post("/enable-control", firstPair).then().statusCode(200);
        String secondArn = post("/enable-control", secondPair).then().statusCode(200).extract().path("arn");

        String byPair = post("/disable-control", firstPair)
                .then().statusCode(200).extract().path("operationIdentifier");
        String byArn = post("/disable-control", "{\"enabledControlIdentifier\":\"" + secondArn + "\"}")
                .then().statusCode(200).extract().path("operationIdentifier");

        post("/list-enabled-controls", "{\"targetIdentifier\":\"" + target + "\"}")
                .then().statusCode(200).body("enabledControls", hasSize(0));
        post("/disable-control", firstPair)
                .then().statusCode(404).body("__type", containsString("ResourceNotFoundException"));
        post("/get-control-operation", "{\"operationIdentifier\":\"" + byArn + "\"}")
                .then().statusCode(200).body("controlOperation.operationType", equalTo("DISABLE_CONTROL"))
                .body("controlOperation.enabledControlIdentifier", equalTo(secondArn));

        String targetFilter = "\"targetIdentifiers\":[\"" + target + "\"]";
        post("/list-control-operations", "{\"filter\":{" + targetFilter + "}}")
                .then().statusCode(200).body("controlOperations", hasSize(4))
                .body("controlOperations[0].startTime", notNullValue());
        String next = post("/list-control-operations", "{\"maxResults\":1,\"filter\":{" + targetFilter
                + ",\"controlOperationTypes\":[\"DISABLE_CONTROL\"]}}")
                .then().statusCode(200).body("controlOperations.operationIdentifier", contains(byArn))
                .extract().path("nextToken");
        post("/list-control-operations", "{\"maxResults\":1,\"nextToken\":\"" + next + "\",\"filter\":{"
                + targetFilter + ",\"controlOperationTypes\":[\"DISABLE_CONTROL\"]}}")
                .then().statusCode(200).body("controlOperations.operationIdentifier", contains(byPair))
                .body("nextToken", nullValue());
    }

    @Test
    void disableAndListOperationsRejectIncompleteRequests() {
        post("/disable-control", "{\"targetIdentifier\":\"" + TARGET + "\"}")
                .then().statusCode(400).body("__type", containsString("ValidationException"));
        post("/list-control-operations", "{\"filter\":{\"statuses\":[\"DONE\"]}}")
                .then().statusCode(400).body("__type", containsString("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value 'DONE' at 'filter.statuses' failed to "
                        + "satisfy constraint: Member must satisfy enum value set: [SUCCEEDED, FAILED, IN_PROGRESS]"));
        post("/list-control-operations", "{\"filter\":{\"statuses\":[\"FAILED\",\"SUCCEEDED\"]}}")
                .then().statusCode(400).body("__type", containsString("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value at 'filter.statuses' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 1"));
    }

    @Test
    void enabledControlTagsCanBeListedAddedAndRemoved() {
        String control = "arn:aws:controltower:us-east-1::control/AWS-GR_EBS_OPTIMIZED_INSTANCE";
        String target = "arn:aws:organizations::000000000000:ou/o-example/ou-example-tagged01";
        String enabledArn = post("/enable-control", "{\"controlIdentifier\":\"" + control
                + "\",\"targetIdentifier\":\"" + target + "\",\"tags\":{\"env\":\"test\"}}")
                .then().statusCode(200).extract().path("arn");

        given().header("Authorization", auth()).get("/tags/" + enabledArn)
                .then().statusCode(200).body("tags.env", equalTo("test"));
        given().contentType("application/json").header("Authorization", auth())
                .body("{\"tags\":{\"team\":\"platform\"}}").post("/tags/" + enabledArn)
                .then().statusCode(204);
        given().header("Authorization", auth()).queryParam("tagKeys", "env").delete("/tags/" + enabledArn)
                .then().statusCode(204);
        given().header("Authorization", auth()).get("/tags/" + enabledArn)
                .then().statusCode(200).body("tags.team", equalTo("platform")).body("tags.env", nullValue());
    }

    @Test
    void duplicateEnableAndMissingResourcesReturnAwsErrors() {
        String control = "arn:aws:controltower:us-east-1::control/AWS-GR_RDS_STORAGE_ENCRYPTED";
        String body = "{\"controlIdentifier\":\"" + control + "\",\"targetIdentifier\":\"" + TARGET + "\"}";
        post("/enable-control", body).then().statusCode(200);
        post("/enable-control", body).then().statusCode(409).body("__type", containsString("ConflictException"));
        post("/get-enabled-control", "{\"enabledControlIdentifier\":\"arn:aws:controltower:us-east-1:000000000000:enabledcontrol/missing\"}")
                .then().statusCode(404).body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void updateRequiresDifferentParametersAndResetRejectsScp() {
        String control = "arn:aws:controltower:us-east-1::control/AWS-GR_RESTRICT_ROOT_USER";
        String enabledArn = post("/enable-control", "{\"controlIdentifier\":\"" + control
                + "\",\"targetIdentifier\":\"" + TARGET + "\",\"parameters\":[{\"key\":\"ExemptAssumeRoot\",\"value\":false}]}")
                .then().statusCode(200).extract().path("arn");
        post("/update-enabled-control", "{\"enabledControlIdentifier\":\"" + enabledArn
                + "\",\"parameters\":[{\"key\":\"ExemptAssumeRoot\",\"value\":false}]}")
                .then().statusCode(400).body("__type", containsString("ValidationException"));
        post("/reset-enabled-control", "{\"enabledControlIdentifier\":\"" + enabledArn + "\"}")
                .then().statusCode(400).body("__type", containsString("ValidationException"));
    }

    @Test
    void listEnabledControlsRejectsNegativeNextToken() {
        post("/list-enabled-controls", "{\"nextToken\":\"-1\"}")
                .then().statusCode(400).body("__type", containsString("ValidationException"));
    }

    @Test
    void listEnabledControlsPreservesPageSizeParsingAndErrors() {
        String target = "arn:aws:organizations::000000000000:ou/o-example/ou-page-12345678";
        for (String control : new String[] {
                "arn:aws:controltower:us-east-1::control/AWS-GR_EBS_OPTIMIZED_INSTANCE",
                "arn:aws:controltower:us-east-1::control/AWS-GR_RDS_STORAGE_ENCRYPTED"}) {
            post("/enable-control", "{\"controlIdentifier\":\"" + control
                    + "\",\"targetIdentifier\":\"" + target + "\"}")
                    .then().statusCode(200);
        }
        String body = "{\"targetIdentifier\":\"" + target + "\"";
        post("/list-enabled-controls", body + ",\"maxResults\":1}")
                .then().statusCode(200).body("enabledControls", hasSize(1))
                .body("nextToken", equalTo("1"));
        for (String suffix : new String[] {"}", ",\"maxResults\":null}", ",\"maxResults\":100}",
                ",\"maxResults\":101}", ",\"maxResults\":200}"}) {
            post("/list-enabled-controls", body + suffix)
                    .then().statusCode(200).body("enabledControls", hasSize(2));
        }
        for (String value : new String[] {"0", "201", "\"1\""}) {
            post("/list-enabled-controls", body + ",\"maxResults\":" + value + "}")
                    .then().statusCode(400).body("__type", containsString("ValidationException"))
                    .body("message", equalTo("maxResults must be between 1 and 200."));
        }
        post("/list-control-operations", "{\"maxResults\":101}")
                .then().statusCode(400).body("__type", containsString("ValidationException"))
                .body("message", equalTo("maxResults must be between 1 and 100."));
    }

    @Test
    void listEnabledControlsUsesDocumentedDefaultPageSize() {
        String target = "arn:aws:organizations::000000000000:ou/o-example/ou-default-12345678";
        for (int index = 0; index < 101; index++) {
            String control = "arn:aws:controltower:us-east-1::control/AWS-GR_PAGE_SIZE_" + index;
            post("/enable-control", "{\"controlIdentifier\":\"" + control
                    + "\",\"targetIdentifier\":\"" + target + "\"}")
                    .then().statusCode(200);
        }

        post("/list-enabled-controls", "{\"targetIdentifier\":\"" + target + "\"}")
                .then().statusCode(200).body("enabledControls", hasSize(100))
                .body("nextToken", equalTo("100"));
        post("/list-enabled-controls", "{\"targetIdentifier\":\"" + target
                + "\",\"maxResults\":200}")
                .then().statusCode(200).body("enabledControls", hasSize(101))
                .body("nextToken", nullValue());
    }

    @Test
    void validationRejectsMalformedIdentifiersAndOperationIds() {
        post("/enable-control", "{\"controlIdentifier\":\"bad\",\"targetIdentifier\":\"" + TARGET + "\"}")
                .then().statusCode(400).body("__type", containsString("ValidationException"));
        post("/get-control-operation", "{\"operationIdentifier\":\"bad\"}")
                .then().statusCode(400).body("__type", containsString("ValidationException"));
    }

    private static Response post(String path, String body) {
        return given().contentType("application/json").header("Authorization", auth()).body(body).post(path);
    }

    private static String auth() {
        return "AWS4-HMAC-SHA256 Credential=000000000000/20260904/us-east-1/controltower/aws4_request";
    }
}
