package io.floci.aws.services.sns;

import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement SNS invokes a subscribed function only when the function's policy lets
 * {@code sns.amazonaws.com} invoke it for the topic, as on AWS, where a function in the topic's own account needs
 * that permission too (measured, us-east-1, 2026-12-20). A notification the function refuses goes to the
 * subscription's dead-letter queue, if that queue's policy admits it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SnsLambdaDeliveryPolicyEnforcementIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "575757575757";

    @InjectSpy
    LambdaService lambdaService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeEach
    void stubInvocations() {
        clearInvocations(lambdaService);
        doReturn(new InvokeResult(202, null, new byte[0], null, "req"))
                .when(lambdaService).invoke(anyString(), anyString(), any(), eq(InvocationType.Event));
    }

    @Test
    void aFunctionWithoutAPermissionIsNotInvoked() {
        String topicArn = createTopic();
        String function = createFunction();
        subscribe(topicArn, function);

        publish(topicArn);

        assertNotInvoked(function);
    }

    @ParameterizedTest
    @ValueSource(strings = {"source-arn", "no-condition", "source-account"})
    void aPermissionForSnsAndTheTopicInvokesTheFunction(String grant) {
        String topicArn = createTopic();
        String function = createFunction();
        switch (grant) {
            case "source-arn" -> addPermission(function, "sns.amazonaws.com", "\"SourceArn\":\"" + topicArn + "\"");
            case "no-condition" -> addPermission(function, "sns.amazonaws.com", null);
            default -> addPermission(function, "sns.amazonaws.com", "\"SourceAccount\":\"" + OWNER + "\"");
        }
        subscribe(topicArn, function);

        publish(topicArn);

        verify(lambdaService).invoke(eq(REGION), eq(function), any(), eq(InvocationType.Event));
    }

    @ParameterizedTest
    @ValueSource(strings = {"another-topic", "account"})
    void aPermissionThatDoesNotAdmitSnsForTheTopicDoesNotInvokeTheFunction(String grant) {
        String topicArn = createTopic();
        String function = createFunction();
        if ("another-topic".equals(grant)) {
            addPermission(function, "sns.amazonaws.com", "\"SourceArn\":\"" + createTopic() + "\"");
        } else {
            addPermission(function, OWNER, null);
        }
        subscribe(topicArn, function);

        publish(topicArn);

        assertNotInvoked(function);
    }

    @Test
    void aRefusedNotificationGoesToADeadLetterQueueThatAdmitsSns() {
        String topicArn = createTopic();
        String function = createFunction();
        String deadLetter = EnforcementFixtures.createQueue(cleanup, baseUri.getPort(),
                EnforcementFixtures.auth(OWNER, "sqs"), "lambda-dlq-" + suffix());
        EnforcementFixtures.setQueuePolicy(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "sqs"), deadLetter,
                EnforcementFixtures.snsDeliveryPolicy(topicArn));
        String subscriptionArn = subscribe(topicArn, function);
        query("sns", "SetSubscriptionAttributes", "SubscriptionArn", subscriptionArn,
                "AttributeName", "RedrivePolicy",
                "AttributeValue", "{\"deadLetterTargetArn\":\"" + queueArn(deadLetter) + "\"}").statusCode(200);

        publish(topicArn);

        assertNotInvoked(function);
        String body = EnforcementFixtures.receiveMessageBody(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "sqs"),
                deadLetter, 5);
        assertTrue(body.contains("\"Type\"") && body.contains("Notification") && body.contains("hello"), body);
    }

    private void assertNotInvoked(String function) {
        verify(lambdaService, never()).invoke(anyString(), eq(function), any(), any());
    }

    private String createTopic() {
        return EnforcementFixtures.createTopic(cleanup, baseUri.getPort(), EnforcementFixtures.auth(OWNER, "sns"),
                "lambda-delivery-" + suffix());
    }

    /** A function of the owner's account, deleted after the test. */
    private String createFunction() {
        String name = "sns-target-" + suffix();
        lambda().body("""
                {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler",
                 "Role":"arn:aws:iam::%s:role/lambda-role"}""".formatted(name, OWNER))
                .when().post("/2015-03-31/functions")
                .then().statusCode(201);
        cleanup.register(() -> lambda().delete("/2015-03-31/functions/{name}", name).then().statusCode(204));
        return "arn:aws:lambda:" + REGION + ":" + OWNER + ":function:" + name;
    }

    /** Grants {@code principal} the invocation, with {@code conditions} as the request's SourceArn or SourceAccount. */
    private void addPermission(String functionArn, String principal, String conditions) {
        lambda().body("{\"StatementId\":\"s-" + suffix() + "\",\"Action\":\"lambda:InvokeFunction\",\"Principal\":\""
                        + principal + "\"" + (conditions == null ? "" : "," + conditions) + "}")
                .post("/2015-03-31/functions/{name}/policy", functionArn)
                .then().statusCode(201).body(containsString("lambda:InvokeFunction"));
    }

    private String subscribe(String topicArn, String functionArn) {
        return query("sns", "Subscribe", "TopicArn", topicArn, "Protocol", "lambda", "Endpoint", functionArn,
                "ReturnSubscriptionArn", "true")
                .statusCode(200).extract().xmlPath().getString("SubscribeResponse.SubscribeResult.SubscriptionArn");
    }

    private void publish(String topicArn) {
        query("sns", "Publish", "TopicArn", topicArn, "Message", "hello").statusCode(200);
    }

    private static String queueArn(String queueUrl) {
        return "arn:aws:sqs:" + REGION + ":" + OWNER + ":" + queueUrl.substring(queueUrl.lastIndexOf('/') + 1);
    }

    private RequestSpecification lambda() {
        return given().port(baseUri.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(OWNER, REGION, "lambda"));
    }

    private ValidatableResponse query(String service, String action, String... params) {
        RequestSpecification request = given().port(baseUri.getPort())
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", EnforcementFixtures.auth(OWNER, service))
                .formParam("Action", action);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request.when().post("/").then();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
