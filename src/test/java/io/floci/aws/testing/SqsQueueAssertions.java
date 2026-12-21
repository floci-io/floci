package io.floci.aws.testing;

import io.restassured.specification.RequestSpecification;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** Checks that a queue does not exist, as a test does after a stack, a rollback or a condition was to create none. */
public final class SqsQueueAssertions {

    private SqsQueueAssertions() {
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
