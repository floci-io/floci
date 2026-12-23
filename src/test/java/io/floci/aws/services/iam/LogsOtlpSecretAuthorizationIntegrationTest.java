package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LogsAuthorizationFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * A subscription filter delivering to an OTLP endpoint names the secret it authenticates with, which its caller must be
 * able to read: "You must have secretsmanager:GetSecretValue permission on the secret and kms:Decrypt permission on its
 * key", as the CloudWatch Logs API reference's {@code HttpAuthentication} says. So must the caller of a
 * PutAccountPolicy whose subscription filter policy names one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LogsOtlpSecretAuthorizationIntegrationTest {

    /** An account of this class's own: a Region holds one subscription filter policy, and Logs deletes none. */
    private static final String ACCOUNT = "444455556666";
    private static final String REGION = "us-east-1";
    private static final String LOGS = statement("logs:*", "*", "");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    private String key;
    private String secret;

    @BeforeAll
    static void configureContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createSecretUnderACustomerManagedKey() {
        key = EnforcementFixtures.createKmsKeyNamed(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "kms"),
                "alias/" + EnforcementFixtures.uniqueName("otlp"));
        secret = secret(Map.of("KmsKeyId", key));
    }

    @ParameterizedTest
    @ValueSource(strings = {"apiKey", "bearerToken", "httpBasic"})
    void aSubscriptionFilterNeedsReadingItsSecretAndDecryptingWithItsKey(String method) {
        String group = group();

        refused(putFilter(user(LOGS), group, method, secret), "secretsmanager:GetSecretValue", secret);
        refused(putFilter(user(LOGS + "," + read(secret)), group, method, secret), "kms:Decrypt", key);
        putFilter(user(LOGS + "," + read(secret) + "," + statement("kms:Decrypt", key, "")), group, method, secret)
                .statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ApiKey", "BearerToken", "HttpBasic"})
    void anAccountPolicyNeedsReadingTheSecretItsDocumentNames(String method) {
        refused(putPolicy(user(LOGS), method), "secretsmanager:GetSecretValue", secret);
        refused(putPolicy(user(LOGS + "," + read(secret)), method), "kms:Decrypt", key);
        putPolicy(user(LOGS + "," + read(secret) + "," + statement("kms:Decrypt", key, "")), method).statusCode(200);
    }

    /** Secrets Manager asks AWS KMS for the key, through its own endpoint and with the secret's ARN as context. */
    @Test
    void theKeysDecryptCarriesWhatSecretsManagerSendsAwsKms() {
        String group = group();
        String reading = LOGS + "," + read(secret) + ",";

        putFilter(user(reading + statement("kms:Decrypt", key, condition("secretsmanager." + REGION, secret))), group,
                "apiKey", secret).statusCode(200);
        refused(putFilter(user(reading + statement("kms:Decrypt", key, condition("s3." + REGION, secret))), group,
                "apiKey", secret), "kms:Decrypt", key);
        refused(putFilter(user(reading + statement("kms:Decrypt", key,
                condition("secretsmanager." + REGION, secret + "-other"))), group, "apiKey", secret), "kms:Decrypt",
                key);
    }

    /** A secret under the AWS managed key records no key, and a filter naming no secret needs neither action. */
    @Test
    void onlyASecretUnderAKeyOfTheAccountNeedsDecryptingWithIt() {
        String group = group();
        String managed = secret(Map.of());

        putFilter(user(LOGS + "," + read(managed)), group, "apiKey", managed).statusCode(200);
        call(user(LOGS), "PutSubscriptionFilter", Map.of("logGroupName", group, "filterName", "plain",
                "filterPattern", "", "destinationArn", "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:none"))
                .statusCode(200);
    }

    /** Secrets Manager cannot decrypt with a key AWS KMS no longer acts on, whatever the caller's policies allow. */
    @ParameterizedTest
    @ValueSource(strings = {"DisableKey", "ScheduleKeyDeletion"})
    void aSecretUnderAKeyKmsDoesNotActOnIsRefused(String action) {
        String group = group();
        String caller = user(LOGS + "," + read(secret) + "," + statement("kms:Decrypt", "*", ""));
        putFilter(caller, group, "apiKey", secret).statusCode(200);

        json("kms", "TrentService." + action, Map.of("KeyId", key)).statusCode(200);
        refused(putFilter(caller, group, "apiKey", secret), "kms:Decrypt", "");
    }

    /** A value stays encrypted under the key its alias named when it was written, until the secret's key is set. */
    @Test
    void theKeyCheckedIsTheOneTheValueWasWrittenUnder() {
        String group = group();
        String other = EnforcementFixtures.createKmsKeyNamed(endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "kms"), "alias/" + EnforcementFixtures.uniqueName("otlp-other"));
        String alias = "alias/" + EnforcementFixtures.uniqueName("otlp-gone");
        json("kms", "TrentService.CreateAlias", Map.of("AliasName", alias, "TargetKeyId", key)).statusCode(200);
        String aliased = secret(Map.of("KmsKeyId", alias));
        String first = user(LOGS + "," + read(aliased) + "," + statement("kms:Decrypt", key, ""));
        String second = user(LOGS + "," + read(aliased) + "," + statement("kms:Decrypt", other, ""));

        json("kms", "TrentService.UpdateAlias", Map.of("AliasName", alias, "TargetKeyId", other)).statusCode(200);
        putFilter(first, group, "apiKey", aliased).statusCode(200);
        refused(putFilter(second, group, "apiKey", aliased), "kms:Decrypt", key);

        secrets("UpdateSecret", Map.of("SecretId", aliased, "KmsKeyId", alias)).statusCode(200);
        putFilter(second, group, "apiKey", aliased).statusCode(200);
        refused(putFilter(first, group, "apiKey", aliased), "kms:Decrypt", other);

        json("kms", "TrentService.DeleteAlias", Map.of("AliasName", alias)).statusCode(200);
        putFilter(second, group, "apiKey", aliased).statusCode(200);
        refused(putFilter(first, group, "apiKey", aliased), "kms:Decrypt", other);
    }

    /** An ARN without its random suffix names the same secret, so the same key. */
    @Test
    void aPartialArnNamesTheSecretWhoseKeyIsChecked() {
        String partial = secret.substring(0, secret.lastIndexOf('-'));

        refused(putFilter(user(LOGS + "," + read("*")), group(), "apiKey", partial), "kms:Decrypt", key);
    }

    /** A Deny on the secret, in the caller's policy or the secret's own, is on its full ARN however it is named. */
    @Test
    void aPartialArnDoesNotPassADenyOnTheSecret() {
        String partial = secret.substring(0, secret.lastIndexOf('-'));
        String allowed = LOGS + "," + read("*") + "," + statement("kms:Decrypt", "*", "");
        String group = group();
        putFilter(user(allowed), group, "apiKey", partial).statusCode(200);

        refused(putFilter(user(allowed + "," + read(secret).replace("Allow", "Deny")), group, "apiKey", partial),
                "secretsmanager:GetSecretValue", secret);

        secrets("PutResourcePolicy", Map.of("SecretId", secret, "ResourcePolicy", "{\"Version\":\"2012-10-17\","
                + "\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\","
                + "\"Action\":\"secretsmanager:GetSecretValue\",\"Resource\":\"*\"}]}")).statusCode(200);
        refused(putFilter(user(allowed), group, "apiKey", partial), "secretsmanager:GetSecretValue", secret);
    }

    @Test
    void aSecretNamingTheAwsManagedKeyNeedsItsReadAlone() {
        String managed = secret(Map.of("KmsKeyId", "alias/aws/secretsmanager"));

        putFilter(user(LOGS + "," + read(managed)), group(), "apiKey", managed).statusCode(200);
    }

    private static void refused(ValidatableResponse response, String action, String resource) {
        response.statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString(action)).body("message", containsString(resource));
    }

    private ValidatableResponse putFilter(String caller, String group, String method, String secretArn) {
        return call(caller, "PutSubscriptionFilter", Map.of("logGroupName", group, "filterName", "otlp",
                "filterPattern", "", "otlpDestination", Map.of("endpoint", "https://otlp.example.com",
                        "authentication", Map.of(method, Map.of("secretArn", secretArn)))));
    }

    private ValidatableResponse putPolicy(String caller, String method) {
        String document = """
                {"OtlpDestination": {"Endpoint": "https://otlp.example.com",
                 "Authentication": {"%s": {"SecretArn": "%s"}}}, "FilterPattern": ""}""".formatted(method, secret);
        return call(caller, "PutAccountPolicy", Map.of("policyName", "otlp", "policyType",
                "SUBSCRIPTION_FILTER_POLICY", "policyDocument", document));
    }

    private ValidatableResponse call(String caller, String action, Map<String, ?> body) {
        return LogsAuthorizationFixtures.call(endpoint.getPort(), caller, REGION, action, body).then();
    }

    private String group() {
        String name = EnforcementFixtures.uniqueName("otlp");
        call(ACCOUNT, "CreateLogGroup", Map.of("logGroupName", name)).statusCode(200);
        cleanup.register(() -> call(ACCOUNT, "DeleteLogGroup", Map.of("logGroupName", name)));
        return name;
    }

    /** The ARN of a secret the account's root creates with {@code members}, removed as the test ends. */
    private String secret(Map<String, String> members) {
        Map<String, String> body = new LinkedHashMap<>(members);
        body.put("Name", EnforcementFixtures.uniqueName("otlp"));
        body.put("SecretString", "token");
        String arn = secrets("CreateSecret", body).statusCode(200).extract().path("ARN");
        cleanup.register(() -> secrets("DeleteSecret", Map.of("SecretId", arn, "ForceDeleteWithoutRecovery", true)));
        return arn;
    }

    private ValidatableResponse secrets(String action, Map<String, ?> body) {
        return json("secretsmanager", "secretsmanager." + action, body);
    }

    private ValidatableResponse json(String service, String target, Map<String, ?> body) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, service))
                .header("X-Amz-Target", target).body(body).when().post("/").then();
    }

    private String user(String statements) {
        return LogsAuthorizationFixtures.user(cleanup, endpoint.getPort(), ACCOUNT, "otlp-", "otlp", statements);
    }

    private static String read(String secretArn) {
        return statement("secretsmanager:GetSecretValue", secretArn, "");
    }

    private static String condition(String service, String secretArn) {
        return ",\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\"" + service + ".amazonaws.com\","
                + "\"kms:EncryptionContext:SecretARN\":\"" + secretArn + "\"}}";
    }

    private static String statement(String action, String resource, String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"" + condition
                + "}";
    }
}
