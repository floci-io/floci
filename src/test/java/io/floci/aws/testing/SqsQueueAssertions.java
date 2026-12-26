package io.floci.aws.testing;

import io.restassured.specification.RequestSpecification;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** Checks whether a queue exists, as a test does after a stack, a rollback or a condition was to create one or none. */
public final class SqsQueueAssertions {

    private SqsQueueAssertions() {
    }

    /** Asserts that the default account has a queue named {@code queueName} and returns its URL. */
    public static String queueUrl(String queueName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", queueName)
        .when().post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("GetQueueUrlResponse.GetQueueUrlResult.QueueUrl");
    }

    /** Asserts that the default account has a queue named {@code queueName} and returns its VisibilityTimeout. */
    public static String visibilityTimeout(String queueName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueAttributes")
            .formParam("QueueUrl", queueUrl(queueName))
            .formParam("AttributeName.1", "VisibilityTimeout")
        .when().post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("**.find { it.Name == 'VisibilityTimeout' }.Value");
    }

    /** Asserts that the default account has no queue named {@code queueName}. */
    public static void assertQueueAbsent(String queueName) {
        assertQueueAbsent(queueName, null);
    }

    /**
     * Asserts that no queue named {@code queueName} exists in the account {@code authorization} signs for (the default
     * account when null): {@code GetQueueUrl} answers 400 with the Query protocol's
     * {@code AWS.SimpleQueueService.NonExistentQueue}, the legacy code of the JSON protocol's {@code QueueDoesNotExist}.
     */
    public static void assertQueueAbsent(String queueName, String authorization) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", queueName);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        request.when().post("/")
        .then()
            .statusCode(400)
            .body(containsString("AWS.SimpleQueueService.NonExistentQueue"));
    }
}
