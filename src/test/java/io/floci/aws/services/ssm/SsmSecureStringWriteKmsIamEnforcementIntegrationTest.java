package io.floci.aws.services.ssm;

import io.floci.aws.core.common.EncryptionSdkMessages;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A Parameter Store write encrypting a SecureString value asks AWS KMS to encrypt it as the caller, by the tier it
 * leaves the parameter in. The AWS KMS developer guide: "To encrypt a standard SecureString parameter value, the user
 * needs kms:Encrypt permission. To encrypt an advanced SecureString parameter value, the user needs kms:GenerateDataKey
 * permission", and "To encrypt and decrypt advanced SecureString parameters, Parameter Store uses envelope encryption
 * with the AWS Encryption SDK".
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmSecureStringWriteKmsIamEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final String ACCOUNT_ID = "000000000000";
    private static final String VALUE = "secure-value";
    /** A value over the standard tier's 4096 bytes, which only an advanced parameter holds. */
    private static final String LARGE_VALUE = "x".repeat(5000);

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aStandardWriteNeedsKmsEncryptOnItsKeyThroughParameterStore() {
        String keyArn = createKey();
        String name = "/secure-write-" + UUID.randomUUID();
        cleanup.register(() -> ssm(ACCOUNT_ID, "DeleteParameter", "{\"Name\":\"" + name + "\"}"));

        String generating = writer(keyArn, "kms:GenerateDataKey", "");
        refused(ssm(generating, "PutParameter", put(name, VALUE, keyArn, null)), "kms:Encrypt");
        ssm(ACCOUNT_ID, "GetParameter", "{\"Name\":\"" + name + "\"}").statusCode(400)
                .body("__type", equalTo("ParameterNotFound"));

        String elsewhere = writer(keyArn, "kms:Encrypt", viaService("ec2.us-east-1.amazonaws.com"));
        refused(ssm(elsewhere, "PutParameter", put(name, VALUE, keyArn, null)), "kms:Encrypt");

        String encrypting = writer(keyArn, "kms:Encrypt", viaService("ssm.us-east-1.amazonaws.com")
                .replace("}}", ",\"kms:EncryptionContext:PARAMETER_ARN\":\"arn:aws:ssm:us-east-1:" + ACCOUNT_ID
                        + ":parameter" + name + "\"}}"));
        ssm(encrypting, "PutParameter", put(name, VALUE, keyArn, null)).statusCode(200);
        kms("GetKeyLastUsage", "{\"KeyId\":\"" + keyArn + "\"}").statusCode(200)
                .body("KeyLastUsage.Operation", equalTo("Encrypt"));
    }

    /**
     * An advanced write needs {@code kms:GenerateDataKey}, whether the request asks for the tier, leaves it to
     * Intelligent-Tiering with a value only the tier holds, or overwrites an advanced parameter naming none; a refused
     * overwrite leaves the parameter as it was.
     */
    @Test
    void anAdvancedWriteNeedsKmsGenerateDataKeyWhateverMadeItAdvanced() {
        String keyArn = createKey();
        String name = "/secure-write-" + UUID.randomUUID();
        cleanup.register(() -> ssm(ACCOUNT_ID, "DeleteParameter", "{\"Name\":\"" + name + "\"}"));
        String encrypting = writer(keyArn, "kms:Encrypt", "");
        String generating = writer(keyArn, "kms:GenerateDataKey", "");

        refused(ssm(encrypting, "PutParameter", put(name, VALUE, keyArn, "Advanced")), "kms:GenerateDataKey");
        refused(ssm(encrypting, "PutParameter", put(name, LARGE_VALUE, keyArn, "Intelligent-Tiering")),
                "kms:GenerateDataKey");
        ssm(generating, "PutParameter", put(name, VALUE, keyArn, "Advanced")).statusCode(200);

        String overwrite = "{\"Name\":\"" + name + "\",\"Value\":\"changed\",\"Type\":\"SecureString\",\"KeyId\":\""
                + keyArn + "\",\"Overwrite\":true}";
        refused(ssm(encrypting, "PutParameter", overwrite), "kms:GenerateDataKey");
        ssm(ACCOUNT_ID, "GetParameter", "{\"Name\":\"" + name + "\",\"WithDecryption\":true}").statusCode(200)
                .body("Parameter.Value", equalTo(VALUE))
                .body("Parameter.Version", equalTo(1));
        ssm(generating, "PutParameter", overwrite).statusCode(200);
    }

    /**
     * An advanced value is stored as an AWS Encryption SDK message under a data key its KMS key generates, which a read
     * without decryption returns and a decrypting read has KMS decrypt, under the parameter's encryption context: "Each
     * advanced parameter value is encrypted under a unique data key, and the data key is encrypted under a KMS key",
     * and "when you get an advanced SecureString parameter value, Parameter Store uses the AWS Encryption SDK to
     * decrypt the parameter value. This requires a call to AWS KMS to decrypt the encrypted data key."
     */
    @Test
    void anAdvancedValueIsAnEncryptionSdkMessageWhoseDataKeyKmsDecrypts() {
        String keyArn = createKey();
        String name = "/secure-write-" + UUID.randomUUID();
        cleanup.register(() -> ssm(ACCOUNT_ID, "DeleteParameter", "{\"Name\":\"" + name + "\"}"));
        ssm(ACCOUNT_ID, "PutParameter", put(name, LARGE_VALUE, keyArn, "Advanced")).statusCode(200);
        kms("GetKeyLastUsage", "{\"KeyId\":\"" + keyArn + "\"}").statusCode(200)
                .body("KeyLastUsage.Operation", equalTo("GenerateDataKey"));

        String stored = ssm(ACCOUNT_ID, "GetParameter", "{\"Name\":\"" + name + "\"}").statusCode(200)
                .extract().path("Parameter.Value");
        EncryptionSdkMessages.Message message = EncryptionSdkMessages.parse(Base64.getDecoder().decode(stored));
        assertEquals(Map.of("PARAMETER_ARN", "arn:aws:ssm:us-east-1:" + ACCOUNT_ID + ":parameter" + name),
                message.encryptionContext());
        assertEquals(keyArn, message.kmsDataKey().providerInfo());

        String reader = createUserWithPolicy("advanced-reader", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ssm:GetParameter*","Resource":"*"}
                ]}""");
        refused(ssm(reader, "GetParameter", "{\"Name\":\"" + name + "\",\"WithDecryption\":true}"), "kms:Decrypt");
        ssm(ACCOUNT_ID, "GetParameter", "{\"Name\":\"" + name + "\",\"WithDecryption\":true}").statusCode(200)
                .body("Parameter.Value", equalTo(LARGE_VALUE));
        kms("GetKeyLastUsage", "{\"KeyId\":\"" + keyArn + "\"}").statusCode(200)
                .body("KeyLastUsage.Operation", equalTo("Decrypt"));
    }

    private static void refused(ValidatableResponse response, String action) {
        response.statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("is not authorized to perform: " + action));
    }

    private static String put(String name, String value, String keyArn, String tier) {
        return "{\"Name\":\"" + name + "\",\"Value\":\"" + value + "\",\"Type\":\"SecureString\",\"KeyId\":\""
                + keyArn + "\"" + (tier == null ? "" : ",\"Tier\":\"" + tier + "\"") + "}";
    }

    private static String viaService(String endpoint) {
        return ",\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\"" + endpoint + "\"}}";
    }

    /** A user allowed every Parameter Store write and {@code action} on {@code keyArn}, under {@code condition}. */
    private String writer(String keyArn, String action, String condition) {
        return createUserWithPolicy("secure-writer", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["ssm:PutParameter","ssm:GetParameter"],"Resource":"*"},
                  {"Effect":"Allow","Action":"%s","Resource":"%s"%s}
                ]}""".formatted(action, keyArn, condition));
    }

    private String createKey() {
        String keyArn = kms("CreateKey", "{}").statusCode(200).extract().path("KeyMetadata.Arn");
        cleanup.register(() -> kms("ScheduleKeyDeletion", "{\"KeyId\":\"" + keyArn + "\",\"PendingWindowInDays\":7}")
                .statusCode(200));
        return keyArn;
    }

    private String createUserWithPolicy(String prefix, String policyDocument) {
        String userName = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(ACCOUNT_ID, "iam"), userName).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "inline",
                policyDocument);
        return accessKeyId;
    }

    private static ValidatableResponse kms(String action, String body) {
        return json(ACCOUNT_ID, "kms", "TrentService." + action, body);
    }

    private static ValidatableResponse ssm(String accessKeyId, String action, String body) {
        return json(accessKeyId, "ssm", "AmazonSSM." + action, body);
    }

    private static ValidatableResponse json(String accessKeyId, String scope, String target, String body) {
        return given()
                .header("Authorization", auth(accessKeyId, scope))
                .header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/").then();
    }
}
