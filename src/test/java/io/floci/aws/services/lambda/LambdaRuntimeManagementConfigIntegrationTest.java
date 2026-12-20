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
import software.amazon.awssdk.services.lambda.model.GetRuntimeManagementConfigResponse;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.PutRuntimeManagementConfigResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.model.UpdateRuntimeOn;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class LambdaRuntimeManagementConfigIntegrationTest {

    private static final String ACCOUNT = "000000009490";
    private static final String OTHER_ACCOUNT = "000000009491";
    private static final String RUNTIME_VERSION_ARN =
            "arn:aws:lambda:us-east-1::runtime:0b2e8c1a7f3d4e5b6a7c8d9e0f1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c";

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
    void updateRuntimeOnIsAutoUntilOneIsPut() {
        String name = createFunction(client);

        GetRuntimeManagementConfigResponse config =
                client.getRuntimeManagementConfig(request -> request.functionName(name));

        assertEquals(UpdateRuntimeOn.AUTO, config.updateRuntimeOn());
        assertNull(config.runtimeVersionArn());
        assertEquals(functionArn(name), config.functionArn());
    }

    @Test
    void manualPinsTheRuntimeVersionAndGetReadsItBack() {
        String name = createFunction(client);

        PutRuntimeManagementConfigResponse put = client.putRuntimeManagementConfig(request -> request
                .functionName(name).updateRuntimeOn(UpdateRuntimeOn.MANUAL).runtimeVersionArn(RUNTIME_VERSION_ARN));
        assertEquals(UpdateRuntimeOn.MANUAL, put.updateRuntimeOn());
        assertEquals(RUNTIME_VERSION_ARN, put.runtimeVersionArn());
        assertEquals(functionArn(name), put.functionArn());

        GetRuntimeManagementConfigResponse config =
                client.getRuntimeManagementConfig(request -> request.functionName(name));
        assertEquals(UpdateRuntimeOn.MANUAL, config.updateRuntimeOn());
        assertEquals(RUNTIME_VERSION_ARN, config.runtimeVersionArn());
    }

    @Test
    void leavingManualClearsTheRuntimeVersion() {
        String name = createFunction(client);
        client.putRuntimeManagementConfig(request -> request
                .functionName(name).updateRuntimeOn(UpdateRuntimeOn.MANUAL).runtimeVersionArn(RUNTIME_VERSION_ARN));

        PutRuntimeManagementConfigResponse put = client.putRuntimeManagementConfig(request -> request
                .functionName(name).updateRuntimeOn(UpdateRuntimeOn.FUNCTION_UPDATE));
        assertEquals(UpdateRuntimeOn.FUNCTION_UPDATE, put.updateRuntimeOn());
        assertNull(put.runtimeVersionArn());

        GetRuntimeManagementConfigResponse config =
                client.getRuntimeManagementConfig(request -> request.functionName(name));
        assertEquals(UpdateRuntimeOn.FUNCTION_UPDATE, config.updateRuntimeOn());
        assertNull(config.runtimeVersionArn());
    }

    @Test
    void theSettingSurvivesAConfigurationUpdate() {
        String name = createFunction(client);
        client.putRuntimeManagementConfig(request -> request
                .functionName(name).updateRuntimeOn(UpdateRuntimeOn.MANUAL).runtimeVersionArn(RUNTIME_VERSION_ARN));

        client.updateFunctionConfiguration(request -> request.functionName(name).description("updated"));

        assertEquals(RUNTIME_VERSION_ARN,
                client.getRuntimeManagementConfig(request -> request.functionName(name)).runtimeVersionArn());
    }

    @Test
    void aPublishedVersionKeepsItsOwnSetting() {
        String name = createFunction(client);
        String version = client.publishVersion(request -> request.functionName(name)).version();

        client.putRuntimeManagementConfig(request -> request.functionName(name).qualifier(version)
                .updateRuntimeOn(UpdateRuntimeOn.MANUAL).runtimeVersionArn(RUNTIME_VERSION_ARN));

        GetRuntimeManagementConfigResponse published = client.getRuntimeManagementConfig(
                request -> request.functionName(name).qualifier(version));
        assertEquals(UpdateRuntimeOn.MANUAL, published.updateRuntimeOn());
        assertEquals(RUNTIME_VERSION_ARN, published.runtimeVersionArn());
        assertEquals(functionArn(name) + ":" + version, published.functionArn());
        assertEquals(UpdateRuntimeOn.AUTO, client.getRuntimeManagementConfig(
                request -> request.functionName(name).qualifier("$LATEST")).updateRuntimeOn());
    }

    @Test
    void publishingAVersionSnapshotsTheSettingOfLatest() {
        String name = createFunction(client);
        client.putRuntimeManagementConfig(request -> request
                .functionName(name).updateRuntimeOn(UpdateRuntimeOn.MANUAL).runtimeVersionArn(RUNTIME_VERSION_ARN));
        String version = client.publishVersion(request -> request.functionName(name)).version();

        client.putRuntimeManagementConfig(request -> request.functionName(name).updateRuntimeOn(UpdateRuntimeOn.AUTO));

        GetRuntimeManagementConfigResponse published = client.getRuntimeManagementConfig(
                request -> request.functionName(name).qualifier(version));
        assertEquals(UpdateRuntimeOn.MANUAL, published.updateRuntimeOn());
        assertEquals(RUNTIME_VERSION_ARN, published.runtimeVersionArn());
    }

    @Test
    void manualWithoutARuntimeVersionIsRefused() {
        String name = createFunction(client);

        InvalidParameterValueException error = assertThrows(InvalidParameterValueException.class,
                () -> client.putRuntimeManagementConfig(
                        request -> request.functionName(name).updateRuntimeOn(UpdateRuntimeOn.MANUAL)));
        assertEquals("Missing runtime version ARN. A runtime version ARN is required when "
                + "UpdateRuntimeVersionOn=Manual. Provide a valid runtime version ARN and retry the request.",
                error.awsErrorDetails().errorMessage());

        assertEquals(UpdateRuntimeOn.AUTO,
                client.getRuntimeManagementConfig(request -> request.functionName(name)).updateRuntimeOn());
    }

    @Test
    void aValueOutsideTheEnumIsRefused() {
        String name = createFunction(client);

        LambdaException error = assertThrows(LambdaException.class, () -> client.putRuntimeManagementConfig(
                request -> request.functionName(name).updateRuntimeOn("Sometimes")));
        assertEquals(400, error.statusCode());
        assertEquals("1 validation error detected: Value 'Sometimes' at 'updateRuntimeOn' failed to satisfy "
                + "constraint: Member must satisfy enum value set: [FunctionUpdate, Manual, Auto]",
                error.awsErrorDetails().errorMessage());
    }

    @Test
    void aRuntimeVersionThatIsNotALambdaRuntimeArnIsRefusedQuotingTheModelPattern() {
        String name = createFunction(client);
        String functionArn = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:" + name;

        LambdaException error = assertThrows(LambdaException.class, () -> client.putRuntimeManagementConfig(
                request -> request.functionName(name).updateRuntimeOn(UpdateRuntimeOn.MANUAL)
                        .runtimeVersionArn(functionArn)));
        assertEquals(400, error.statusCode());
        assertEquals("1 validation error detected: Value '" + functionArn + "' at 'runtimeVersionArn' failed to "
                + "satisfy constraint: Member must satisfy regular expression pattern: "
                + "((arn:(aws[a-zA-Z-]*):lambda:(eusc-)?[a-z]{2}((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1}::runtime:.+)"
                + "|(arn:(aws[a-zA-Z-]*):lambda:(eusc-)?[a-z]{2}((-gov)|(-iso([a-z]?)))?-[a-z]+-\\d{1}:\\d{12}"
                + ":runtime/[A-Za-z0-9_.-]{1,128}/version/[A-Za-z0-9_.-]{1,128}))",
                error.awsErrorDetails().errorMessage());
    }

    @Test
    void aRuntimeArnWithASlashOrAMalformedRegionIsRefused() {
        String name = createFunction(client);

        for (String arn : List.of("arn:aws:lambda:us-east-1::runtime/0b2e8c1a7f3d4e5b",
                "arn:aws:lambda:x::runtime:0b2e8c1a7f3d4e5b6a7c8d9e0f1a2b3c")) {
            LambdaException error = assertThrows(LambdaException.class, () -> client.putRuntimeManagementConfig(
                    request -> request.functionName(name).updateRuntimeOn(UpdateRuntimeOn.MANUAL)
                            .runtimeVersionArn(arn)));
            assertEquals(400, error.statusCode());
        }
        assertEquals(UpdateRuntimeOn.AUTO,
                client.getRuntimeManagementConfig(request -> request.functionName(name)).updateRuntimeOn());
    }

    @Test
    void theModelsCurrentRuntimeArnShapesAreAccepted() {
        String name = createFunction(client);

        for (String arn : List.of(
                "arn:aws:lambda:us-east-1:" + ACCOUNT + ":runtime/my-runtime/version/1.0",
                "arn:aws:lambda:eusc-de-east-1::runtime:0b2e8c1a7f3d4e5b6a7c8d9e0f1a2b3c",
                "arn:aws-iso-f:lambda:us-isof-south-1::runtime:0b2e8c1a7f3d4e5b6a7c8d9e0f1a2b3c")) {
            assertEquals(arn, client.putRuntimeManagementConfig(request -> request.functionName(name)
                    .updateRuntimeOn(UpdateRuntimeOn.MANUAL).runtimeVersionArn(arn)).runtimeVersionArn());
        }
    }

    @Test
    void anUnknownFunctionOrVersionIsNotFound() {
        String name = createFunction(client);

        assertThrows(ResourceNotFoundException.class,
                () -> client.getRuntimeManagementConfig(request -> request.functionName("no-such-function")));
        assertThrows(ResourceNotFoundException.class, () -> client.putRuntimeManagementConfig(
                request -> request.functionName("no-such-function").updateRuntimeOn(UpdateRuntimeOn.AUTO)));
        assertThrows(ResourceNotFoundException.class, () -> client.getRuntimeManagementConfig(
                request -> request.functionName(name).qualifier("42")));
    }

    @Test
    void anotherAccountsArnDoesNotNameTheCallersFunctionOfThatName() {
        String name = createFunction(client);
        String foreignArn = "arn:aws:lambda:us-east-1:" + OTHER_ACCOUNT + ":function:" + name;

        assertThrows(ResourceNotFoundException.class, () -> client.putRuntimeManagementConfig(
                request -> request.functionName(foreignArn).updateRuntimeOn(UpdateRuntimeOn.FUNCTION_UPDATE)));
        assertThrows(ResourceNotFoundException.class,
                () -> client.getRuntimeManagementConfig(request -> request.functionName(foreignArn)));

        assertEquals(UpdateRuntimeOn.AUTO,
                client.getRuntimeManagementConfig(request -> request.functionName(name)).updateRuntimeOn());
    }

    private String functionArn(String name) {
        return client.getFunctionConfiguration(request -> request.functionName(name)).functionArn();
    }

    private String createFunction(LambdaClient owner) {
        String name = "runtime-management-" + UUID.randomUUID();
        owner.createFunction(request -> request.functionName(name).runtime("nodejs20.x")
                .role("arn:aws:iam::" + ACCOUNT + ":role/lambda-role").handler("index.handler")
                .code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => ({});")))));
        functions.add(name);
        return name;
    }
}
