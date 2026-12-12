package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

final class LambdaFunctionUrlFixtures {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private LambdaFunctionUrlFixtures() {
    }

    /**
     * Stubs a mocked {@code lambdaService} so the function URL {@code urlId} targets a function with
     * {@code functionArn}, in that ARN's account and named as it names the function (without the version or alias a
     * qualified ARN ends with), whose synchronous invocations answer 200 with the event they were
     * given as the body, and returns the function for a test to adjust (its URL config, for one).
     */
    static LambdaFunction echoInvocationEvent(LambdaService lambdaService, String urlId, String functionArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
        String name = arn.resourceAfterType().split(":", 2)[0];
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName(name);
        function.setFunctionArn(functionArn);
        function.setAccountId(arn.accountId());
        when(lambdaService.getTargetByUrlId(urlId)).thenReturn(function);
        when(lambdaService.invokeArn(eq(functionArn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(call -> {
                    String event = new String(call.getArgument(1, byte[].class), StandardCharsets.UTF_8);
                    byte[] payload = MAPPER.writeValueAsBytes(MAPPER.createObjectNode()
                            .put("statusCode", 200).put("body", event));
                    return new InvokeResult(200, null, payload, null, name + "-request");
                });
        return function;
    }

    static String createFunction(LambdaClient client, String name, String account, Region region,
                                 URI endpoint, PartitionCleanup cleanup) throws IOException {
        byte[] archive = LambdaCodeFixtures.nodeJsZip(
                "exports.handler = async () => ({statusCode: 200, body: 'ok'});");
        String role = AwsArnUtils.Arn.global(AwsRegions.partitionFor(region.id()),
                "iam", account, "role/url-list").toString();
        String arn = client.createFunction(request -> request.functionName(name)
                .runtime("nodejs22.x").handler("index.handler").role(role)
                .code(code -> code.zipFile(SdkBytes.fromByteArray(archive)))).functionArn();
        cleanup.register(() -> {
            try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), account, region, endpoint)) {
                owner.deleteFunction(request -> request.functionName(name));
            }
        });
        client.publishVersion(request -> request.functionName(name));
        return arn;
    }
}
