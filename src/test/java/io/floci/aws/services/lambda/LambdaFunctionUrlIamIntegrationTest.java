package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;

/**
 * A function URL checks its caller as the Lambda developer guide says, with IAM enforcement on: under AWS_IAM the
 * signing caller needs {@code lambda:InvokeFunctionUrl} and {@code lambda:InvokeFunction} on the function, from its own
 * policies or the function's within one account and from both across accounts; under NONE no caller is authenticated
 * and the function's policy has to grant both to everyone. The caller is the one credential the signature names, scoped
 * to Lambda, and another account's root needs the function's policy as any caller of that account does. Configuring a
 * URL carries the auth type the request sets as {@code lambda:FunctionUrlAuthType}. Lambda runs no function here: the
 * invocation is stubbed.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaFunctionUrlIamIntegrationTest {

    private static final String ACCOUNT = "741681410031";
    private static final String OTHER_ACCOUNT = "741681410032";
    private static final String REGION = "us-east-1";
    private static final String FORBIDDEN = "Forbidden. For troubleshooting Function URL authorization issues, see: "
            + "https://docs.aws.amazon.com/lambda/latest/dg/urls-auth.html";

    @TestHTTPResource("/")
    URI endpoint;

    @InjectSpy
    LambdaService lambdaService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final Deque<Runnable> deletions = new ArrayDeque<>();
    private final Map<String, String> users = new LinkedHashMap<>();

    @BeforeEach
    void stubInvocation() {
        byte[] answer = "{\"statusCode\":200,\"body\":\"invoked\"}".getBytes(StandardCharsets.UTF_8);
        doReturn(new InvokeResult(200, null, answer, null, "url-request"))
                .when(lambdaService).invokeArn(any(), any(), eq(InvocationType.RequestResponse));
    }

    @AfterEach
    void deleteFunctions() {
        while (!deletions.isEmpty()) {
            deletions.pop().run();
        }
    }

    @Test
    void anIamUrlRefusesAnUnsignedRequestAsLambdaDoes() {
        String name = function(ACCOUNT);
        String url = url(ACCOUNT, name, null, "AWS_IAM");

        given().port(endpoint.getPort()).get("/lambda-url/{url}/hello", url).then()
                .statusCode(403)
                .header("x-amzn-ErrorType", "AccessDeniedException")
                .body("Message", equalTo(FORBIDDEN));
    }

    @Test
    void anIamUrlNeedsBothActionsOfItsCaller() {
        String name = function(ACCOUNT);
        String arn = functionArn(ACCOUNT, name);
        String url = url(ACCOUNT, name, null, "AWS_IAM");
        UserCredentials caller = user(ACCOUNT);

        grant(ACCOUNT, caller, statement("lambda:InvokeFunctionUrl", arn, ""));
        invoke(url, caller).statusCode(403).body("Message", equalTo(FORBIDDEN));
        grant(ACCOUNT, caller, statement("lambda:InvokeFunction", arn, ""));
        invoke(url, caller).statusCode(403);
        grant(ACCOUNT, caller, statement("lambda:InvokeFunctionUrl", arn, "") + ","
                + statement("lambda:InvokeFunction", arn, ""));
        invoke(url, caller).statusCode(200).body(equalTo("invoked"));
    }

    @Test
    void anIamUrlCarriesItsAuthTypeAndThatItIsAUrl() {
        String name = function(ACCOUNT);
        String arn = functionArn(ACCOUNT, name);
        String url = url(ACCOUNT, name, null, "AWS_IAM");
        UserCredentials caller = user(ACCOUNT);
        String invokedViaUrl = "\"Condition\":{\"Bool\":{\"lambda:InvokedViaFunctionUrl\":\"true\"}}";

        grant(ACCOUNT, caller, statement("lambda:InvokeFunctionUrl", arn,
                "\"Condition\":{\"StringEquals\":{\"lambda:FunctionUrlAuthType\":\"NONE\"}}") + ","
                + statement("lambda:InvokeFunction", arn, invokedViaUrl));
        invoke(url, caller).statusCode(403);
        grant(ACCOUNT, caller, statement("lambda:InvokeFunctionUrl", arn,
                "\"Condition\":{\"StringEquals\":{\"lambda:FunctionUrlAuthType\":\"AWS_IAM\","
                        + "\"lambda:FunctionArn\":\"" + arn + "\"}}") + ","
                + statement("lambda:InvokeFunction", arn, invokedViaUrl));
        invoke(url, caller).statusCode(200);
    }

    @Test
    void aFunctionPolicyAloneLetsACallerOfItsOwnAccountIn() {
        String name = function(ACCOUNT);
        String url = url(ACCOUNT, name, null, "AWS_IAM");
        String userName = "url-caller-" + UUID.randomUUID();
        UserCredentials caller = user(ACCOUNT, userName);

        invoke(url, caller).statusCode(403);
        permit(ACCOUNT, name, null, "arn:aws:iam::" + ACCOUNT + ":user/" + userName, "AWS_IAM");
        invoke(url, caller).statusCode(200);
    }

    @Test
    void aCallerOfAnotherAccountNeedsItsOwnPoliciesAndTheFunctionsToo() {
        String name = function(ACCOUNT);
        String arn = functionArn(ACCOUNT, name);
        String url = url(ACCOUNT, name, null, "AWS_IAM");
        String userName = "url-caller-" + UUID.randomUUID();
        UserCredentials caller = user(OTHER_ACCOUNT, userName);

        grant(OTHER_ACCOUNT, caller, statement("lambda:InvokeFunctionUrl", arn, "") + ","
                + statement("lambda:InvokeFunction", arn, ""));
        invoke(url, caller).statusCode(403);
        permit(ACCOUNT, name, null, "arn:aws:iam::" + OTHER_ACCOUNT + ":user/" + userName, "AWS_IAM");
        invoke(url, caller).statusCode(200);
    }

    @Test
    void anotherAccountsRootNeedsTheFunctionPolicyToo() {
        String name = function(ACCOUNT);
        String url = url(ACCOUNT, name, null, "AWS_IAM");

        invoke(url, ACCOUNT).statusCode(200);
        invoke(url, OTHER_ACCOUNT).statusCode(403).body("Message", equalTo(FORBIDDEN));
        permit(ACCOUNT, name, null, "arn:aws:iam::" + OTHER_ACCOUNT + ":root", "AWS_IAM");
        invoke(url, OTHER_ACCOUNT).statusCode(200);
    }

    @Test
    void anIamUrlTakesTheOneCredentialItsSignatureNamesForLambda() {
        String name = function(ACCOUNT);
        String arn = functionArn(ACCOUNT, name);
        String url = url(ACCOUNT, name, null, "AWS_IAM");
        UserCredentials permitted = user(ACCOUNT);
        UserCredentials unpermitted = user(ACCOUNT);
        grant(ACCOUNT, permitted, statement("lambda:InvokeFunctionUrl", arn, "") + ","
                + statement("lambda:InvokeFunction", arn, ""));

        invoke(url, permitted).statusCode(200);
        // Signed for another service: SigV4 scopes a credential to the service it reaches.
        given().port(endpoint.getPort())
                .header("Authorization", EnforcementFixtures.auth(permitted.accessKeyId(), REGION, "sts"))
                .get("/lambda-url/{url}/hello", url).then().statusCode(403)
                .header("x-amzn-ErrorType", "InvalidSignatureException")
                .body("message", equalTo("Credential should be scoped to correct service: 'lambda'. "));
        // A credential named inside another parameter is not the one the signature verifier checks.
        String header = EnforcementFixtures.auth(unpermitted.accessKeyId(), REGION, "lambda").replace(
                "AWS4-HMAC-SHA256 ", "AWS4-HMAC-SHA256 X-Note=Credential=" + permitted.accessKeyId()
                        + "/20260629/" + REGION + "/lambda/aws4_request, ");
        given().port(endpoint.getPort()).header("Authorization", header)
                .get("/lambda-url/{url}/hello", url).then().statusCode(403);
    }

    @Test
    void anAliasUrlIsCheckedOnTheAliasItInvokes() {
        String name = function(ACCOUNT);
        lambda(ACCOUNT).body("{\"Name\":\"live\",\"FunctionVersion\":\"$LATEST\"}")
                .post("/2015-03-31/functions/{name}/aliases", name).then().statusCode(201);
        String url = url(ACCOUNT, name, "live", "AWS_IAM");
        UserCredentials caller = user(ACCOUNT);

        String unqualified = functionArn(ACCOUNT, name);
        grant(ACCOUNT, caller, statement("lambda:InvokeFunctionUrl", unqualified, "") + ","
                + statement("lambda:InvokeFunction", unqualified, ""));
        invoke(url, caller).statusCode(403);
        String alias = unqualified + ":live";
        grant(ACCOUNT, caller, statement("lambda:InvokeFunctionUrl", alias, "") + ","
                + statement("lambda:InvokeFunction", alias, ""));
        invoke(url, caller).statusCode(200);
    }

    @Test
    void aPublicUrlNeedsItsFunctionPolicyToGrantBothActionsToEveryone() {
        String name = function(ACCOUNT);
        String url = url(ACCOUNT, name, null, "NONE");

        given().port(endpoint.getPort()).get("/lambda-url/{url}/", url).then()
                .statusCode(403).body("Message", equalTo(FORBIDDEN));
        addPermission(ACCOUNT, name, null, Map.of("Action", "lambda:InvokeFunctionUrl", "Principal", "*",
                "FunctionUrlAuthType", "NONE"));
        given().port(endpoint.getPort()).get("/lambda-url/{url}/", url).then().statusCode(403);
        addPermission(ACCOUNT, name, null, Map.of("Action", "lambda:InvokeFunction", "Principal", "*",
                "InvokedViaFunctionUrl", true));
        given().port(endpoint.getPort()).get("/lambda-url/{url}/", url).then().statusCode(200);
    }

    @Test
    void aPublicUrlTakesNoCredentialAndPassesItsAuthorizationHeaderOn() {
        String name = function(ACCOUNT);
        String url = url(ACCOUNT, name, null, "NONE");
        permit(ACCOUNT, name, null, "*", "NONE");
        UserCredentials unpermitted = user(ACCOUNT);

        given().port(endpoint.getPort()).header("Authorization", "Bearer application-token")
                .get("/lambda-url/{url}/", url).then().statusCode(200);
        invoke(url, unpermitted).statusCode(200);
    }

    @Test
    void configuringAUrlCarriesTheAuthTypeItSets() {
        // The guide's example: a caller allowed to create and update the URLs of the AWS_IAM auth type alone.
        String name = function(ACCOUNT);
        String arn = functionArn(ACCOUNT, name);
        UserCredentials caller = user(ACCOUNT);
        String signedOnly = "\"Condition\":{\"StringEquals\":{\"lambda:FunctionUrlAuthType\":\"AWS_IAM\"}}";
        grant(ACCOUNT, caller, statement("lambda:CreateFunctionUrlConfig", arn, signedOnly) + ","
                + statement("lambda:UpdateFunctionUrlConfig", arn, signedOnly));

        signed(caller.accessKeyId()).body("{\"AuthType\":\"NONE\"}")
                .post("/2021-10-31/functions/{name}/url", name).then().statusCode(403);
        signed(caller.accessKeyId()).body("{\"AuthType\":\"AWS_IAM\"}")
                .post("/2021-10-31/functions/{name}/url", name).then().statusCode(201);
        signed(caller.accessKeyId()).body("{\"AuthType\":\"NONE\"}")
                .put("/2021-10-31/functions/{name}/url", name).then().statusCode(403);
        signed(caller.accessKeyId()).body("{\"AuthType\":\"AWS_IAM\",\"InvokeMode\":\"BUFFERED\"}")
                .put("/2021-10-31/functions/{name}/url", name).then().statusCode(200);
    }

    /** Creates a function in {@code account}, deleted after the test, and returns its name. */
    private String function(String account) {
        String name = "url-iam-" + UUID.randomUUID();
        lambda(account).body("""
                {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler",
                 "Role":"arn:aws:iam::%s:role/lambda-role"}""".formatted(name, account))
                .post("/2015-03-31/functions").then().statusCode(201);
        deletions.push(() -> lambda(account).delete("/2015-03-31/functions/{name}", name).then().statusCode(204));
        return name;
    }

    /** Creates the function's URL, of the alias {@code qualifier} names when given, and returns the URL's id. */
    private String url(String account, String name, String qualifier, String authType) {
        String functionUrl = lambda(account).body("{\"AuthType\":\"" + authType + "\"}")
                .queryParams(qualifier == null ? Map.of() : Map.of("Qualifier", qualifier))
                .post("/2021-10-31/functions/{name}/url", name).then().statusCode(201)
                .extract().path("FunctionUrl");
        return URI.create(functionUrl).getHost().split("\\.", 2)[0];
    }

    /** Grants {@code principal} both actions in the function's own policy, as the guide's example does. */
    private void permit(String account, String name, String qualifier, String principal, String authType) {
        addPermission(account, name, qualifier, Map.of("Action", "lambda:InvokeFunctionUrl", "Principal", principal,
                "FunctionUrlAuthType", authType));
        addPermission(account, name, qualifier, Map.of("Action", "lambda:InvokeFunction", "Principal", principal,
                "InvokedViaFunctionUrl", true));
    }

    private void addPermission(String account, String name, String qualifier, Map<String, Object> grant) {
        Map<String, Object> request = new LinkedHashMap<>(grant);
        request.put("StatementId", "url-" + UUID.randomUUID());
        lambda(account).body(request)
                .queryParams(qualifier == null ? Map.of() : Map.of("Qualifier", qualifier))
                .post("/2015-03-31/functions/{name}/policy", name).then().statusCode(201);
    }

    private UserCredentials user(String account) {
        return user(account, "url-caller-" + UUID.randomUUID());
    }

    private UserCredentials user(String account, String userName) {
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(account, REGION, "iam"), userName);
        users.put(credentials.accessKeyId(), userName);
        return credentials;
    }

    /** Replaces the caller's inline policy with one holding {@code statements}. */
    private void grant(String account, UserCredentials caller, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(account, REGION, "iam"),
                users.get(caller.accessKeyId()), "url-invoke",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }

    private static String statement(String action, String resource, String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\""
                + (condition.isEmpty() ? "" : "," + condition) + "}";
    }

    private ValidatableResponse invoke(String url, UserCredentials caller) {
        return invoke(url, caller.accessKeyId());
    }

    /** A request to the URL signed for Lambda with {@code accessKeyId}, an account's root when it is the account id. */
    private ValidatableResponse invoke(String url, String accessKeyId) {
        return given().port(endpoint.getPort())
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, REGION, "lambda"))
                .get("/lambda-url/{url}/hello", url).then();
    }

    /** A Lambda request signed by the account's root. */
    private RequestSpecification lambda(String account) {
        return signed(account);
    }

    /** A Lambda request signed with {@code accessKeyId}. */
    private RequestSpecification signed(String accessKeyId) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, REGION, "lambda"));
    }

    private static String functionArn(String account, String name) {
        return "arn:aws:lambda:" + REGION + ":" + account + ":function:" + name;
    }
}
