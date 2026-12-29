package io.floci.aws.testing;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateFunctionRequest;
import software.amazon.awssdk.services.lambda.model.Runtime;

import java.util.function.Consumer;

/** Creates Node.js ZIP functions through the Lambda SDK. The caller deletes them. */
public final class LambdaFunctionFixtures {

    /** A handler for tests that never look at what the function answers. */
    public static final String OK_HANDLER = "exports.handler = async () => 'ok';";

    private LambdaFunctionFixtures() {
    }

    /** Creates {@code name} with {@link #OK_HANDLER} and returns its ARN. */
    public static String createNodeJsFunction(LambdaClient client, String name, String role) {
        return createNodeJsFunction(client, name, role, OK_HANDLER);
    }

    /** Creates {@code name} from {@code handlerSource}, the content of its index.js, and returns its ARN. */
    public static String createNodeJsFunction(LambdaClient client, String name, String role, String handlerSource) {
        return createNodeJsFunction(client, name, role, handlerSource, request -> { });
    }

    /** As above; {@code settings} runs last, so it adds to the request and can replace a default like the runtime. */
    public static String createNodeJsFunction(LambdaClient client, String name, String role, String handlerSource,
                                              Consumer<CreateFunctionRequest.Builder> settings) {
        SdkBytes zip = SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(handlerSource));
        return client.createFunction(request -> {
            request.functionName(name).runtime(Runtime.NODEJS22_X).handler("index.handler").role(role)
                    .code(code -> code.zipFile(zip));
            settings.accept(request);
        }).functionArn();
    }
}
