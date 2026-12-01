package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.RecursiveLoop;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class LambdaRecursionConfigIntegrationTest {

    private static final String ACCOUNT = "000000009480";
    private static final String OTHER_ACCOUNT = "000000009481";

    private final List<String> functions = new ArrayList<>();
    private LambdaClient client;

    @BeforeEach
    void openClient() {
        client = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void cleanUp() {
        try {
            for (String name : functions) {
                client.deleteFunction(request -> request.functionName(name));
            }
        } finally {
            client.close();
        }
    }

    @Test
    void recursiveLoopIsTerminateUntilOneIsPut() {
        String name = createFunction(client);

        assertEquals(RecursiveLoop.TERMINATE,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void putStoresTheSettingAndGetReadsItBack() {
        String name = createFunction(client);

        assertEquals(RecursiveLoop.ALLOW, client.putFunctionRecursionConfig(
                request -> request.functionName(name).recursiveLoop(RecursiveLoop.ALLOW)).recursiveLoop());
        assertEquals(RecursiveLoop.ALLOW,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());

        assertEquals(RecursiveLoop.TERMINATE, client.putFunctionRecursionConfig(
                request -> request.functionName(name).recursiveLoop(RecursiveLoop.TERMINATE)).recursiveLoop());
        assertEquals(RecursiveLoop.TERMINATE,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void theFunctionIsNamedByItsArnToo() {
        String name = createFunction(client);
        String arn = client.getFunctionConfiguration(request -> request.functionName(name)).functionArn();

        client.putFunctionRecursionConfig(request -> request.functionName(arn).recursiveLoop(RecursiveLoop.ALLOW));

        assertEquals(RecursiveLoop.ALLOW,
                client.getFunctionRecursionConfig(request -> request.functionName(arn)).recursiveLoop());
        assertEquals(RecursiveLoop.ALLOW,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void theSettingSurvivesAConfigurationUpdate() {
        String name = createFunction(client);
        client.putFunctionRecursionConfig(request -> request.functionName(name).recursiveLoop(RecursiveLoop.ALLOW));

        client.updateFunctionConfiguration(request -> request.functionName(name).description("updated"));

        assertEquals(RecursiveLoop.ALLOW,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void anotherAccountsFunctionOfTheSameNameKeepsItsOwnSetting() {
        String name = createFunction(client);
        try (LambdaClient other = AwsTestClients.create(LambdaClient.builder(), OTHER_ACCOUNT, Region.US_EAST_1)) {
            createFunction(other, OTHER_ACCOUNT, name);
            try {
                client.putFunctionRecursionConfig(
                        request -> request.functionName(name).recursiveLoop(RecursiveLoop.ALLOW));

                assertEquals(RecursiveLoop.TERMINATE,
                        other.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
            } finally {
                other.deleteFunction(request -> request.functionName(name));
            }
        }
    }

    @Test
    void anotherAccountsArnDoesNotNameTheCallersFunctionOfThatName() {
        String name = createFunction(client);
        String foreignArn = "arn:aws:lambda:us-east-1:" + OTHER_ACCOUNT + ":function:" + name;

        assertThrows(ResourceNotFoundException.class, () -> client.putFunctionRecursionConfig(
                request -> request.functionName(foreignArn).recursiveLoop(RecursiveLoop.ALLOW)));
        assertThrows(ResourceNotFoundException.class,
                () -> client.getFunctionRecursionConfig(request -> request.functionName(foreignArn)));
        assertThrows(ResourceNotFoundException.class, () -> client.getFunctionRecursionConfig(
                request -> request.functionName(OTHER_ACCOUNT + ":function:" + name)));

        assertEquals(RecursiveLoop.TERMINATE,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void anUnknownFunctionIsNotFound() {
        assertThrows(ResourceNotFoundException.class,
                () -> client.getFunctionRecursionConfig(request -> request.functionName("no-such-function")));
        assertThrows(ResourceNotFoundException.class, () -> client.putFunctionRecursionConfig(
                request -> request.functionName("no-such-function").recursiveLoop(RecursiveLoop.ALLOW)));
    }

    @Test
    void aValueOutsideTheEnumIsRefusedAndLeavesTheSettingAlone() {
        String name = createFunction(client);

        LambdaException error = assertThrows(LambdaException.class, () -> client.putFunctionRecursionConfig(
                request -> request.functionName(name).recursiveLoop("Sometimes")));
        assertEquals(400, error.statusCode());

        assertEquals(RecursiveLoop.TERMINATE,
                client.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoop());
    }

    @Test
    void aMissingRecursiveLoopIsRefused() {
        String name = createFunction(client);

        given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/lambda/aws4_request")
                .contentType("application/json").body("{}")
                .when().put("/2024-08-31/functions/" + name + "/recursion-config")
                .then().statusCode(400)
                .body(containsString("recursiveLoop"));
    }

    @Test
    void theResponseCarriesOnlyRecursiveLoop() {
        String name = createFunction(client);

        given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20260101/us-east-1/lambda/aws4_request")
                .contentType("application/json").body("{\"RecursiveLoop\":\"Allow\"}")
                .when().put("/2024-08-31/functions/" + name + "/recursion-config")
                .then().statusCode(200)
                .body("RecursiveLoop", equalTo("Allow"))
                .body("size()", equalTo(1));
    }

    private String createFunction(LambdaClient owner) {
        String name = "recursion-config-" + UUID.randomUUID();
        createFunction(owner, ACCOUNT, name);
        functions.add(name);
        return name;
    }

    private static void createFunction(LambdaClient owner, String account, String name) {
        owner.createFunction(request -> request.functionName(name).runtime("nodejs20.x")
                .role("arn:aws:iam::" + account + ":role/lambda-role").handler("index.handler")
                .code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => ({});")))));
    }
}
