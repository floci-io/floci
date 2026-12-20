package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;

import java.net.URI;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * With IAM enforcement on, Lambda maps a queue to a function only when the function's execution role may read it:
 * {@code sqs:ReceiveMessage}, {@code sqs:DeleteMessage} and {@code sqs:GetQueueAttributes} on the queue. A role
 * without one of them is refused with an {@code InvalidParameterValueException} naming the first it lacks, in that
 * order, whether the mapping is enabled or not, as AWS answers in us-east-1. A mapping to a published version or an
 * alias is checked against the role that version was published with, not the one {@code $LATEST} has since.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaSqsEventSourceMappingRoleIntegrationTest {

    private static final String ACCOUNT = "585858585858";
    private static final Region REGION = Region.US_EAST_1;
    private static final String LAMBDA_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({
            "'', ReceiveMessage",
            "ReceiveMessage, DeleteMessage",
            "ReceiveMessage DeleteMessage, GetQueueAttributes",
            "ReceiveMessage GetQueueAttributes, DeleteMessage",
            "DeleteMessage GetQueueAttributes, ReceiveMessage"})
    void aRoleMissingAQueuePermissionIsRefusedTheMapping(String allowed, String missing) {
        String queueArn = queue();
        try (LambdaClient lambda = owner()) {
            String function = function(lambda, allowed);

            InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                    () -> lambda.createEventSourceMapping(r -> r.functionName(function).eventSourceArn(queueArn)
                            .enabled(false)));

            assertEquals(400, refused.statusCode());
            assertEquals("The function execution role does not have permissions to call " + missing + " on SQS",
                    refused.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void anEnabledMappingIsCheckedToo() {
        String queueArn = queue();
        try (LambdaClient lambda = owner()) {
            String function = function(lambda, "");

            InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                    () -> lambda.createEventSourceMapping(r -> r.functionName(function).eventSourceArn(queueArn)));

            assertEquals("The function execution role does not have permissions to call ReceiveMessage on SQS",
                    refused.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void aRoleAllowedTheThreeQueuePermissionsIsMapped() {
        String queueArn = queue();
        try (LambdaClient lambda = owner()) {
            String function = function(lambda, "ReceiveMessage DeleteMessage GetQueueAttributes");

            assertNotNull(map(lambda, function, queueArn));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aQualifiedMappingIsCheckedAgainstItsVersionsRoleNotTheCurrentOne(boolean throughAlias) {
        String queueArn = queue();
        try (LambdaClient lambda = owner()) {
            String function = function(lambda, "ReceiveMessage DeleteMessage GetQueueAttributes");
            String qualified = publish(lambda, function, throughAlias);
            lambda.updateFunctionConfiguration(r -> r.functionName(function).role(role("")));

            assertNotNull(map(lambda, qualified, queueArn));
            InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                    () -> map(lambda, function, queueArn));
            assertEquals("The function execution role does not have permissions to call ReceiveMessage on SQS",
                    refused.awsErrorDetails().errorMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aQualifiedMappingIsRefusedWhenItsVersionsRoleMayNotReadTheQueue(boolean throughAlias) {
        String queueArn = queue();
        try (LambdaClient lambda = owner()) {
            String function = function(lambda, "");
            String qualified = publish(lambda, function, throughAlias);
            lambda.updateFunctionConfiguration(r -> r.functionName(function)
                    .role(role("ReceiveMessage DeleteMessage GetQueueAttributes")));

            InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                    () -> map(lambda, qualified, queueArn));
            assertEquals("The function execution role does not have permissions to call ReceiveMessage on SQS",
                    refused.awsErrorDetails().errorMessage());
            assertNotNull(map(lambda, function, queueArn));
        }
    }

    /** A disabled mapping of the queue to {@code function}, deleted after the test; its UUID. */
    private String map(LambdaClient lambda, String function, String queueArn) {
        String uuid = lambda.createEventSourceMapping(r -> r.functionName(function).eventSourceArn(queueArn)
                .enabled(false)).uuid();
        cleanup.register(() -> {
            try (LambdaClient client = owner()) {
                client.deleteEventSourceMapping(r -> r.uuid(uuid));
            }
        });
        return uuid;
    }

    /** Publishes {@code function} as it is, and names the version, or an alias of it. */
    private String publish(LambdaClient lambda, String function, boolean throughAlias) {
        String version = lambda.publishVersion(r -> r.functionName(function)).version();
        if (!throughAlias) {
            return function + ":" + version;
        }
        lambda.createAlias(r -> r.functionName(function).name("live").functionVersion(version));
        return function + ":live";
    }

    private String queue() {
        String name = "esm-role-" + UUID.randomUUID().toString().substring(0, 8);
        EnforcementFixtures.createQueue(cleanup, endpoint.getPort(), auth(ACCOUNT, "sqs"), name);
        return "arn:aws:sqs:" + REGION.id() + ":" + ACCOUNT + ":" + name;
    }

    /** A function whose execution role is allowed the SQS actions {@code allowed} names, on every queue. */
    private String function(LambdaClient lambda, String allowed) {
        String role = role(allowed);
        String name = "esm-role-" + UUID.randomUUID().toString().substring(0, 8);
        lambda.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler").role(role)
                .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                        "exports.handler = async () => 'ok';")))));
        cleanup.register(() -> {
            try (LambdaClient client = owner()) {
                client.deleteFunction(r -> r.functionName(name));
            }
        });
        return name;
    }

    /** An execution role allowed the SQS actions {@code allowed} names, on every queue; its ARN. */
    private String role(String allowed) {
        String actions = allowed.isBlank() ? "\"logs:CreateLogGroup\""
                : Arrays.stream(allowed.split(" ")).map(action -> "\"sqs:" + action + "\"")
                        .collect(Collectors.joining(","));
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "esm-role-" + UUID.randomUUID().toString().substring(0, 8), LAMBDA_TRUST,
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[" + actions
                        + "],\"Resource\":\"*\"}]}");
    }

    private LambdaClient owner() {
        return AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint);
    }
}
