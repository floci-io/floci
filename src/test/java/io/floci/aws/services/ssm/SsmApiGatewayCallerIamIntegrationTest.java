package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.WebSocketTestSupport;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An API Gateway integration calling Parameter Store is the caller of the requests a decrypting read has Parameter
 * Store make, as the role its credentials name or the request's own signer: "When you use WithDecryption, Parameter
 * Store calls the AWS KMS Decrypt operation on your behalf", and "To decrypt either type of SecureString parameter
 * value, the user needs kms:Decrypt permission". The key Parameter Store itself uses, {@code aws/ssm}, is decided by
 * its key policy, which lets its account use it through Parameter Store, so it needs nothing of the caller.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmApiGatewayCallerIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String API_GATEWAY = "apigateway.amazonaws.com";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";
    private static final String GET_PARAMETER_URI = "arn:aws:apigateway:" + REGION + ":ssm:action/GetParameter";
    private static final String PUT_PARAMETER_URI = "arn:aws:apigateway:" + REGION + ":ssm:action/PutParameter";
    private static final String VALUE = "secure-value";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anIntegrationsRoleNeedsKmsDecryptOnACustomerManagedKey() {
        String key = createKey();
        String name = putSecureString(key);
        String refusedRole = callerRole(statements(getParameter()));

        Response refused = callRest(restApi("NONE", refusedRole), Map.of(), decrypting(name));
        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("assumed-role/" + refusedRole.substring(refusedRole.lastIndexOf('/') + 1)
                + " is not authorized to perform: kms:Decrypt on resource: " + key), refused.asString());

        String allowedRole = callerRole(statements(getParameter(), decrypt(key, Map.of(
                "kms:ViaService", "ssm.us-east-1.amazonaws.com",
                "kms:EncryptionContext:PARAMETER_ARN", "arn:aws:ssm:us-east-1:" + ACCOUNT + ":parameter" + name))));
        Response answered = callRest(restApi("NONE", allowedRole), Map.of(), decrypting(name));
        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals(VALUE, answered.jsonPath().getString("Parameter.Value"));
    }

    @Test
    void anIntegrationsRoleReadsAValueUnderParameterStoresOwnKeyWithNoKmsPermission() {
        String name = putSecureString(null);

        Response answered = callRest(restApi("NONE", callerRole(statements(getParameter()))), Map.of(),
                decrypting(name));

        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals(VALUE, answered.jsonPath().getString("Parameter.Value"));
    }

    /**
     * The {@code aws/ssm} key's policy allows its account's principals through Parameter Store, which an explicit Deny
     * of {@code kms:Decrypt} in the role's own policies still overrides.
     */
    @Test
    void anIntegrationsRoleDenyingKmsDecryptIsRefusedUnderParameterStoresOwnKey() {
        String name = putSecureString(null);
        String deniedRole = callerRole(statements(getParameter(),
                Map.of("Effect", "Deny", "Action", "kms:Decrypt", "Resource", "*")));

        Response refused = callRest(restApi("NONE", deniedRole), Map.of(), decrypting(name));

        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("is not authorized to perform: kms:Decrypt"), refused.asString());
    }

    /** Credentials that pass the caller through make the signer of an {@code AWS_IAM} method the caller. */
    @Test
    void aCallerPassedThroughNeedsKmsDecryptItself() throws Exception {
        String key = createKey();
        String name = putSecureString(key);
        String api = restApi("AWS_IAM", PASSTHROUGH);
        String body = decrypting(name);

        Response refused = callRest(api, signed(api, body, user(statements(invoke(), getParameter()))), body);
        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("is not authorized to perform: kms:Decrypt on resource: " + key),
                refused.asString());

        Response answered = callRest(api, signed(api, body, user(statements(invoke(), getParameter(),
                decrypt(key, Map.of())))), body);
        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals(VALUE, answered.jsonPath().getString("Parameter.Value"));
    }

    /**
     * Parameter Store reads the secret a reference names with its caller's own {@code secretsmanager:GetSecretValue},
     * and answers a refusal as a failed dependency call.
     */
    @Test
    void anIntegrationsRoleNeedsTheSecretAReferenceNames() {
        String secret = "ssm-ref-" + UUID.randomUUID();
        secretsManager("CreateSecret", "{\"Name\":\"" + secret + "\",\"SecretString\":\"" + VALUE + "\"}")
                .statusCode(200);
        cleanup.register(() -> secretsManager("DeleteSecret", "{\"SecretId\":\"" + secret
                + "\",\"ForceDeleteWithoutRecovery\":true}").statusCode(200));
        String reference = decrypting(SsmService.SECRET_REFERENCE_PREFIX + secret);

        Response refused = callRest(restApi("NONE", callerRole(statements(getParameter()))), Map.of(), reference);
        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("An error occurred while calling one AWS dependency service."),
                refused.asString());

        Response answered = callRest(restApi("NONE", callerRole(statements(getParameter(),
                Map.of("Effect", "Allow", "Action", "secretsmanager:GetSecretValue", "Resource", "*")))), Map.of(),
                reference);
        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals(VALUE, answered.jsonPath().getString("Parameter.Value"));
    }

    /** The role is checked on the secret with the keys the secret gives, its tags among them. */
    @Test
    void anIntegrationsRoleIsCheckedOnTheTagsOfTheSecretAReferenceNames() {
        String secret = "ssm-ref-" + UUID.randomUUID();
        secretsManager("CreateSecret", "{\"Name\":\"" + secret + "\",\"SecretString\":\"" + VALUE
                + "\",\"Tags\":[{\"Key\":\"Team\",\"Value\":\"payments\"}]}").statusCode(200);
        cleanup.register(() -> secretsManager("DeleteSecret", "{\"SecretId\":\"" + secret
                + "\",\"ForceDeleteWithoutRecovery\":true}").statusCode(200));
        String reference = decrypting(SsmService.SECRET_REFERENCE_PREFIX + secret);
        Function<String, Map<String, Object>> taggedFor = team -> Map.of("Effect", "Allow",
                "Action", "secretsmanager:GetSecretValue", "Resource", "*",
                "Condition", Map.of("StringEquals", Map.of("aws:ResourceTag/Team", team)));

        Response answered = callRest(restApi("NONE", callerRole(statements(getParameter(),
                taggedFor.apply("payments")))), Map.of(), reference);
        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals(VALUE, answered.jsonPath().getString("Parameter.Value"));
        Response refused = callRest(restApi("NONE", callerRole(statements(getParameter(),
                taggedFor.apply("billing")))), Map.of(), reference);
        assertEquals(400, refused.statusCode(), refused.asString());
    }

    /**
     * A write through the integration has its role checked for what Parameter Store asks AWS KMS for by the tier the
     * parameter is left in: "To encrypt a standard SecureString parameter value, the user needs kms:Encrypt
     * permission. To encrypt an advanced SecureString parameter value, the user needs kms:GenerateDataKey permission".
     */
    @Test
    void anIntegrationsRoleWritingASecureStringNeedsItsTiersKmsAction() {
        String key = createKey();
        String name = "/ssm-api-" + UUID.randomUUID();
        cleanup.register(() -> json("ssm", "AmazonSSM.DeleteParameter", "{\"Name\":\"" + name + "\"}"));
        String standard = "{\"Name\":\"" + name + "\",\"Value\":\"" + VALUE + "\",\"Type\":\"SecureString\","
                + "\"KeyId\":\"" + key + "\"}";
        String advanced = standard.replace("}", ",\"Tier\":\"Advanced\",\"Overwrite\":true}");
        Map<String, Object> putParameter = Map.of("Effect", "Allow", "Action", "ssm:PutParameter", "Resource", "*");

        String refusedRole = callerRole(statements(putParameter));
        Response refused = callRest(restApi("NONE", refusedRole, PUT_PARAMETER_URI), Map.of(), standard);
        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("is not authorized to perform: kms:Encrypt on resource: " + key),
                refused.asString());

        String encryptingRole = callerRole(statements(putParameter,
                Map.of("Effect", "Allow", "Action", "kms:Encrypt", "Resource", key)));
        String api = restApi("NONE", encryptingRole, PUT_PARAMETER_URI);
        Response written = callRest(api, Map.of(), standard);
        assertEquals(200, written.statusCode(), written.asString());
        Response advancedRefused = callRest(api, Map.of(), advanced);
        assertEquals(400, advancedRefused.statusCode(), advancedRefused.asString());
        assertTrue(advancedRefused.asString().contains("is not authorized to perform: kms:GenerateDataKey"),
                advancedRefused.asString());
    }

    private static Map<String, Object> getParameter() {
        return Map.of("Effect", "Allow", "Action", "ssm:GetParameter", "Resource", "*");
    }

    private static Map<String, Object> invoke() {
        return Map.of("Effect", "Allow", "Action", "execute-api:Invoke", "Resource", "*");
    }

    /** {@code kms:Decrypt} on {@code key}, under {@code conditions} where there are any. */
    private static Map<String, Object> decrypt(String key, Map<String, String> conditions) {
        Map<String, Object> statement = new HashMap<>(Map.of("Effect", "Allow", "Action", "kms:Decrypt",
                "Resource", key));
        if (!conditions.isEmpty()) {
            statement.put("Condition", Map.of("StringEquals", conditions));
        }
        return statement;
    }

    @SafeVarargs
    private static String statements(Map<String, Object>... statements) {
        return JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17",
                "Statement", List.of(statements)));
    }

    private static String decrypting(String name) {
        return "{\"Name\":\"" + name + "\",\"WithDecryption\":true}";
    }

    private String callerRole(String policy) {
        return WebSocketTestSupport.createRole(cleanup, baseUri.getPort(), ACCOUNT, API_GATEWAY, policy);
    }

    private EnforcementFixtures.UserCredentials user(String policy) {
        String name = "ssm-api-" + UUID.randomUUID();
        String authorization = auth(ACCOUNT, "iam");
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                authorization, name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, name, "p", policy);
        return user;
    }

    private String createKey() {
        String keyArn = json("kms", "TrentService.CreateKey", "{}").statusCode(200).extract().path("KeyMetadata.Arn");
        cleanup.register(() -> json("kms", "TrentService.ScheduleKeyDeletion", "{\"KeyId\":\"" + keyArn
                + "\",\"PendingWindowInDays\":7}").statusCode(200));
        return keyArn;
    }

    /** Puts a SecureString encrypted under {@code keyArn}, Parameter Store's own key where it is null. */
    private String putSecureString(String keyArn) {
        String name = "/ssm-api-" + UUID.randomUUID();
        json("ssm", "AmazonSSM.PutParameter", "{\"Name\":\"" + name + "\",\"Value\":\"" + VALUE
                + "\",\"Type\":\"SecureString\"" + (keyArn == null ? "" : ",\"KeyId\":\"" + keyArn + "\"") + "}")
                .statusCode(200);
        cleanup.register(() -> json("ssm", "AmazonSSM.DeleteParameter", "{\"Name\":\"" + name + "\"}")
                .statusCode(200));
        return name;
    }

    private static ValidatableResponse secretsManager(String action, String body) {
        return json("secretsmanager", "secretsmanager." + action, body);
    }

    private static ValidatableResponse json(String scope, String target, String body) {
        return given().header("Authorization", auth(ACCOUNT, scope)).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then();
    }

    /** A REST API whose {@code POST /read} passes its body to GetParameter and its refusals through as 400. */
    private String restApi(String authorizationType, String credentials) {
        return restApi(authorizationType, credentials, GET_PARAMETER_URI);
    }

    /** As above, passing the body to the Parameter Store action {@code uri} names. */
    private String restApi(String authorizationType, String credentials, String uri) {
        String api = create("/restapis", Map.of("name", "ssm-api"), "id");
        cleanup.register(() -> management().delete("/restapis/" + api));
        String root = management().get("/restapis/" + api + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String resource = create("/restapis/" + api + "/resources/" + root, Map.of("pathPart", "read"), "id");
        String method = "/restapis/" + api + "/resources/" + resource + "/methods/POST";
        put(method, Map.of("authorizationType", authorizationType));
        put(method + "/integration", Map.of("type", "AWS", "httpMethod", "POST", "uri", uri,
                "credentials", credentials));
        for (String status : List.of("200", "400")) {
            put(method + "/responses/" + status, Map.of());
            put(method + "/integration/responses/" + status,
                    Map.of("selectionPattern", "200".equals(status) ? "" : status));
        }
        String deployment = create("/restapis/" + api + "/deployments", Map.of(), "id");
        create("/restapis/" + api + "/stages", Map.of("stageName", "dev", "deploymentId", deployment), "stageName");
        return api;
    }

    private static String restPath(String api) {
        return "/restapis/" + api + "/dev/_user_request_/read";
    }

    private Response callRest(String api, Map<String, String> headers, String body) {
        return given().port(baseUri.getPort()).headers(headers).contentType("application/json")
                .body(body.getBytes(StandardCharsets.UTF_8)).post(restPath(api));
    }

    private Map<String, String> signed(String api, String body, EnforcementFixtures.UserCredentials user)
            throws Exception {
        return ExecuteApiRequestSigner.signedHeaders("POST", restPath(api), Map.of(),
                baseUri.getHost() + ":" + baseUri.getPort(), body.getBytes(StandardCharsets.UTF_8),
                user.accessKeyId(), user.secretAccessKey(), REGION, Instant.now());
    }

    private RequestSpecification management() {
        return WebSocketTestSupport.signed(ACCOUNT, REGION, "apigateway").port(baseUri.getPort());
    }

    private String create(String path, Map<String, Object> body, String idMember) {
        return management().contentType(ContentType.JSON).body(new HashMap<>(body)).post(path)
                .then().statusCode(201).extract().path(idMember);
    }

    private void put(String path, Map<String, Object> body) {
        management().contentType(ContentType.JSON).body(new HashMap<>(body)).put(path).then().statusCode(201);
    }
}
