package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.publishLayerVersion;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A function's layers are each checked as {@code lambda:GetLayerVersion} on the layer version: "Make sure that you have
 * permission to call the GetLayerVersion API on the layer version" (Lambda Developer Guide, adding layers), and the
 * Service Reference lists that action among those CreateFunction and UpdateFunctionConfiguration are authorized by. A
 * caller allowed both operations but {@code lambda:GetLayerVersion} on one layer version only adds that one, is
 * refused the other, and needs nothing more for a function with no layers.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaFunctionLayersIamIntegrationTest {

    private static final String ACCOUNT = "741681410004";
    private static final Region REGION = Region.US_EAST_1;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void eachLayerOfAFunctionIsCheckedAsGetLayerVersionOnItsVersion() throws Exception {
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            String allowed = publishLayerVersion(owner, "allowed-" + suffix(), ACCOUNT, REGION, endpoint, cleanup)
                    .layerVersionArn();
            String refused = publishLayerVersion(owner, "other-" + suffix(), ACCOUNT, REGION, endpoint, cleanup)
                    .layerVersionArn();
            String user = "layers-" + suffix();
            String authorization = auth(ACCOUNT, REGION.id(), "iam");
            UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization,
                    user);
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "functions", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":["lambda:CreateFunction","lambda:UpdateFunctionConfiguration",
                        "iam:PassRole"],"Resource":"*"},
                      {"Effect":"Allow","Action":"lambda:GetLayerVersion","Resource":"%s"}]}""".formatted(allowed));
            try (LambdaClient caller = AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(),
                    credentials.secretAccessKey(), REGION, endpoint)) {
                denied(() -> create(owner, caller, "refused-" + suffix(), refused));
                String name = create(owner, caller, "layered-" + suffix(), allowed);
                String plain = create(owner, caller, "plain-" + suffix(), null);

                denied(() -> caller.updateFunctionConfiguration(r -> r.functionName(name)
                        .layers(refused)));
                assertEquals(allowed, caller.updateFunctionConfiguration(r -> r.functionName(plain).layers(allowed))
                        .layers().getFirst().arn());
                // An update leaving the layers out is not checked as GetLayerVersion.
                assertEquals(256, caller.updateFunctionConfiguration(r -> r.functionName(name).memorySize(256))
                        .memorySize());
            }
        }
    }

    /**
     * Checked as each layer's {@code lambda:GetLayerVersion} too, a create is still checked as its own action with the
     * tags it carries ({@code aws:RequestTag}), and its tags as {@code lambda:TagResource} on the function it creates.
     */
    @Test
    void aLayeredCreateIsCheckedWithItsTagsOnTheFunctionItCreates() throws Exception {
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            String layer = publishLayerVersion(owner, "tagged-" + suffix(), ACCOUNT, REGION, endpoint, cleanup)
                    .layerVersionArn();
            String name = "tagged-" + suffix();
            String function = "arn:aws:lambda:" + REGION.id() + ":" + ACCOUNT + ":function:" + name;
            String user = "tagged-" + suffix();
            String authorization = auth(ACCOUNT, REGION.id(), "iam");
            UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization,
                    user);
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "tagged", """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"lambda:CreateFunction","Resource":"*",
                        "Condition":{"StringEquals":{"aws:RequestTag/team":"dev"}}},
                      {"Effect":"Allow","Action":"lambda:TagResource","Resource":"%s"},
                      {"Effect":"Allow","Action":["lambda:GetLayerVersion","iam:PassRole"],"Resource":"*"}]}"""
                    .formatted(function));
            try (LambdaClient caller = AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(),
                    credentials.secretAccessKey(), REGION, endpoint)) {
                LambdaException wrongTag = assertThrows(LambdaException.class,
                        () -> create(owner, caller, name, layer, "prod"));
                assertEquals(403, wrongTag.statusCode());
                assertTrue(wrongTag.awsErrorDetails().errorMessage().contains("lambda:CreateFunction"),
                        wrongTag.awsErrorDetails().errorMessage());
                assertEquals(name, create(owner, caller, name, layer, "dev"));
            }
        }
    }

    private String create(LambdaClient owner, LambdaClient caller, String name, String layer) {
        return create(owner, caller, name, layer, null);
    }

    private String create(LambdaClient owner, LambdaClient caller, String name, String layer, String team) {
        String role = AwsArnUtils.Arn.global("aws", "iam", ACCOUNT, "role/layers").toString();
        caller.createFunction(r -> {
            r.functionName(name).runtime("nodejs22.x").handler("index.handler").role(role)
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                            "exports.handler = async () => 'ok';"))));
            if (layer != null) {
                r.layers(layer);
            }
            if (team != null) {
                r.tags(Map.of("team", team));
            }
        });
        cleanup.register(() -> owner.deleteFunction(r -> r.functionName(name)));
        return name;
    }

    private static void denied(Runnable call) {
        LambdaException e = assertThrows(LambdaException.class, call::run);
        assertEquals(403, e.statusCode());
        String message = e.awsErrorDetails().errorMessage();
        assertTrue(message.contains("is not authorized to perform: lambda:GetLayerVersion"), message);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
