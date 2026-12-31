package io.floci.aws.services.ssm;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * A Parameter Store read decrypting a SecureString value asks AWS KMS to decrypt it as the caller. The AWS KMS
 * developer guide: "When you use WithDecryption, Parameter Store calls the AWS KMS Decrypt operation on your behalf",
 * and "To decrypt either type of SecureString parameter value, the user needs kms:Decrypt permission". The Systems
 * Manager user guide: "Retrieving a decrypted SecureString value requires kms:Decrypt permission on the key that
 * encrypted it, regardless of which Parameter Store operation is used."
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmSecureStringKmsIamEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final String ACCOUNT_ID = "000000000000";
    private static final String VALUE = "secure-value";
    private static final String READS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"ssm:GetParameter*","Resource":"*"}
            ]}""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void everyReadDecryptingACustomerManagedKeysValueNeedsTheCallersKmsDecrypt() {
        String keyArn = createKey();
        String path = "/secure-kms-" + UUID.randomUUID();
        String name = putSecureString(path + "/cmk", keyArn);
        String reader = createUserWithPolicy("reads-only", READS);
        String decrypter = createUserWithPolicy("reads-and-decrypt", decryptPolicy(keyArn, ""));

        for (Read read : reads(name, path)) {
            ssm(reader, read.action(), read.body()).statusCode(400)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", containsString("is not authorized to perform: kms:Decrypt on resource: "
                            + keyArn));
            ssm(decrypter, read.action(), read.body()).statusCode(200)
                    .body(read.value(), equalTo(VALUE));
        }
        // Without decryption the read answers the ciphertext, and asks KMS for nothing.
        ssm(reader, "GetParameter", "{\"Name\":\"" + name + "\"}").statusCode(200)
                .body("Parameter.Value", not(equalTo(VALUE)));
    }

    @Test
    void theRequestCarriesParameterStoresEndpointAndTheParametersArnAsItsEncryptionContext() {
        String keyArn = createKey();
        String allowed = putSecureString("/secure-kms-" + UUID.randomUUID(), keyArn);
        String other = putSecureString("/secure-kms-" + UUID.randomUUID(), keyArn);
        String caller = createUserWithPolicy("context", decryptPolicy(keyArn, """
                ,"Condition":{"StringEquals":{"kms:ViaService":"ssm.us-east-1.amazonaws.com",
                  "kms:EncryptionContext:PARAMETER_ARN":"arn:aws:ssm:us-east-1:%s:parameter%s"}}"""
                .formatted(ACCOUNT_ID, allowed)));

        ssm(caller, "GetParameter", decrypting(allowed)).statusCode(200)
                .body("Parameter.Value", equalTo(VALUE));
        ssm(caller, "GetParameter", decrypting(other)).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
    }

    /**
     * The AWS managed key is decided by its key policy, which holds the statement the AWS KMS developer guide gives an
     * AWS managed key: "All AWS managed keys use a kms:ViaService condition key in their key policy document. This
     * condition allows the KMS key to be used only for requests that come from the service that created the KMS key."
     * A read through Parameter Store needs no kms:Decrypt of the caller's own, and an explicit Deny of it in the
     * caller's policies refuses the read.
     */
    @Test
    void aValueUnderTheAwsManagedKeyIsDecidedByItsKeyPolicy() {
        String name = putSecureString("/secure-kms-" + UUID.randomUUID(), null);
        String reader = createUserWithPolicy("default-key", READS);
        String denied = createUserWithPolicy("default-key-denied", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ssm:GetParameter*","Resource":"*"},
                  {"Effect":"Deny","Action":"kms:Decrypt","Resource":"*"}
                ]}""");

        ssm(reader, "GetParameter", decrypting(name)).statusCode(200)
                .body("Parameter.Value", equalTo(VALUE));
        ssm(denied, "GetParameter", decrypting(name)).statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        String keyId = kms("DescribeKey", "{\"KeyId\":\"alias/aws/ssm\"}").statusCode(200)
                .extract().path("KeyMetadata.KeyId");
        kms("GetKeyPolicy", "{\"KeyId\":\"" + keyId + "\"}").statusCode(200)
                .body("Policy", containsString("\"kms:ViaService\":\"ssm.us-east-1.amazonaws.com\""))
                .body("Policy", containsString("\"kms:CallerAccount\":\"" + ACCOUNT_ID + "\""));
    }

    /**
     * The AWS KMS developer guide: "The KMS key is not enabled. When this occurs, Parameter Store returns an
     * InvalidKeyId exception with a detailed error message from AWS KMS." The Systems Manager user guide, of a
     * GetParameters request: "A SecureString whose KMS key is disabled or deleted is listed in InvalidParameters
     * instead".
     */
    @Test
    void aKeyKmsRefusesFailsTheReadWithInvalidKeyIdButGetParametersListsItsParameterInvalid() {
        String keyArn = createKey();
        String path = "/secure-kms-" + UUID.randomUUID();
        String disabled = putSecureString(path + "/disabled", keyArn);
        String usable = putSecureString("/secure-kms-" + UUID.randomUUID(), null);
        kms("DisableKey", "{\"KeyId\":\"" + keyArn + "\"}").statusCode(200);

        for (Read read : reads(disabled, path)) {
            if (read.action().equals("GetParameters")) {
                continue;
            }
            ssm(ACCOUNT_ID, read.action(), read.body()).statusCode(400)
                    .body("__type", equalTo("InvalidKeyId"))
                    .body("message", containsString(keyArn));
        }
        ssm(ACCOUNT_ID, "GetParameters", "{\"Names\":[\"" + disabled + "\",\"" + usable
                + "\"],\"WithDecryption\":true}").statusCode(200)
                .body("Parameters.Name", contains(usable))
                .body("InvalidParameters", contains(disabled));
        ssm(ACCOUNT_ID, "GetParameter", "{\"Name\":\"" + disabled + "\"}").statusCode(200)
                .body("Parameter.Value", not(equalTo(VALUE)));
    }

    /**
     * A SecureString put under a key KMS holds nothing under is stored without a ciphertext, and a read decrypting it
     * answers it as stored: KMS took no part in storing it, so there is no key use for it to refuse.
     */
    @Test
    void aValuePutUnderAKeyKmsNeverHeldIsReadAsStored() {
        String path = "/secure-kms-" + UUID.randomUUID();
        String name = putSecureString(path + "/unheld", "arn:aws:kms:us-east-1:" + ACCOUNT_ID + ":key/"
                + UUID.randomUUID());

        for (Read read : reads(name, path)) {
            ssm(ACCOUNT_ID, read.action(), read.body()).statusCode(200)
                    .body(read.value(), equalTo(VALUE));
        }
    }

    @Test
    void aDecryptingReadIsTheKeysLastUse() {
        String keyArn = createKey();
        String name = putSecureString("/secure-kms-" + UUID.randomUUID(), keyArn);

        ssm(ACCOUNT_ID, "GetParameter", decrypting(name)).statusCode(200);
        kms("GetKeyLastUsage", "{\"KeyId\":\"" + keyArn + "\"}").statusCode(200)
                .body("KeyLastUsage.Operation", equalTo("Decrypt"));
    }

    /** A read decrypting the parameter {@code name}, under {@code path}, and where its response holds the value. */
    private record Read(String action, String body, String value) {
    }

    private static List<Read> reads(String name, String path) {
        return List.of(new Read("GetParameter", decrypting(name), "Parameter.Value"),
                new Read("GetParameters", "{\"Names\":[\"" + name + "\"],\"WithDecryption\":true}",
                        "Parameters[0].Value"),
                new Read("GetParametersByPath", "{\"Path\":\"" + path + "\",\"WithDecryption\":true}",
                        "Parameters[0].Value"),
                new Read("GetParameterHistory", decrypting(name), "Parameters[0].Value"));
    }

    private static String decrypting(String name) {
        return "{\"Name\":\"" + name + "\",\"WithDecryption\":true}";
    }

    private static String decryptPolicy(String keyArn, String condition) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ssm:GetParameter*","Resource":"*"},
                  {"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s"%s}
                ]}""".formatted(keyArn, condition);
    }

    private String createKey() {
        String keyArn = kms("CreateKey", "{}").statusCode(200).extract().path("KeyMetadata.Arn");
        cleanup.register(() -> kms("ScheduleKeyDeletion", "{\"KeyId\":\"" + keyArn + "\",\"PendingWindowInDays\":7}")
                .statusCode(200));
        return keyArn;
    }

    /** Puts {@code name} as a SecureString encrypted under {@code keyArn}, the AWS managed key where it is null. */
    private String putSecureString(String name, String keyArn) {
        ssm(ACCOUNT_ID, "PutParameter", "{\"Name\":\"" + name + "\",\"Value\":\"" + VALUE
                + "\",\"Type\":\"SecureString\"" + (keyArn == null ? "" : ",\"KeyId\":\"" + keyArn + "\"") + "}")
                .statusCode(200);
        cleanup.register(() -> ssm(ACCOUNT_ID, "DeleteParameter", "{\"Name\":\"" + name + "\"}").statusCode(200));
        return name;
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
        RequestSpecification request = given()
                .header("Authorization", auth(accessKeyId, scope))
                .header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1")
                .body(body);
        return request.when().post("/").then();
    }
}
