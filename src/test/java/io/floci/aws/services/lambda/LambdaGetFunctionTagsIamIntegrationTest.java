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
import software.amazon.awssdk.services.lambda.model.GetFunctionResponse;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * GetFunction carries the function's tags only to a caller allowed {@code lambda:ListTags} on it, as the API reference
 * says of its Tags: "Lambda returns tag data only if you have explicit allow permissions for lambda:ListTags". A
 * caller allowed GetFunction alone, or denied ListTags, reads the function without them.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaGetFunctionTagsIamIntegrationTest {

    private static final String ACCOUNT = "741681410004";
    private static final Region REGION = Region.US_EAST_1;

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aFunctionsTagsAreReturnedOnlyToACallerAllowedListTags() {
        String name = "tagged-" + UUID.randomUUID().toString().substring(0, 8);
        String function = "arn:aws:lambda:" + REGION.id() + ":" + ACCOUNT + ":function:" + name;
        try (LambdaClient owner = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint)) {
            owner.createFunction(r -> r.functionName(name).runtime("nodejs22.x").handler("index.handler")
                    .role(AwsArnUtils.Arn.global("aws", "iam", ACCOUNT, "role/tags").toString())
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                            "exports.handler = async () => 'ok';"))))
                    .tags(Map.of("team", "blue")));
            cleanup.register(() -> owner.deleteFunction(r -> r.functionName(name)));
            assertEquals(Map.of("team", "blue"), owner.getFunction(r -> r.functionName(name)).tags());
        }
        String readFunction = """
                {"Effect":"Allow","Action":"lambda:GetFunction","Resource":"*"}""";
        try (LambdaClient reading = caller(readFunction);
             LambdaClient listing = caller(readFunction + """
                     ,{"Effect":"Allow","Action":"lambda:ListTags","Resource":"%s"}""".formatted(function));
             LambdaClient denied = caller(readFunction + """
                     ,{"Effect":"Allow","Action":"lambda:ListTags","Resource":"*"},
                     {"Effect":"Deny","Action":"lambda:ListTags","Resource":"%s"}""".formatted(function))) {
            GetFunctionResponse withoutListTags = reading.getFunction(r -> r.functionName(name));
            assertEquals(name, withoutListTags.configuration().functionName());
            assertFalse(withoutListTags.hasTags(), withoutListTags.tags().toString());
            assertEquals(Map.of("team", "blue"), listing.getFunction(r -> r.functionName(name)).tags());
            assertFalse(denied.getFunction(r -> r.functionName(name)).hasTags());
        }
    }

    private LambdaClient caller(String statements) {
        String user = "tags-" + UUID.randomUUID().toString().substring(0, 8);
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, user);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "read",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return AwsTestClients.create(LambdaClient.builder(), credentials.accessKeyId(), credentials.secretAccessKey(),
                REGION, endpoint);
    }
}
