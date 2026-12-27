package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.PublishVersionResponse;
import software.amazon.awssdk.services.lambda.model.Runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "Lambda never reuses version numbers, even after you delete and recreate a function." */
@QuarkusTest
class LambdaVersionNumberReuseIntegrationTest {

    private static final String ACCOUNT = "646464646401";
    private static final String OTHER_ACCOUNT = "646464646402";
    private static final String ROLE = "arn:aws:iam::000000000000:role/lambda-role";

    private static final String VERSION_AND_ALIAS = """
            Resources:
              Fn:
                Type: AWS::Lambda::Function
                Properties:
                  FunctionName: %s
                  Runtime: nodejs22.x
                  Handler: index.handler
                  Role: arn:aws:iam::000000000000:role/lambda-role
                  Code:
                    ZipFile: exports.handler = async () => 'ok';
              Published:
                Type: AWS::Lambda::Version
                Properties:
                  FunctionName: !Ref Fn
              Live:
                Type: AWS::Lambda::Alias
                Properties:
                  FunctionName: !Ref Fn
                  FunctionVersion: !GetAtt Published.Version
                  Name: live
            """;

    private static final String SAM_AUTO_PUBLISH_ALIAS = """
            Transform: AWS::Serverless-2016-10-31
            Resources:
              Fn:
                Type: AWS::Serverless::Function
                Properties:
                  FunctionName: %s
                  Runtime: nodejs22.x
                  Handler: index.handler
                  Role: arn:aws:iam::000000000000:role/lambda-role
                  AutoPublishAlias: live
                  InlineCode: exports.handler = async () => 'ok';
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("lambda-version-reuse");

    @Test
    void recreatedFunctionGoesOnInItsOwnAccountAndRegionOnly() {
        String name = "version-reuse-" + Long.toString(System.nanoTime(), 36);
        try (LambdaClient owner = client(ACCOUNT, Region.US_EAST_1);
             LambdaClient otherAccount = client(OTHER_ACCOUNT, Region.US_EAST_1);
             LambdaClient otherRegion = client(ACCOUNT, Region.EU_WEST_1)) {
            try {
                create(owner, name);
                assertEquals("1", publish(owner, name, "one").version());
                assertEquals("2", publish(owner, name, "two").version());
                create(otherAccount, name);
                assertEquals("1", publish(otherAccount, name, "one").version());

                owner.deleteFunction(request -> request.functionName(name));
                create(owner, name);
                create(otherRegion, name);

                PublishVersionResponse next = publish(owner, name, "three");
                assertEquals("3", next.version());
                assertTrue(next.functionArn().endsWith(":function:" + name + ":3"), next.functionArn());
                assertEquals("2", publish(otherAccount, name, "two").version());
                assertEquals("1", publish(otherRegion, name, "one").version());
            } finally {
                deleteIfPresent(owner, name);
                deleteIfPresent(otherAccount, name);
                deleteIfPresent(otherRegion, name);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {VERSION_AND_ALIAS, SAM_AUTO_PUBLISH_ALIAS})
    void redeployedStackPublishesTheNextVersion(String template) {
        String name = stack.name();
        LambdaClient lambda = stack.client(LambdaClient.builder());
        stack.create(template.formatted(name));
        assertEquals("1", liveVersion(lambda, name));

        CfnStackWaits.deleteStack(stack.client(CloudFormationClient.builder()), name);
        stack.create(template.formatted(name));

        assertEquals("2", liveVersion(lambda, name));
    }

    private static LambdaClient client(String account, Region region) {
        return AwsTestClients.create(LambdaClient.builder(), account, region);
    }

    private static void create(LambdaClient lambda, String name) {
        lambda.createFunction(request -> request.functionName(name).runtime(Runtime.NODEJS22_X).role(ROLE)
                .handler("index.handler").code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'ok';")))));
    }

    private static PublishVersionResponse publish(LambdaClient lambda, String name, String description) {
        return lambda.publishVersion(request -> request.functionName(name).description(description));
    }

    private static String liveVersion(LambdaClient lambda, String name) {
        return lambda.getAlias(request -> request.functionName(name).name("live")).functionVersion();
    }

    private static void deleteIfPresent(LambdaClient lambda, String name) {
        boolean present = lambda.listFunctions().functions().stream()
                .anyMatch(function -> name.equals(function.functionName()));
        if (present) {
            lambda.deleteFunction(request -> request.functionName(name));
        }
    }
}
