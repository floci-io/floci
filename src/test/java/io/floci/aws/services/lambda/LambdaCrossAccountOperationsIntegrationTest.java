package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.LambdaCrossAccountOperations.Operation;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.s3.model.S3Checksum;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.EVENT_INVOKE;
import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.FUNCTION;
import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.answer;
import static io.floci.aws.services.lambda.LambdaCrossAccountOperations.state;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement, each operation the Lambda guide says a function's resource-based policy can grant another
 * account (https://docs.aws.amazon.com/lambda/latest/dg/access-control-resource-based.html), given that function's
 * ARN, acts on that function once both its policy and the caller's allow it, and never on the caller's function of
 * that name, which a caller allowed the other account's function alone need not be allowed.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaCrossAccountOperationsIntegrationTest {

    private static final String OWNER = "444455556666";
    private static final String CALLER = "777788889999";

    /** Starts no container: a provisioned configuration is kept, its allocation failed. */
    @InjectMock
    LambdaRuntimeLauncher launcher;

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void provisionedConcurrencyIsSupported() {
        when(launcher.supportsProvisionedConcurrency()).thenReturn(true);
        when(launcher.launchProvisioned(any())).thenThrow(new IllegalStateException("no container is started"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("io.floci.aws.services.lambda.LambdaCrossAccountOperations#operations")
    void aGrantedOperationActsOnTheOtherAccountsFunctionAlone(Operation operation) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String name = "shared-" + suffix;
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, name, 1);
        String own = LambdaCrossAccountOperations.createFunction(cleanup, CALLER, name, 2);
        String action = "lambda:" + operation.name();
        String user = userAllowed(suffix, action, theirs);
        String callersBefore = state(CALLER, own);
        String ownersBefore = state(OWNER, theirs);

        assertEquals(403, operation.call(user, theirs).statusCode(), "before the function's policy allows it");
        assertEquals(ownersBefore, state(OWNER, theirs));

        LambdaRestFixtures.addPermission(OWNER, theirs, operation.qualifier(),
                Map.of("Principal", CALLER, "Action", action));
        ownersBefore = state(OWNER, theirs);
        Response response = operation.call(user, theirs);

        assertEquals(2, response.statusCode() / 100, response.asString());
        if (operation.reads()) {
            assertEquals(answer(operation.call(OWNER, theirs)), answer(response));
            assertNotEquals(answer(operation.call(CALLER, own)), answer(response));
            assertEquals(ownersBefore, state(OWNER, theirs));
        } else {
            assertNotEquals(ownersBefore, state(OWNER, theirs));
        }
        assertEquals(callersBefore, state(CALLER, own));
    }

    /**
     * UpdateFunctionCode's {@code S3Bucket} "can be in a different Amazon Web Services account" from the function's:
     * it is the caller's, for a dry run too, and an upload to it redeploys the function.
     */
    @Test
    void anUpdateDeploysTheObjectOfTheCallersBucket() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        String user = userUpdatingCode(suffix, theirs);
        String bucket = "code-" + suffix;
        byte[] callers = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'caller';");
        byte[] owners = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'owner';");
        LambdaRestFixtures.putCode(cleanup, CALLER, bucket, "code.zip", callers);
        String before = state(OWNER, theirs);

        LambdaRestFixtures.updateCodeFromS3(user, theirs, bucket, "code.zip", true).then().statusCode(200);
        assertEquals(before, state(OWNER, theirs));

        LambdaRestFixtures.updateCodeFromS3(user, theirs, bucket, "code.zip", false).then().statusCode(200)
                .body("FunctionArn", equalTo(theirs)).body("CodeSha256", equalTo(S3Checksum.sha256Base64(callers)));
        LambdaRestFixtures.putCode(cleanup, OWNER, bucket, "code.zip", owners);
        assertEquals(S3Checksum.sha256Base64(callers), LambdaRestFixtures.codeSha256(OWNER, theirs));
        LambdaRestFixtures.updateCodeFromS3(user, theirs, bucket, "code.zip", false).then().statusCode(200)
                .body("CodeSha256", equalTo(S3Checksum.sha256Base64(callers)));

        byte[] next = LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'next';");
        LambdaRestFixtures.putCode(cleanup, CALLER, bucket, "code.zip", next);
        assertEquals(S3Checksum.sha256Base64(next), LambdaRestFixtures.codeSha256(OWNER, theirs));
    }

    @ParameterizedTest(name = "DryRun {0}")
    @ValueSource(booleans = {true, false})
    void anUpdateDoesNotReadTheBucketOfTheFunctionsAccount(boolean dryRun) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        String user = userUpdatingCode(suffix, theirs);
        String bucket = "code-" + suffix;
        LambdaRestFixtures.putCode(cleanup, OWNER, bucket, "code.zip",
                LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 'owner';"));
        String before = state(OWNER, theirs);

        LambdaRestFixtures.updateCodeFromS3(user, theirs, bucket, "code.zip", dryRun).then().statusCode(400)
                .body("message", startsWith("Unable to fetch code from s3://" + bucket + "/code.zip"));

        assertEquals(before, state(OWNER, theirs));
    }

    @Test
    void aGrantOnAVersionDeletesThatVersionAlone() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        LambdaRestFixtures.lambda(OWNER).body("{}").post(FUNCTION + "/versions", theirs).then().statusCode(201);
        String user = userAllowed(suffix, "lambda:DeleteFunction", theirs);
        LambdaRestFixtures.addPermission(OWNER, theirs, "2",
                Map.of("Principal", CALLER, "Action", "lambda:DeleteFunction"));

        LambdaRestFixtures.lambda(user).delete(FUNCTION, theirs).then().statusCode(403);
        LambdaRestFixtures.lambda(user).queryParam("Qualifier", "1").delete(FUNCTION, theirs + ":2")
                .then().statusCode(400);
        LambdaRestFixtures.lambda(user).delete(FUNCTION, theirs + ":2").then().statusCode(204);

        LambdaRestFixtures.lambda(OWNER).get(FUNCTION + "/versions", theirs).then().statusCode(200)
                .body("Versions.Version", contains("$LATEST", "1"));
    }

    /** The event-invoke configuration a version's ARN names is that version's, the function's own left as it was. */
    @Test
    void aGrantOnAVersionReachesThatVersionsEventInvokeConfigurationAlone() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        String version = theirs + ":1";
        String user = userAllowed(suffix, "lambda:*", theirs);
        for (String action : List.of("Put", "Update", "Get", "Delete")) {
            LambdaRestFixtures.addPermission(OWNER, theirs, "1",
                    Map.of("Principal", CALLER, "Action", "lambda:" + action + "FunctionEventInvokeConfig"));
        }
        String functions = LambdaRestFixtures.lambda(OWNER).get(EVENT_INVOKE, theirs).asString();

        LambdaRestFixtures.lambda(user).body("{\"MaximumRetryAttempts\":0}").put(EVENT_INVOKE, version)
                .then().statusCode(200).body("FunctionArn", equalTo(version));
        LambdaRestFixtures.lambda(user).body("{\"MaximumRetryAttempts\":2}").post(EVENT_INVOKE, version)
                .then().statusCode(200).body("FunctionArn", equalTo(version));
        LambdaRestFixtures.lambda(user).get(EVENT_INVOKE, version)
                .then().statusCode(200).body("MaximumRetryAttempts", equalTo(2));
        LambdaRestFixtures.lambda(user).queryParam("Qualifier", "live").get(EVENT_INVOKE, version)
                .then().statusCode(400);
        assertEquals(functions, LambdaRestFixtures.lambda(OWNER).get(EVENT_INVOKE, theirs).asString());
        LambdaRestFixtures.lambda(user).delete(EVENT_INVOKE, version).then().statusCode(204);
        LambdaRestFixtures.lambda(user).get(EVENT_INVOKE, version).then().statusCode(404);
        assertEquals(functions, LambdaRestFixtures.lambda(OWNER).get(EVENT_INVOKE, theirs).asString());
    }

    /** A provisioned configuration is the {@code Qualifier}'s: a name giving another version is refused. */
    @Test
    void aGrantOnAVersionDoesNotGiveTheProvisionedConcurrencyOfAnother() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        LambdaRestFixtures.lambda(OWNER).body("{}").post(FUNCTION + "/versions", theirs).then().statusCode(201);
        String user = userAllowed(suffix, "lambda:*", theirs);
        for (String action : List.of("Put", "Get", "Delete")) {
            LambdaRestFixtures.addPermission(OWNER, theirs, "2", Map.of("Principal", CALLER,
                    "Action", "lambda:" + action + "ProvisionedConcurrencyConfig"));
        }
        String before = state(OWNER, theirs);

        LambdaCrossAccountOperations.operations().stream()
                .filter(operation -> operation.name().endsWith("ProvisionedConcurrencyConfig"))
                .forEach(operation -> assertEquals(400, operation.call(user, theirs + ":2").statusCode(),
                        operation.name()));
        assertEquals(before, state(OWNER, theirs));
    }

    /** What an operation on the whole function does is not what a grant on one version of it allows. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("wholeFunctionOperations")
    void aGrantOnAVersionDoesNotReachTheWholeFunction(Operation operation) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        String user = userAllowed(suffix, "lambda:*", theirs);
        LambdaRestFixtures.addPermission(OWNER, theirs, "1",
                Map.of("Principal", CALLER, "Action", "lambda:" + operation.name()));
        String before = state(OWNER, theirs);

        assertEquals(403, operation.call(user, theirs).statusCode(), "the function itself");
        assertEquals(400, operation.call(user, theirs + ":1").statusCode(), "the version the grant is on");

        assertEquals(before, state(OWNER, theirs));
    }

    @Test
    void aGrantOnAVersionDoesNotListTheFunctionsAliases() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String theirs = LambdaCrossAccountOperations.createFunction(cleanup, OWNER, "shared-" + suffix, 1);
        String user = userAllowed(suffix, "lambda:ListAliases", theirs);
        LambdaRestFixtures.addPermission(OWNER, theirs, "1",
                Map.of("Principal", CALLER, "Action", "lambda:ListAliases"));

        LambdaRestFixtures.lambda(user).get(FUNCTION + "/aliases", theirs).then().statusCode(403);
        LambdaRestFixtures.lambda(user).get(FUNCTION + "/aliases", theirs + ":1").then().statusCode(400);
    }

    static List<Operation> wholeFunctionOperations() {
        List<String> names = List.of("CreateAlias", "DeleteAlias", "DeleteFunctionConcurrency", "GetAlias",
                "GetFunctionConcurrency", "ListFunctionEventInvokeConfigs", "ListProvisionedConcurrencyConfigs",
                "ListVersionsByFunction", "PublishVersion", "PutFunctionConcurrency", "UpdateAlias",
                "UpdateFunctionCode");
        return LambdaCrossAccountOperations.operations().stream()
                .filter(operation -> names.contains(operation.name())).toList();
    }

    /** A user of {@code CALLER} whom its policy and that function's allow to update its code. */
    private String userUpdatingCode(String suffix, String function) {
        LambdaRestFixtures.addPermission(OWNER, function, null,
                Map.of("Principal", CALLER, "Action", "lambda:UpdateFunctionCode"));
        return userAllowed(suffix, "lambda:UpdateFunctionCode", function);
    }

    /** Creates an IAM user of {@code CALLER} allowed {@code action} on that function, registering its removal. */
    private String userAllowed(String suffix, String action, String function) {
        String userName = "user-" + suffix;
        String authorization = EnforcementFixtures.auth(CALLER, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), authorization, userName)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, userName, "inline", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"%s","Resource":["%s","%s:*"]}]}""".formatted(action, function, function));
        return accessKeyId;
    }
}
