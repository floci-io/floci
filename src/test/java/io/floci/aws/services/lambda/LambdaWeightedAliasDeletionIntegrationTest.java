package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;
import software.amazon.awssdk.services.lambda.model.ResourceConflictException;
import software.amazon.awssdk.services.lambda.model.Runtime;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class LambdaWeightedAliasDeletionIntegrationTest {

    @Test
    void deletingAWeightedVersionRequiresRemovingItsAliasReference() {
        String name = "weighted-delete-" + UUID.randomUUID();
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), "000000000000", Region.US_EAST_1)) {
            lambda.createFunction(r -> r.functionName(name).runtime(Runtime.NODEJS20_X).handler("index.handler")
                    .role("arn:aws:iam::000000000000:role/lambda-role").code(c -> c.zipFile(code(1))));
            try {
                String primary = lambda.publishVersion(r -> r.functionName(name)).version();
                lambda.updateFunctionCode(r -> r.functionName(name).zipFile(code(2)));
                String weighted = lambda.publishVersion(r -> r.functionName(name)).version();
                lambda.createAlias(r -> r.functionName(name).name("live").functionVersion(primary)
                        .routingConfig(c -> c.additionalVersionWeights(Map.of(weighted, 0.1))));

                ResourceConflictException conflict = assertThrows(ResourceConflictException.class,
                        () -> lambda.deleteFunction(r -> r.functionName(name).qualifier(weighted)));
                assertEquals(409, conflict.statusCode());
                assertTrue(conflict.getMessage().contains("live"));
                assertEquals(weighted, lambda.getFunction(r -> r.functionName(name).qualifier(weighted))
                        .configuration().version());

                lambda.deleteAlias(r -> r.functionName(name).name("live"));
                lambda.deleteFunction(r -> r.functionName(name).qualifier(weighted));
                List<String> remaining = lambda.listVersionsByFunction(r -> r.functionName(name)).versions()
                        .stream().map(FunctionConfiguration::version).toList();
                assertFalse(remaining.contains(weighted));
                assertTrue(remaining.containsAll(List.of(primary, "$LATEST")));
            } finally {
                lambda.deleteFunction(r -> r.functionName(name));
            }
        }
    }

    private static SdkBytes code(int value) {
        return SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip("exports.handler = async () => " + value + ";"));
    }
}
