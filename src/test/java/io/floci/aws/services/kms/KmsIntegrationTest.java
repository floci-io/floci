package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.path.json.config.JsonPathConfig;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Cipher;
import javax.crypto.KEM;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class KmsIntegrationTest {

    private static final String KMS_CONTENT_TYPE = "application/x-amz-json-1.1";
    /** What follows the refused value in the message of a KeySpec outside the model's enum. */
    private static final String KEY_SPEC_REFUSED = "' at 'keySpec' failed to satisfy constraint: "
            + "Member must satisfy enum value set: [RSA_2048, RSA_3072, RSA_4096, ECC_NIST_P256, ECC_NIST_P384, "
            + "ECC_NIST_P521, ECC_SECG_P256K1, ECC_NIST_EDWARDS25519, SYMMETRIC_DEFAULT, HMAC_224, HMAC_256, "
            + "HMAC_384, HMAC_512, SM2, ML_DSA_44, ML_DSA_65, ML_DSA_87, ML_KEM_512, ML_KEM_768, ML_KEM_1024]";
    /** As above, for a KeyPairSpec. */
    private static final String KEY_PAIR_SPEC_REFUSED = "' at 'keyPairSpec' failed to satisfy constraint: "
            + "Member must satisfy enum value set: [RSA_2048, RSA_3072, RSA_4096, ECC_NIST_P256, ECC_NIST_P384, "
            + "ECC_NIST_P521, ECC_SECG_P256K1, SM2, ECC_NIST_EDWARDS25519, ML_KEM_512, ML_KEM_768, ML_KEM_1024, "
            + "ML_DSA_44, ML_DSA_65, ML_DSA_87]";
    /** Reads JSON numbers as exact decimals rather than floats. */
    private static final JsonPathConfig EXACT_NUMBERS = new JsonPathConfig(JsonPathConfig.NumberReturnType.BIG_DECIMAL);

    @Inject
    KmsService kmsService;

    @Inject
    IamService iamService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** CreateKey reads MultiRegion as KMS's deserializer reads a boolean, the reading its IAM condition key has. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "true | true", "\"true\" | true", "\"YES\" | true", "\"y\" | true", "\"1\" | true",
            "false | false", "null | false", "\"false\" | false", "\"No\" | false", "\"0\" | false"
    })
    void createKeyReadsMultiRegionAsTheDeserializerReadsABoolean(String value, boolean multiRegion) {
        createKeyWithMultiRegion(value)
                .statusCode(200)
                .body("KeyMetadata.MultiRegion", equalTo(multiRegion))
                .body("KeyMetadata.KeyId", multiRegion ? startsWith("mrk-") : not(startsWith("mrk-")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"maybe\" | STRING_VALUE can not be converted to an Boolean",
            "1 | NUMBER_VALUE can not be converted to a Boolean",
            "1.5 | DECIMAL_VALUE cannot be converted to Boolean",
            "[true] | Start of list found where not expected",
            "{} | Start of structure or map found where not expected."
    })
    void createKeyRefusesAMultiRegionValueThatIsNotABoolean(String value, String message) {
        createKeyWithMultiRegion(value)
                .statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo(message));
    }

    private static ValidatableResponse createKeyWithMultiRegion(String value) {
        return callKms("CreateKey", "{\"MultiRegion\": " + value + "}").then();
    }

    /**
     * Every member KMS's model gives as a boolean is read as its deserializer reads one, before the operation runs:
     * {@code BypassPolicyLockoutSafetyCheck}, which Floci's operations take no further, refuses a number as
     * {@code MultiRegion} does, so IAM's {@code kms:BypassPolicyLockoutSafetyCheck}, which gives such a value no key,
     * never meets a request that goes on.
     */
    @Test
    void bypassPolicyLockoutSafetyCheckRefusesANumberAsEveryKmsBooleanDoes() {
        String keyId = callKms("CreateKey", "{}").then().statusCode(200).extract().path("KeyMetadata.KeyId");
        String putPolicy = """
                {"KeyId":"%s","BypassPolicyLockoutSafetyCheck":%%s,"Policy":"{\\"Version\\":\\"2012-10-17\\",\
                \\"Statement\\":[{\\"Effect\\":\\"Allow\\",\
                \\"Principal\\":{\\"AWS\\":\\"arn:aws:iam::000000000000:root\\"},\
                \\"Action\\":\\"kms:*\\",\\"Resource\\":\\"*\\"}]}"}""".formatted(keyId);
        for (Map.Entry<String, String> call : Map.of("CreateKey", "{\"BypassPolicyLockoutSafetyCheck\":%s}",
                "PutKeyPolicy", putPolicy).entrySet()) {
            callKms(call.getKey(), call.getValue().formatted("1"))
                    .then().statusCode(400)
                    .body("__type", equalTo("SerializationException"))
                    .body("message", equalTo("NUMBER_VALUE can not be converted to a Boolean"));
            callKms(call.getKey(), call.getValue().formatted("true")).then().statusCode(200);
        }
    }

    @Test
    void rejectsPolicyPrincipalWhenTheRolePathDoesNotMatch() {
        String roleName = "kms-policy-path-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        IamRole role = iamService.createRole(roleName, "/team/",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},"
                        + "\"Action\":\"sts:AssumeRole\"}]}",
                "KMS policy path test", 3600, Map.of());
        String requestedArn = role.getArn().replace("/team/", "/missing/");
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"kms:DescribeKey","Resource":"*"}]}
                """.formatted(requestedArn);

        AwsException error = assertThrows(AwsException.class,
                () -> kmsService.createKey("path mismatch", null, null, policy, Map.of(), null, "us-east-1"));

        assertEquals("MalformedPolicyDocumentException", error.getErrorCode());
    }

    @Test
    void updatePrimaryRegionAnswersNoBodyAndDescribeKeyShowsTheChange() {
        String keyId = kms("us-east-1", "CreateKey", "{\"MultiRegion\": true}")
                .statusCode(200).extract().path("KeyMetadata.KeyId");
        kms("us-east-1", "ReplicateKey", "{\"KeyId\": \"" + keyId + "\", \"ReplicaRegion\": \"us-west-2\"}")
                .statusCode(200);

        kms("us-east-1", "UpdatePrimaryRegion", "{\"KeyId\": \"" + keyId + "\", \"PrimaryRegion\": \"us-west-2\"}")
                .statusCode(200).body(emptyString());

        for (String region : new String[] {"us-east-1", "us-west-2"}) {
            String configuration = "KeyMetadata.MultiRegionConfiguration.";
            kms(region, "DescribeKey", "{\"KeyId\": \"" + keyId + "\"}")
                    .statusCode(200)
                    .body(configuration + "MultiRegionKeyType",
                            equalTo("us-west-2".equals(region) ? "PRIMARY" : "REPLICA"))
                    .body(configuration + "PrimaryKey.Region", equalTo("us-west-2"))
                    .body(configuration + "ReplicaKeys.Region", equalTo(List.of("us-east-1")));
        }
    }

    @Test
    void updatePrimaryRegionRefusesAPrimaryRegionTheModelDoes() {
        String request = "{\"KeyId\": \"mrk-1234abcd12ab34cd56ef1234567890ab\"%s}";
        kms("us-east-1", "UpdatePrimaryRegion", request.formatted(""))
                .statusCode(400).body("__type", equalTo("ValidationException"));
        kms("us-east-1", "UpdatePrimaryRegion", request.formatted(", \"PrimaryRegion\": \"west\""))
                .statusCode(400).body("__type", equalTo("ValidationException"));
        kms("us-east-1", "UpdatePrimaryRegion", request.formatted(", \"PrimaryRegion\": 2"))
                .statusCode(400).body("__type", equalTo("SerializationException"));
    }

    private static ValidatableResponse kms(String region, String action, String body) {
        return given()
                .contentType(KMS_CONTENT_TYPE)
                .header("X-Amz-Target", "TrentService." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260904/" + region + "/kms/aws4_request")
                .body(body)
            .when()
                .post("/")
            .then();
    }

    @Test
    void replicateKeyReturnsMultiRegionMetadataThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {
                        "Description": "multi-region-primary",
                        "MultiRegion": true
                    }
                    """)
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.MultiRegion", equalTo(true))
                .body("KeyMetadata.KeyId", matchesPattern("mrk-[0-9a-f]{32}"))
                .body("KeyMetadata.MultiRegionConfiguration.MultiRegionKeyType", equalTo("PRIMARY"))
                .extract().path("KeyMetadata.KeyId");

        String replicaKeyArn = given()
                .header("X-Amz-Target", "TrentService.ReplicateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {
                        "KeyId": "%s",
                        "ReplicaRegion": "us-west-2",
                        "Description": "multi-region-replica",
                        "Tags": [{"TagKey":"environment","TagValue":"test"}]
                    }
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("ReplicaKeyMetadata.KeyId", equalTo(keyId))
                .body("ReplicaKeyMetadata.MultiRegion", equalTo(true))
                .body("ReplicaKeyMetadata.MultiRegionConfiguration.MultiRegionKeyType", equalTo("REPLICA"))
                .body("ReplicaKeyMetadata.MultiRegionConfiguration.PrimaryKey.Region", equalTo("us-east-1"))
                .body("ReplicaKeyMetadata.MultiRegionConfiguration.ReplicaKeys[0].Region", equalTo("us-west-2"))
                .body("ReplicaPolicy", notNullValue())
                .body("ReplicaTags[0].TagKey", equalTo("environment"))
                .body("ReplicaTags[0].TagValue", equalTo("test"))
                .extract().path("ReplicaKeyMetadata.Arn");

        String plaintext = Base64.getEncoder().encodeToString(
                "multi-region payload".getBytes(StandardCharsets.UTF_8));
        String ciphertext = given()
                .header("X-Amz-Target", "TrentService.Encrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {
                        "KeyId": "%s",
                        "Plaintext": "%s"
                    }
                    """.formatted(keyId, plaintext))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract().path("CiphertextBlob");

        given()
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=AKID/20260922/us-west-2/kms/aws4_request")
                .header("X-Amz-Target", "TrentService.Decrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {
                        "KeyId": "%s",
                        "CiphertextBlob": "%s"
                    }
                    """.formatted(keyId, ciphertext))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("Plaintext", equalTo(plaintext))
                .body("KeyId", equalTo(replicaKeyArn));
    }

    @Test
    void createKeyWithoutDescriptionReturnsEmptyDescription() {
        String keyId = given()
            .header("X-Amz-Target", "TrentService.CreateKey")
            .contentType(KMS_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KeyMetadata.Description", equalTo(""))
            .extract().path("KeyMetadata.KeyId");

        given()
            .header("X-Amz-Target", "TrentService.DescribeKey")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "KeyId": "%s"
                }
                """.formatted(keyId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KeyMetadata.Description", equalTo(""));
    }

    @Test
    void describeKeyReturnsEmptyDescriptionForStoredKeyWithoutOne() {
        String keyId = given()
            .header("X-Amz-Target", "TrentService.CreateKey")
            .contentType(KMS_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("KeyMetadata.KeyId");
        kmsService.describeKey(keyId, "us-east-1").setDescription(null);

        given()
            .header("X-Amz-Target", "TrentService.DescribeKey")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "KeyId": "%s"
                }
                """.formatted(keyId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KeyMetadata.Description", equalTo(""));
    }

    @Test
    void updateKeyDescriptionRoundTripThroughJsonHandler() {
        JsonPath key = given()
            .header("X-Amz-Target", "TrentService.CreateKey")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "Description": "old description"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KeyMetadata.KeyId", notNullValue())
            .extract().jsonPath();

        String keyId = key.getString("KeyMetadata.KeyId");
        assertNotNull(keyId);
        List<String> encryptionAlgorithms = key.getList("KeyMetadata.EncryptionAlgorithms");
        assertEquals(List.of("SYMMETRIC_DEFAULT"), encryptionAlgorithms);

        given()
            .header("X-Amz-Target", "TrentService.UpdateKeyDescription")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "KeyId": "%s",
                    "Description": "new description"
                }
                """.formatted(keyId))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "TrentService.DescribeKey")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "KeyId": "%s"
                }
                """.formatted(keyId))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KeyMetadata.Description", equalTo("new description"))
            .body("KeyMetadata.EncryptionAlgorithms", equalTo(List.of("SYMMETRIC_DEFAULT")));
    }

    @Test
    void generateMacAndVerifyMacRoundTripThroughJsonHandler() {
        String keyId = given()
            .header("X-Amz-Target", "TrentService.CreateKey")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "Description": "integration-hmac",
                    "KeyUsage": "GENERATE_VERIFY_MAC",
                    "CustomerMasterKeySpec": "HMAC_256"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KeyMetadata.KeyId", notNullValue())
            .body("KeyMetadata.Arn", startsWith("arn:aws:kms:"))
            .body("KeyMetadata.KeyUsage", equalTo("GENERATE_VERIFY_MAC"))
            .body("KeyMetadata.CustomerMasterKeySpec", equalTo("HMAC_256"))
            .extract().jsonPath().getString("KeyMetadata.KeyId");

        String message = Base64.getEncoder().encodeToString(
                "kms integration mac message".getBytes(StandardCharsets.UTF_8));
        String mac = given()
            .header("X-Amz-Target", "TrentService.GenerateMac")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "KeyId": "%s",
                    "Message": "%s",
                    "MacAlgorithm": "HMAC_SHA_256"
                }
                """.formatted(keyId, message))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KeyId", startsWith("arn:aws:kms:"))
            .body("Mac", notNullValue())
            .body("MacAlgorithm", equalTo("HMAC_SHA_256"))
            .extract().jsonPath().getString("Mac");

        assertEquals(32, Base64.getDecoder().decode(mac).length);

        given()
            .header("X-Amz-Target", "TrentService.VerifyMac")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "KeyId": "%s",
                    "Message": "%s",
                    "Mac": "%s",
                    "MacAlgorithm": "HMAC_SHA_256"
                }
                """.formatted(keyId, message, mac))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("KeyId", startsWith("arn:aws:kms:"))
            .body("MacAlgorithm", equalTo("HMAC_SHA_256"))
            .body("MacValid", equalTo(true));

        String differentMessage = Base64.getEncoder().encodeToString(
                "different message".getBytes(StandardCharsets.UTF_8));

        given()
            .header("X-Amz-Target", "TrentService.VerifyMac")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "KeyId": "%s",
                    "Message": "%s",
                    "Mac": "%s",
                    "MacAlgorithm": "HMAC_SHA_256"
                }
                """.formatted(keyId, differentMessage, mac))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("KMSInvalidMacException"))
            .body("message", nullValue());
    }

    @Test
    void generateRandomReturnsBase64Plaintext() {
        // RED phase: This test is expected to fail until GenerateRandom is wired
        // in KmsJsonHandler.handle(). Currently returns 400 UnsupportedOperation.
        String plaintextBase64 = given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "NumberOfBytes": 32
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Plaintext", notNullValue())
            .extract().jsonPath().getString("Plaintext");

        assertEquals(32, Base64.getDecoder().decode(plaintextBase64).length);
    }

    @Test
    void generateRandomMissingNumberOfBytesReturnsError() {
        given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("NumberOfBytes is required."));
    }

    @Test
    void generateRandomZeroBytesReturnsError() {
        given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "NumberOfBytes": 0
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value '0' at 'numberOfBytes' failed to satisfy "
                    + "constraint: Member must have value greater than or equal to 1"));
    }

    @Test
    void generateRandomNegativeBytesReturnsError() {
        given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "NumberOfBytes": -1
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void generateRandomTooManyBytesReturnsError() {
        given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "NumberOfBytes": 1025
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value '1025' at 'numberOfBytes' failed to satisfy "
                    + "constraint: Member must have value less than or equal to 1024"));
    }

    @Test
    void generateRandomOneByteReturnsSuccess() {
        String plaintextBase64 = given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "NumberOfBytes": 1
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Plaintext", notNullValue())
            .extract().jsonPath().getString("Plaintext");

        assertEquals(1, Base64.getDecoder().decode(plaintextBase64).length);
    }

    @Test
    void generateRandomMaxBytesReturnsSuccess() {
        String plaintextBase64 = given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "NumberOfBytes": 1024
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Plaintext", notNullValue())
            .extract().jsonPath().getString("Plaintext");

        assertEquals(1024, Base64.getDecoder().decode(plaintextBase64).length);
    }

    @Test
    void generateRandomWithARecipientHoldingNoDocumentReturnsError() {
        given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "NumberOfBytes": 32,
                    "Recipient": {}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void generateRandomWithCustomKeyStoreIdReturnsError() {
        given()
            .header("X-Amz-Target", "TrentService.GenerateRandom")
            .contentType(KMS_CONTENT_TYPE)
            .body("""
                {
                    "NumberOfBytes": 32,
                    "CustomKeyStoreId": "cks-1234567890"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    void rotateKeyOnDemandReturnsKeyId() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType("application/x-amz-json-1.1")
                .body("{\"Description\":\"rotate-on-demand\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.RotateKeyOnDemand")
                .contentType("application/x-amz-json-1.1")
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("KeyId", equalTo(keyId));
    }

    @Test
    void disableKeyUpdatesDescribeKeyState() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"disable-key\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.DisableKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.DescribeKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.Enabled", equalTo(false))
                .body("KeyMetadata.KeyState", equalTo("Disabled"));
    }

    @Test
    void enableKeyRestoresKeyState() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"enable-key\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.DisableKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.EnableKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.DescribeKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.Enabled", equalTo(true))
                .body("KeyMetadata.KeyState", equalTo("Enabled"));
    }

    @Test
    void scheduleKeyDeletionAnswersTheKeyStateAndTheWaitingPeriod() {
        for (Integer days : new Integer[] {7, null}) {
            String keyArn = given()
                    .header("X-Amz-Target", "TrentService.CreateKey")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"Description\":\"schedule-deletion-response\"}")
                    .when().post("/")
                    .then().statusCode(200)
                    .extract().path("KeyMetadata.Arn");

            given()
                    .header("X-Amz-Target", "TrentService.ScheduleKeyDeletion")
                    .contentType(KMS_CONTENT_TYPE)
                    .body(days == null ? "{\"KeyId\":\"" + keyArn + "\"}"
                            : "{\"KeyId\":\"" + keyArn + "\",\"PendingWindowInDays\":" + days + "}")
                    .when().post("/")
                    .then()
                    .statusCode(200)
                    .body("KeyId", equalTo(keyArn))
                    .body("KeyState", equalTo("PendingDeletion"))
                    .body("PendingWindowInDays", equalTo(days == null ? 30 : days))
                    .body("DeletionDate", notNullValue());
        }
    }

    @Test
    void aPrimaryKeyWithAReplicaAnswersNoDeletionDate() {
        String keyId = kms("us-east-1", "CreateKey", "{\"MultiRegion\":true}")
                .statusCode(200).extract().path("KeyMetadata.KeyId");
        kms("us-east-1", "ReplicateKey", "{\"KeyId\":\"" + keyId + "\",\"ReplicaRegion\":\"us-west-2\"}")
                .statusCode(200);

        kms("us-east-1", "ScheduleKeyDeletion", "{\"KeyId\":\"" + keyId + "\",\"PendingWindowInDays\":7}")
                .statusCode(200)
                .body("KeyState", equalTo("PendingReplicaDeletion"))
                .body("PendingWindowInDays", equalTo(7))
                .body("$", not(hasKey("DeletionDate")));
        kms("us-east-1", "DescribeKey", "{\"KeyId\":\"" + keyId + "\"}")
                .statusCode(200)
                .body("KeyMetadata.KeyState", equalTo("PendingReplicaDeletion"))
                .body("KeyMetadata.PendingDeletionWindowInDays", equalTo(7))
                .body("KeyMetadata", not(hasKey("DeletionDate")));
    }

    @Test
    void cancellingADeletionLeavesTheKeyDisabled() {
        String keyId = kms("us-east-1", "CreateKey", "{}").statusCode(200).extract().path("KeyMetadata.KeyId");
        String key = "{\"KeyId\":\"" + keyId + "\"}";
        kms("us-east-1", "ScheduleKeyDeletion", key).statusCode(200);

        kms("us-east-1", "CancelKeyDeletion", key).statusCode(200);
        kms("us-east-1", "DescribeKey", key)
                .statusCode(200)
                .body("KeyMetadata.KeyState", equalTo("Disabled"))
                .body("KeyMetadata.Enabled", equalTo(false))
                .body("KeyMetadata", not(hasKey("DeletionDate")));
        kms("us-east-1", "CancelKeyDeletion", key)
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"));
    }

    @Test
    void enableKeyOnPendingDeletionKeyFails() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"enable-pending-deletion\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.ScheduleKeyDeletion")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s","PendingWindowInDays":7}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.EnableKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"));
    }

    @Test
    void updateKeyDescriptionRequiresDescription() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"missing-description-update\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.UpdateKeyDescription")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @Test
    void listGrantsReturnsEmptyGrantListThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"list-grants-empty\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(0))
                .body("Truncated", equalTo(false));
    }

    @Test
    void listGrantsReturnsNotFoundForUnknownKey() {
        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"non-existent-id\"}")
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void createGrantAndListGrantsRoundTripThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"create-grant-round-trip\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        String grantId = given()
                .header("X-Amz-Target", "TrentService.CreateGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                        {
                            "KeyId": "%s",
                            "GranteePrincipal": "arn:aws:iam::000000000000:user/grantee",
                            "Name": "vellum-tenant-round-trip",
                            "Constraints": {"EncryptionContextEquals": {"tenant_id": "tenant-001"}},
                            "Operations": ["Encrypt", "Decrypt"]
                        }
                        """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("GrantId", notNullValue())
                .body("GrantToken", notNullValue())
                .extract()
                .path("GrantId");

        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(1))
                .body("Grants[0].GrantId", equalTo(grantId))
                .body("Grants[0].KeyId", startsWith("arn:aws:kms:"))
                .body("Grants[0].GranteePrincipal", equalTo("arn:aws:iam::000000000000:user/grantee"))
                .body("Grants[0].Name", equalTo("vellum-tenant-round-trip"))
                .body("Grants[0].Constraints.EncryptionContextEquals.tenant_id", equalTo("tenant-001"))
                .body("Grants[0].Operations[0]", equalTo("Encrypt"))
                .body("Grants[0].Operations[1]", equalTo("Decrypt"))
                .body("Truncated", equalTo(false));
    }

    @Test
    void createGrantReturnsValidationForMissingRequiredFields() {
        given()
                .header("X-Amz-Target", "TrentService.CreateGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"GranteePrincipal\":\"arn:aws:iam::000000000000:user/grantee\",\"Operations\":[\"Encrypt\"]}")
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @Test
    void createGrantReturnsNotFoundForUnknownKey() {
        given()
                .header("X-Amz-Target", "TrentService.CreateGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                        {
                            "KeyId": "non-existent-id",
                            "GranteePrincipal": "arn:aws:iam::000000000000:user/grantee",
                            "Operations": ["Encrypt"]
                        }
                        """)
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"));
    }

    // ──────────────────────────── Phase 4: Pagination, Filters, ListRetirableGrants ────────────────────────────

    @Test
    void listGrantsSupportsPaginationThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"pagination-key\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        for (int i = 0; i < 3; i++) {
            given()
                    .header("X-Amz-Target", "TrentService.CreateGrant")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"KeyId\":\"" + keyId + "\",\"GranteePrincipal\":\"arn:aws:iam::000000000000:user/grantee\",\"Operations\":[\"Encrypt\"]}")
                    .when().post("/")
                    .then().statusCode(200);
        }

        String nextMarker = given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"Limit\":2}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(2))
                .body("Truncated", equalTo(true))
                .body("NextMarker", notNullValue())
                .extract().path("NextMarker");

        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"Marker\":\"" + nextMarker + "\",\"Limit\":2}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(1))
                .body("Truncated", equalTo(false));
    }

    @Test
    void listGrantsReturnsInvalidMarkerForBadMarker() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"bad-marker-key\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"Marker\":\"bad-marker\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidMarkerException"));
    }

    @Test
    void listKeysPagesWithLimitAndMarker() {
        String account = TestAccounts.randomId();
        String authorization = "AWS4-HMAC-SHA256 Credential=" + account
                + "/20261103/us-east-1/kms/aws4_request";
        JsonPath initial = kmsAs(authorization, "ListKeys", "{}")
                .then().statusCode(200)
                .extract().jsonPath();
        List<String> expectedKeyIds = new ArrayList<>(initial.getList("Keys.KeyId"));
        for (int i = 0; i < 2; i++) {
            String keyId = kmsAs(authorization, "CreateKey", "{}")
                    .then().statusCode(200)
                    .extract().path("KeyMetadata.KeyId");
            expectedKeyIds.add(keyId);
        }

        JsonPath unpaged = kmsAs(authorization, "ListKeys", "{}")
                .then()
                .statusCode(200)
                .body("Truncated", equalTo(false))
                .body("$", not(hasKey("NextMarker")))
                .extract().jsonPath();
        List<String> allKeyIds = unpaged.getList("Keys.KeyId");
        assertEquals(new HashSet<>(expectedKeyIds), new HashSet<>(allKeyIds));
        assertEquals(expectedKeyIds.size(), allKeyIds.size());

        List<String> pagedKeyIds = new ArrayList<>();
        String marker = null;
        do {
            String body = marker == null ? "{\"Limit\":1}" : "{\"Limit\":1,\"Marker\":\"" + marker + "\"}";
            JsonPath page = kmsAs(authorization, "ListKeys", body)
                    .then()
                    .statusCode(200)
                    .body("Keys.size()", equalTo(1))
                    .extract().jsonPath();
            pagedKeyIds.addAll(page.getList("Keys.KeyId"));
            marker = page.getBoolean("Truncated") ? page.getString("NextMarker") : null;
            assertTrue(pagedKeyIds.size() <= allKeyIds.size(), "paging did not terminate");
        } while (marker != null);

        assertEquals(new HashSet<>(allKeyIds), new HashSet<>(pagedKeyIds));
        assertEquals(allKeyIds.size(), pagedKeyIds.size());
    }

    @Test
    void listResourceTagsPagesByKeyAndResumesByArn() {
        JsonPath key = callKms("CreateKey", """
                {"Tags":[{"TagKey":"team","TagValue":"platform"},{"TagKey":"env","TagValue":"test"}]}
                """).then().statusCode(200).extract().jsonPath();
        String id = key.getString("KeyMetadata.KeyId");
        String arn = key.getString("KeyMetadata.Arn");
        String marker = callKms("ListResourceTags", "{\"KeyId\":\"%s\",\"Limit\":1}".formatted(id))
                .then().statusCode(200)
                .body("Tags", equalTo(List.of(Map.of("TagKey", "env", "TagValue", "test"))))
                .body("Truncated", equalTo(true))
                .body("NextMarker", notNullValue())
                .body("NextMarker", not(emptyString()))
                .extract().path("NextMarker");

        callKms("ListResourceTags", "{\"KeyId\":\"%s\",\"Marker\":\"%s\"}".formatted(arn, marker))
                .then().statusCode(200)
                .body("Tags", equalTo(List.of(Map.of("TagKey", "team", "TagValue", "platform"))))
                .body("Truncated", equalTo(false))
                .body("$", not(hasKey("NextMarker")));

        String other = callKms("CreateKey", "{}").then().statusCode(200).extract().path("KeyMetadata.KeyId");
        callKms("ListResourceTags", "{\"KeyId\":\"%s\",\"Marker\":\"%s\"}".formatted(other, marker))
                .then().statusCode(400)
                .body("__type", equalTo("InvalidMarkerException"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Limit|0|ValidationException",
            "Limit|1001|ValidationException",
            "Limit|1.5|SerializationException",
            "Limit|\"1\"|SerializationException",
            "Marker|\"\"|ValidationException",
            "Marker|\"   \"|InvalidMarkerException",
            "Marker|1|SerializationException",
            "Marker|\"unknown\"|InvalidMarkerException"})
    void listResourceTagsRejectsInvalidPagination(String field, String value, String error) {
        String keyId = callKms("CreateKey", "{}").then().statusCode(200).extract().path("KeyMetadata.KeyId");
        callKms("ListResourceTags", "{\"KeyId\":\"%s\",\"%s\":%s}".formatted(keyId, field, value))
                .then().statusCode(400)
                .body("__type", equalTo(error));
    }

    @Test
    void listAliasesPagesAfterKeyIdFilter() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String prefix = "alias/paging-" + System.nanoTime() + "-";
        for (int i = 0; i < 3; i++) {
            given()
                    .header("X-Amz-Target", "TrentService.CreateAlias")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"AliasName\":\"" + prefix + i + "\",\"TargetKeyId\":\"" + keyId + "\"}")
                    .when().post("/")
                    .then().statusCode(200);
        }

        JsonPath first = given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"Limit\":2}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Aliases.size()", equalTo(2))
                .body("Truncated", equalTo(true))
                .body("NextMarker", notNullValue())
                .extract().jsonPath();

        JsonPath second = given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"Limit\":2,\"Marker\":\"" + first.getString("NextMarker") + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Aliases.size()", equalTo(1))
                .body("Truncated", equalTo(false))
                .body("$", not(hasKey("NextMarker")))
                .extract().jsonPath();

        List<String> names = new ArrayList<>(first.getList("Aliases.AliasName"));
        names.addAll(second.getList("Aliases.AliasName"));
        assertEquals(List.of(prefix + 0, prefix + 1, prefix + 2), names);
        assertTrue(second.getList("Aliases.TargetKeyId").stream().allMatch(keyId::equals));
    }

    @Test
    void listAliasesResumesAfterMarkedAliasIsDeleted() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String prefix = "alias/resume-" + System.nanoTime() + "-";
        for (int i = 0; i < 3; i++) {
            given()
                    .header("X-Amz-Target", "TrentService.CreateAlias")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"AliasName\":\"" + prefix + i + "\",\"TargetKeyId\":\"" + keyId + "\"}")
                    .when().post("/")
                    .then().statusCode(200);
        }

        String marker = given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"Limit\":1}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Aliases.AliasName", equalTo(List.of(prefix + 0)))
                .body("Truncated", equalTo(true))
                .extract().path("NextMarker");

        // Delete-while-listing, as Terraform and cloud-nuke do: the alias the marker names is gone.
        given()
                .header("X-Amz-Target", "TrentService.DeleteAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"" + prefix + 0 + "\"}")
                .when().post("/")
                .then().statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"Limit\":1,\"Marker\":\"" + marker + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Aliases.AliasName", equalTo(List.of(prefix + 1)))
                .body("Truncated", equalTo(true));
    }

    @Test
    void listAliasesClampsLimitToDocumentedMaximum() {
        // A key holds at most 50 aliases, so the 101 are spread over three keys and the account's are listed.
        List<String> keyIds = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            keyIds.add(given()
                    .header("X-Amz-Target", "TrentService.CreateKey")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{}")
                    .when().post("/")
                    .then().statusCode(200)
                    .extract().path("KeyMetadata.KeyId"));
        }

        String prefix = "alias/clamp-" + System.nanoTime() + "-";
        for (int i = 0; i < 101; i++) {
            given()
                    .header("X-Amz-Target", "TrentService.CreateAlias")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"AliasName\":\"" + prefix + i + "\",\"TargetKeyId\":\"" + keyIds.get(i % 3) + "\"}")
                    .when().post("/")
                    .then().statusCode(200);
        }

        // The ListAliases reference allows Limit 1-100, so a larger Limit returns at most 100.
        given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Limit\":1000}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Aliases.size()", equalTo(100))
                .body("Truncated", equalTo(true))
                .body("NextMarker", notNullValue());
    }

    @Test
    void listMarkerIsRejectedOutsideTheListingThatIssuedIt() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");
        String prefix = "alias/context-" + System.nanoTime() + "-";
        for (int i = 0; i < 2; i++) {
            given()
                    .header("X-Amz-Target", "TrentService.CreateAlias")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"AliasName\":\"" + prefix + i + "\",\"TargetKeyId\":\"" + keyId + "\"}")
                    .when().post("/")
                    .then().statusCode(200);
        }
        String marker = given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"Limit\":1}")
                .when().post("/")
                .then().statusCode(200)
                .body("Truncated", equalTo(true))
                .extract().path("NextMarker");

        // Same action without the KeyId filter, and another action, must not accept it.
        for (String[] reuse : new String[][] {
                {"ListAliases", "{\"Marker\":\"" + marker + "\"}"},
                {"ListKeys", "{\"Marker\":\"" + marker + "\"}"}}) {
            given()
                    .header("X-Amz-Target", "TrentService." + reuse[0])
                    .contentType(KMS_CONTENT_TYPE)
                    .body(reuse[1])
                    .when().post("/")
                    .then()
                    .statusCode(400)
                    .body("__type", equalTo("InvalidMarkerException"));
        }
    }

    @Test
    void listAliasesMarkerIsBoundToTheResolvedKeyId() {
        JsonPath created = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath();
        String keyId = created.getString("KeyMetadata.KeyId");
        String keyArn = created.getString("KeyMetadata.Arn");
        String prefix = "alias/bound-" + System.nanoTime() + "-";
        for (int i = 0; i < 3; i++) {
            given()
                    .header("X-Amz-Target", "TrentService.CreateAlias")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"AliasName\":\"" + prefix + i + "\",\"TargetKeyId\":\"" + keyId + "\"}")
                    .when().post("/")
                    .then().statusCode(200);
        }

        // A marker minted with the filter as the key ARN pages on with the filter as the key id, and the
        // other way round: the marker names the key the page was filtered by. ListAliases names its key by
        // key ID or key ARN alone, as botocore documents it, refusing an alias.
        String[][] pairs = {{keyArn, keyId}, {keyId, keyArn}};
        for (String[] pair : pairs) {
            String marker = given()
                    .header("X-Amz-Target", "TrentService.ListAliases")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"KeyId\":\"" + pair[0] + "\",\"Limit\":1}")
                    .when().post("/")
                    .then().statusCode(200)
                    .body("Aliases.AliasName", equalTo(List.of(prefix + 0)))
                    .extract().path("NextMarker");
            given()
                    .header("X-Amz-Target", "TrentService.ListAliases")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"KeyId\":\"" + pair[1] + "\",\"Limit\":1,\"Marker\":\"" + marker + "\"}")
                    .when().post("/")
                    .then().statusCode(200)
                    .body("Aliases.AliasName", equalTo(List.of(prefix + 1)));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ListKeys|0|ValidationException",
            "ListAliases|-1|ValidationException",
            "ListAliases|1001|ValidationException",
            "ListKeys|\"abc\"|SerializationException",
            "ListAliases|1.5|SerializationException"})
    void listKeysAndAliasesRejectLimitOutsideTheModel(String action, String limit, String errorType) {
        given()
                .header("X-Amz-Target", "TrentService." + action)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Limit\":" + limit + "}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo(errorType));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ListKeys|''|ValidationException",
            "ListAliases|''|ValidationException",
            "ListKeys|' '|InvalidMarkerException",
            "ListAliases|' '|InvalidMarkerException"})
    void listKeysAndAliasesRejectBlankMarker(String action, String marker, String errorType) {
        given()
                .header("X-Amz-Target", "TrentService." + action)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Marker\":\"" + marker + "\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo(errorType));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ListKeys|{}|START_OBJECT",
            "ListKeys|[]|START_ARRAY",
            "ListKeys|1|NUMBER_VALUE",
            "ListKeys|true|TRUE_VALUE",
            "ListKeys|false|FALSE_VALUE",
            "ListAliases|{}|START_OBJECT",
            "ListAliases|[]|START_ARRAY",
            "ListAliases|1|NUMBER_VALUE",
            "ListAliases|true|TRUE_VALUE",
            "ListAliases|false|FALSE_VALUE"})
    void listKeysAndAliasesRejectNonStringMarker(String action, String marker, String token) {
        given()
                .header("X-Amz-Target", "TrentService." + action)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Marker\":" + marker + "}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo(token + " can not be converted to a String"));
    }

    @ParameterizedTest
    @CsvSource({"ListKeys", "ListAliases"})
    void listMarkerIsRejectedInAnotherAccount(String action) {
        String issuer = "AWS4-HMAC-SHA256 Credential=000000000101/20260215/us-east-1/kms/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String other = "AWS4-HMAC-SHA256 Credential=000000000102/20260215/us-east-1/kms/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        // Both accounts list the AWS managed keys and aliases, so the first page is truncated.
        String marker = given()
                .header("Authorization", issuer)
                .header("X-Amz-Target", "TrentService." + action)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Limit\":1}")
                .when().post("/")
                .then().statusCode(200)
                .body("Truncated", equalTo(true))
                .extract().path("NextMarker");

        given()
                .header("Authorization", other)
                .header("X-Amz-Target", "TrentService." + action)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Limit\":1,\"Marker\":\"" + marker + "\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidMarkerException"));

        given()
                .header("Authorization", issuer)
                .header("X-Amz-Target", "TrentService." + action)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Limit\":1,\"Marker\":\"" + marker + "\"}")
                .when().post("/")
                .then().statusCode(200);
    }

    @Test
    void anotherAccountsKeyOrAliasArnIsNotFound() {
        String owner = "AWS4-HMAC-SHA256 Credential=000000000103/20260215/us-east-1/kms/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String caller = "AWS4-HMAC-SHA256 Credential=000000000104/20260215/us-east-1/kms/aws4_request, "
                + "SignedHeaders=host, Signature=abc";
        String alias = "alias/shared-" + UUID.randomUUID();
        String ownerKeyArn = kmsAs(owner, "CreateKey", "{}").then().statusCode(200)
                .extract().path("KeyMetadata.Arn");
        String callerKeyArn = kmsAs(caller, "CreateKey", "{}").then().statusCode(200)
                .extract().path("KeyMetadata.Arn");
        kmsAs(owner, "CreateAlias", "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(alias, ownerKeyArn))
                .then().statusCode(200);
        kmsAs(caller, "CreateAlias", "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(alias, callerKeyArn))
                .then().statusCode(200);
        String ownerAliasArn = "arn:aws:kms:us-east-1:000000000103:" + alias;
        String callerAliasArn = "arn:aws:kms:us-east-1:000000000104:" + alias;

        kmsAs(caller, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(ownerAliasArn)).then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo("Alias " + ownerAliasArn + " is not found."));
        kmsAs(caller, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(ownerKeyArn)).then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo("Key '" + ownerKeyArn + "' does not exist"));
        kmsAs(caller, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(callerAliasArn)).then()
                .statusCode(200)
                .body("KeyMetadata.Arn", equalTo(callerKeyArn));
        kmsAs(owner, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(ownerAliasArn)).then()
                .statusCode(200)
                .body("KeyMetadata.Arn", equalTo(ownerKeyArn));

        for (String[] created : new String[][] {{owner, ownerKeyArn}, {caller, callerKeyArn}}) {
            kmsAs(created[0], "DeleteAlias", "{\"AliasName\":\"%s\"}".formatted(alias)).then().statusCode(200);
            kmsAs(created[0], "ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":7}"
                    .formatted(created[1])).then().statusCode(200);
        }
    }

    @ParameterizedTest
    @CsvSource({"ListKeys", "ListAliases"})
    void listKeysAndAliasesRejectBadMarker(String action) {
        given()
                .header("X-Amz-Target", "TrentService." + action)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Marker\":\"bad-marker\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidMarkerException"));
    }

    @Test
    void listRetirableGrantsReturnsMatchingGrantsThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"retirable-key\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.CreateGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                        {
                            "KeyId": "%s",
                            "GranteePrincipal": "arn:aws:iam::000000000000:user/grantee",
                            "RetiringPrincipal": "arn:aws:iam::000000000000:role/retirer",
                            "Operations": ["Encrypt"]
                        }
                        """.formatted(keyId))
                .when().post("/")
                .then().statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.ListRetirableGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"RetiringPrincipal\":\"arn:aws:iam::000000000000:role/retirer\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(1))
                .body("Grants[0].RetiringPrincipal", equalTo("arn:aws:iam::000000000000:role/retirer"))
                .body("Truncated", equalTo(false));
    }

    // ──────────────────────────── Phase 5: RevokeGrant ────────────────────────────

    @Test
    void createRevokeAndListGrantsRoundTripThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"revoke-round-trip\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String grantId = given()
                .header("X-Amz-Target", "TrentService.CreateGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                        {
                            "KeyId": "%s",
                            "GranteePrincipal": "arn:aws:iam::000000000000:user/grantee",
                            "Operations": ["Encrypt", "Decrypt"]
                        }
                        """.formatted(keyId))
                .when().post("/")
                .then().statusCode(200)
                .body("GrantId", notNullValue())
                .body("GrantToken", notNullValue())
                .extract().path("GrantId");

        // Grant is listed before revoke
        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(1))
                .body("Grants[0].GrantId", equalTo(grantId));

        // Revoke the grant
        given()
                .header("X-Amz-Target", "TrentService.RevokeGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"GrantId\":\"" + grantId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200);

        // Grant is gone after revoke
        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(0))
                .body("Truncated", equalTo(false));
    }

    @Test
    void createGrantWithNonObjectConstraintsReturnsValidationException() {
        // The handler previously converted any non-object Constraints (e.g. a raw string or
        // array) to null before it reached KmsService, so a malformed request was silently
        // treated as "no constraints" instead of rejected.
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"constraints-type-check\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.CreateGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                        {
                            "KeyId": "%s",
                            "GranteePrincipal": "arn:aws:iam::000000000000:user/grantee",
                            "Operations": ["Encrypt"],
                            "Constraints": "not-an-object"
                        }
                        """.formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @Test
    void createGrantRefusesAPrincipalTheModelsPatternDoesNotMatch() {
        // botocore's PrincipalIdType is ^[\w+=,.@:/-]+$: a grant names one principal, never a wildcard.
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"grantee-pattern-check\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        for (String member : List.of("GranteePrincipal", "RetiringPrincipal")) {
            String principals = "GranteePrincipal".equals(member)
                    ? "\"GranteePrincipal\": \"*\""
                    : "\"GranteePrincipal\": \"arn:aws:iam::000000000000:user/grantee\", \"RetiringPrincipal\": \"*\"";
            given()
                    .header("X-Amz-Target", "TrentService.CreateGrant")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"KeyId\": \"" + keyId + "\", " + principals + ", \"Operations\": [\"Encrypt\"]}")
                    .when().post("/")
                    .then()
                    .statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("1 validation error detected: Value '*' at '"
                            + Character.toLowerCase(member.charAt(0)) + member.substring(1)
                            + "' failed to satisfy constraint: Member must satisfy regular expression pattern: "
                            + "^[\\w+=,.@:/-]+$"));
        }
    }

    @Test
    void revokeGrantReturnsNotFoundForUnknownGrant() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"revoke-unknown-grant\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.RevokeGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"GrantId\":\"non-existent-grant-id\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void revokeGrantReturnsNotFoundForUnknownKey() {
        given()
                .header("X-Amz-Target", "TrentService.RevokeGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"non-existent-key\",\"GrantId\":\"some-grant-id\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void revokeGrantReturnsValidationForMissingRequiredFields() {
        given()
                .header("X-Amz-Target", "TrentService.RevokeGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"some-key-id\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    // ──────────────────────────── Phase 6: RetireGrant ────────────────────────────

    @Test
    void createRetireByTokenAndListGrantsRoundTripThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"retire-by-token-round-trip\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String grantToken = given()
                .header("X-Amz-Target", "TrentService.CreateGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                        {
                            "KeyId": "%s",
                            "GranteePrincipal": "arn:aws:iam::000000000000:user/grantee",
                            "Operations": ["Encrypt", "Decrypt"]
                        }
                        """.formatted(keyId))
                .when().post("/")
                .then().statusCode(200)
                .body("GrantId", notNullValue())
                .body("GrantToken", notNullValue())
                .extract().path("GrantToken");

        // Grant is listed before retire
        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(1));

        // Retire by grant token
        given()
                .header("X-Amz-Target", "TrentService.RetireGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"GrantToken\":\"" + grantToken + "\"}")
                .when().post("/")
                .then()
                .statusCode(200);

        // Grant is gone after retire
        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(0))
                .body("Truncated", equalTo(false));
    }

    @Test
    void createRetireByKeyAndGrantIdAndListGrantsRoundTripThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"retire-admin-round-trip\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String grantId = given()
                .header("X-Amz-Target", "TrentService.CreateGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                        {
                            "KeyId": "%s",
                            "GranteePrincipal": "arn:aws:iam::000000000000:user/grantee",
                            "Operations": ["Encrypt", "Decrypt"]
                        }
                        """.formatted(keyId))
                .when().post("/")
                .then().statusCode(200)
                .body("GrantId", notNullValue())
                .body("GrantToken", notNullValue())
                .extract().path("GrantId");

        // Grant is listed before retire
        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(1));

        // Administrative retire by KeyId + GrantId
        given()
                .header("X-Amz-Target", "TrentService.RetireGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\",\"GrantId\":\"" + grantId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200);

        // Grant is gone after retire
        given()
                .header("X-Amz-Target", "TrentService.ListGrants")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Grants.size()", equalTo(0))
                .body("Truncated", equalTo(false));
    }

    @Test
    void retireGrantReturnsInvalidGrantTokenForInvalidToken() {
        // As AWS refuses a grant token KMS didn't give (measured).
        given()
                .header("X-Amz-Target", "TrentService.RetireGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"GrantToken\":\"invalid-token-value\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidGrantTokenException"))
                .body("$", not(hasKey("message")));
    }

    @Test
    void retireGrantReturnsValidationForMissingAllIdentifiers() {
        given()
                .header("X-Amz-Target", "TrentService.RetireGrant")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @ParameterizedTest
    @CsvSource({
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, EncryptionAlgorithms, SYMMETRIC_DEFAULT",
            "RSA_2048, ENCRYPT_DECRYPT, EncryptionAlgorithms, 'RSAES_OAEP_SHA_1,RSAES_OAEP_SHA_256'",
            "RSA_2048, SIGN_VERIFY, SigningAlgorithms, 'RSASSA_PKCS1_V1_5_SHA_256,RSASSA_PKCS1_V1_5_SHA_384,RSASSA_PKCS1_V1_5_SHA_512,RSASSA_PSS_SHA_256,RSASSA_PSS_SHA_384,RSASSA_PSS_SHA_512'",
            "RSA_3072, ENCRYPT_DECRYPT, EncryptionAlgorithms, 'RSAES_OAEP_SHA_1,RSAES_OAEP_SHA_256'",
            "RSA_3072, SIGN_VERIFY, SigningAlgorithms, 'RSASSA_PKCS1_V1_5_SHA_256,RSASSA_PKCS1_V1_5_SHA_384,RSASSA_PKCS1_V1_5_SHA_512,RSASSA_PSS_SHA_256,RSASSA_PSS_SHA_384,RSASSA_PSS_SHA_512'",
            "RSA_4096, ENCRYPT_DECRYPT, EncryptionAlgorithms, 'RSAES_OAEP_SHA_1,RSAES_OAEP_SHA_256'",
            "RSA_4096, SIGN_VERIFY, SigningAlgorithms, 'RSASSA_PKCS1_V1_5_SHA_256,RSASSA_PKCS1_V1_5_SHA_384,RSASSA_PKCS1_V1_5_SHA_512,RSASSA_PSS_SHA_256,RSASSA_PSS_SHA_384,RSASSA_PSS_SHA_512'",
            "ECC_NIST_P256, SIGN_VERIFY, SigningAlgorithms, ECDSA_SHA_256",
            "ECC_NIST_P384, SIGN_VERIFY, SigningAlgorithms, ECDSA_SHA_384",
            "ECC_NIST_P521, SIGN_VERIFY, SigningAlgorithms, ECDSA_SHA_512",
            "ECC_SECG_P256K1, SIGN_VERIFY, SigningAlgorithms, ECDSA_SHA_256",
            "ML_DSA_44, SIGN_VERIFY, SigningAlgorithms, ML_DSA_SHAKE_256",
            "ML_DSA_65, SIGN_VERIFY, SigningAlgorithms, ML_DSA_SHAKE_256",
            "ML_DSA_87, SIGN_VERIFY, SigningAlgorithms, ML_DSA_SHAKE_256",
            "ML_KEM_512, ENCAPSULATE_DECAPSULATE, EncapsulationAlgorithms, ML_KEM",
            "ML_KEM_768, ENCAPSULATE_DECAPSULATE, EncapsulationAlgorithms, ML_KEM",
            "ML_KEM_1024, ENCAPSULATE_DECAPSULATE, EncapsulationAlgorithms, ML_KEM",
            "HMAC_224, GENERATE_VERIFY_MAC, MacAlgorithms, HMAC_SHA_224",
            "HMAC_256, GENERATE_VERIFY_MAC, MacAlgorithms, HMAC_SHA_256",
            "HMAC_384, GENERATE_VERIFY_MAC, MacAlgorithms, HMAC_SHA_384",
            "HMAC_512, GENERATE_VERIFY_MAC, MacAlgorithms, HMAC_SHA_512"
    })
    void createKeyWithAllImplementedCombinations(String keySpec, String keyUsage, String algorithmField, String expectedAlgorithms) {
        List<String> expectedList = List.of(expectedAlgorithms.split(","));
        given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                {
                    "Description": "test key",
                    "KeyUsage": "%s",
                    "CustomerMasterKeySpec": "%s"
                }
                """.formatted(keyUsage, keySpec))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.%s".formatted(algorithmField), equalTo(expectedList));
    }

    @ParameterizedTest
    @CsvSource({
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, 200",
            "SYMMETRIC_DEFAULT, SIGN_VERIFY, 400",
            "SYMMETRIC_DEFAULT, GENERATE_VERIFY_MAC, 400",
            "SYMMETRIC_DEFAULT, KEY_AGREEMENT, 400",

            "RSA_2048, ENCRYPT_DECRYPT, 200",
            "RSA_2048, SIGN_VERIFY, 200",
            "RSA_2048, GENERATE_VERIFY_MAC, 400",
            "RSA_2048, KEY_AGREEMENT, 400",

            "RSA_3072, ENCRYPT_DECRYPT, 200",
            "RSA_3072, SIGN_VERIFY, 200",
            "RSA_3072, GENERATE_VERIFY_MAC, 400",
            "RSA_3072, KEY_AGREEMENT, 400",

            "RSA_4096, ENCRYPT_DECRYPT, 200",
            "RSA_4096, SIGN_VERIFY, 200",
            "RSA_4096, GENERATE_VERIFY_MAC, 400",
            "RSA_4096, KEY_AGREEMENT, 400",

            "ECC_NIST_P256, ENCRYPT_DECRYPT, 400",
            "ECC_NIST_P256, SIGN_VERIFY, 200",
            "ECC_NIST_P256, GENERATE_VERIFY_MAC, 400",
            "ECC_NIST_P256, KEY_AGREEMENT, 200",

            "ECC_NIST_P384, ENCRYPT_DECRYPT, 400",
            "ECC_NIST_P384, SIGN_VERIFY, 200",
            "ECC_NIST_P384, GENERATE_VERIFY_MAC, 400",
            "ECC_NIST_P384, KEY_AGREEMENT, 200",

            "ECC_NIST_P521, ENCRYPT_DECRYPT, 400",
            "ECC_NIST_P521, SIGN_VERIFY, 200",
            "ECC_NIST_P521, GENERATE_VERIFY_MAC, 400",
            "ECC_NIST_P521, KEY_AGREEMENT, 200",

            "ECC_NIST_EDWARDS25519, ENCRYPT_DECRYPT, 400",
            "ECC_NIST_EDWARDS25519, SIGN_VERIFY, 200",
            "ECC_NIST_EDWARDS25519, GENERATE_VERIFY_MAC, 400",
            "ECC_NIST_EDWARDS25519, KEY_AGREEMENT, 400",

            "ECC_SECG_P256K1, ENCRYPT_DECRYPT, 400",
            "ECC_SECG_P256K1, SIGN_VERIFY, 200",
            "ECC_SECG_P256K1, GENERATE_VERIFY_MAC, 400",
            "ECC_SECG_P256K1, KEY_AGREEMENT, 400",

            "HMAC_224, ENCRYPT_DECRYPT, 400",
            "HMAC_224, SIGN_VERIFY, 400",
            "HMAC_224, GENERATE_VERIFY_MAC, 200",
            "HMAC_224, KEY_AGREEMENT, 400",

            "HMAC_256, ENCRYPT_DECRYPT, 400",
            "HMAC_256, SIGN_VERIFY, 400",
            "HMAC_256, GENERATE_VERIFY_MAC, 200",
            "HMAC_256, KEY_AGREEMENT, 400",

            "HMAC_384, ENCRYPT_DECRYPT, 400",
            "HMAC_384, SIGN_VERIFY, 400",
            "HMAC_384, GENERATE_VERIFY_MAC, 200",
            "HMAC_384, KEY_AGREEMENT, 400",

            "HMAC_512, ENCRYPT_DECRYPT, 400",
            "HMAC_512, SIGN_VERIFY, 400",
            "HMAC_512, GENERATE_VERIFY_MAC, 200",
            "HMAC_512, KEY_AGREEMENT, 400",

            "SM2, ENCRYPT_DECRYPT, 400", // Not implemented
            "SM2, SIGN_VERIFY, 400",
            "SM2, GENERATE_VERIFY_MAC, 400",
            "SM2, KEY_AGREEMENT, 400",

            "ML_DSA_44, ENCRYPT_DECRYPT, 400", // Not implemented
            "ML_DSA_44, SIGN_VERIFY, 200",
            "ML_DSA_44, GENERATE_VERIFY_MAC, 400",
            "ML_DSA_44, KEY_AGREEMENT, 400",

            "ML_DSA_65, ENCRYPT_DECRYPT, 400",
            "ML_DSA_65, SIGN_VERIFY, 200",
            "ML_DSA_65, GENERATE_VERIFY_MAC, 400",
            "ML_DSA_65, KEY_AGREEMENT, 400",

            "ML_DSA_87, ENCRYPT_DECRYPT, 400",
            "ML_DSA_87, SIGN_VERIFY, 200",
            "ML_DSA_87, GENERATE_VERIFY_MAC, 400",
            "ML_DSA_87, KEY_AGREEMENT, 400",
            "ML_DSA_87, ENCAPSULATE_DECAPSULATE, 400",

            "ML_KEM_768, ENCRYPT_DECRYPT, 400",
            "ML_KEM_768, SIGN_VERIFY, 400",
            "ML_KEM_768, GENERATE_VERIFY_MAC, 400",
            "ML_KEM_768, KEY_AGREEMENT, 400",
            "ML_KEM_768, ENCAPSULATE_DECAPSULATE, 200"
    })
    void createKeyWithCombinations(String keySpec, String keyUsage, int expectedStatusCode) {
        given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                {
                    "Description": "test key",
                    "KeyUsage": "%s",
                    "KeySpec": "%s"
                }
                """.formatted(keyUsage, keySpec))
                .when()
                .post("/")
                .then()
                .statusCode(expectedStatusCode);
    }

    @ParameterizedTest
    @CsvSource({
            "SYMMETRIC_DEFAULT, SIGN_VERIFY",
            "RSA_2048, KEY_AGREEMENT",
            "ECC_NIST_P256, ENCRYPT_DECRYPT",
            "ECC_NIST_EDWARDS25519, ENCRYPT_DECRYPT",
            "ECC_NIST_EDWARDS25519, KEY_AGREEMENT",
            "ECC_SECG_P256K1, KEY_AGREEMENT"
    })
    void createKeyRejectsIncompatibleKeyUsage(String keySpec, String keyUsage) {
        given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"%s\",\"KeySpec\":\"%s\"}".formatted(keyUsage, keySpec))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(
                        "KeyUsage " + keyUsage + " is not compatible with KeySpec " + keySpec + "."));
    }

    /**
     * AWS accepts KEY_AGREEMENT for NIST-standard ECC key specs at CreateKey, as DeriveSharedSecret
     * needs; this guards against an over-broad tightening.
     */
    @Test
    void createKeyAllowsKeyAgreementForNistEccSpecs() {
        given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"KEY_AGREEMENT\",\"KeySpec\":\"ECC_NIST_P256\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.KeyUsage", equalTo("KEY_AGREEMENT"))
                .body("KeyMetadata.KeySpec", equalTo("ECC_NIST_P256"));
    }

    @Test
    void createSm2KeyReportsRegionUnsupportedOperation() {
        given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"SIGN_VERIFY\",\"KeySpec\":\"SM2\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("UnsupportedOperationException"))
                .body("message", equalTo("KeySpec SM2 is not supported in this Region"));
    }

    // ── Issue #1528 — ListKeyPolicies ────────────────────────────────────────

    @Test
    void listKeyPoliciesReturnsDefaultPolicyThroughJsonHandler() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"list-key-policies\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.ListKeyPolicies")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("PolicyNames.size()", equalTo(1))
                .body("PolicyNames[0]", equalTo("default"))
                .body("Truncated", equalTo(false))
                // Truncated is always false, so NextMarker must be absent rather than null.
                .body("$", not(hasKey("NextMarker")));
    }

    @Test
    void listKeyPoliciesIgnoresLimitAndMarker() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"list-key-policies-paging\"}")
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .extract()
                .path("KeyMetadata.KeyId");

        // A single policy name cannot be paginated, and ListKeyPolicies does not declare
        // InvalidMarkerException, so both parameters are accepted without error.
        given()
                .header("X-Amz-Target", "TrentService.ListKeyPolicies")
                .contentType(KMS_CONTENT_TYPE)
                .body("""
                    {"KeyId":"%s","Limit":1,"Marker":"anything"}
                    """.formatted(keyId))
                .when()
                .post("/")
                .then()
                .statusCode(200)
                .body("PolicyNames[0]", equalTo("default"))
                .body("Truncated", equalTo(false));
    }

    @Test
    void listKeyPoliciesReturnsNotFoundForUnknownKey() {
        // Asserting the error type only. Floci returns 404 where real KMS uses 400 for
        // NotFoundException, a pre-existing service-wide deviation that is not this change's to fix.
        given()
                .header("X-Amz-Target", "TrentService.ListKeyPolicies")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"non-existent-id\"}")
                .when()
                .post("/")
                .then()
                .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void updateAliasRoundTripThroughJsonHandler() {
        String keyId1 = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String keyId2 = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.CreateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/update-alias-test\",\"TargetKeyId\":\"" + keyId1 + "\"}")
                .when().post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.UpdateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/update-alias-test\",\"TargetKeyId\":\"" + keyId2 + "\"}")
                .when().post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId2 + "\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Aliases.find { it.AliasName == 'alias/update-alias-test' }.TargetKeyId", equalTo(keyId2));
    }

    /**
     * A key's 51st alias is refused on the wire with LimitExceededException, the error botocore's model gives
     * CreateAlias, as the developer guide's quota of 50 "Aliases per KMS key" says.
     */
    @Test
    void createAliasBeyondTheKeysQuotaIsLimitExceeded() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");
        String prefix = "alias/quota-" + UUID.randomUUID() + "-";
        for (int i = 0; i < 50; i++) {
            given()
                    .header("X-Amz-Target", "TrentService.CreateAlias")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"AliasName\":\"" + prefix + i + "\",\"TargetKeyId\":\"" + keyId + "\"}")
                    .when().post("/")
                    .then()
                    .statusCode(200);
        }

        given()
                .header("X-Amz-Target", "TrentService.CreateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"" + prefix + "50\",\"TargetKeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("LimitExceededException"))
                .body("message", equalTo("The request was rejected because a length constraint or quota was "
                        + "exceeded. For more information, see Quotas in the AWS Key Management Service Developer "
                        + "Guide."));
    }

    @Test
    void updateAliasReturnsNotFoundForUnknownAlias() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.UpdateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/non-existent\",\"TargetKeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void updateAliasReturnsNotFoundForUnknownTargetKey() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.CreateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/update-alias-missing-target\",\"TargetKeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.UpdateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/update-alias-missing-target\",\"TargetKeyId\":\"non-existent-key\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void updateAliasReturnsInvalidStateForPendingDeletionTarget() {
        String keyId1 = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String keyId2 = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.ScheduleKeyDeletion")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId2 + "\",\"PendingWindowInDays\":7}")
                .when().post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.CreateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/update-alias-pending-deletion\",\"TargetKeyId\":\"" + keyId1 + "\"}")
                .when().post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.UpdateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/update-alias-pending-deletion\",\"TargetKeyId\":\"" + keyId2 + "\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"));
    }

    @Test
    void updateAliasReturnsValidationForIncompatibleKeyUsage() {
        String symmetricKeyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String hmacKeyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"GENERATE_VERIFY_MAC\",\"KeySpec\":\"HMAC_256\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.CreateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/update-alias-incompatible-usage\",\"TargetKeyId\":\"" + symmetricKeyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "TrentService.UpdateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\":\"alias/update-alias-incompatible-usage\",\"TargetKeyId\":\"" + hmacKeyId + "\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    /**
     * Ed25519 keys, checked against what real AWS KMS returns for the same calls.
     *
     * <p>ED25519_SHA_512 takes MessageType RAW and ED25519_PH_SHA_512 takes DIGEST. Real KMS
     * rejects the other pairing, and rejects any other signing algorithm for the key spec. Note
     * that ED25519_PH_SHA_512 pre-hashes the bytes it is given rather than signing them as a
     * digest, so the two algorithms produce different signatures over the same input.
     */
    @Test
    void ed25519KeyIsAnEd25519KeyAndSignsWithBothAlgorithms() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"SIGN_VERIFY\",\"KeySpec\":\"ECC_NIST_EDWARDS25519\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.KeySpec", equalTo("ECC_NIST_EDWARDS25519"))
                .body("KeyMetadata.SigningAlgorithms", equalTo(List.of("ED25519_SHA_512", "ED25519_PH_SHA_512")))
                .extract().path("KeyMetadata.KeyId");

        // Real AWS returns a 44 byte SubjectPublicKeyInfo carrying a 32 byte Ed25519 point.
        // A NIST P-521 key, which this used to be, is far larger.
        String publicKey = given()
                .header("X-Amz-Target", "TrentService.GetPublicKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("PublicKey");
        assertEquals(44, Base64.getDecoder().decode(publicKey).length);

        // ED25519_PH_SHA_512 takes one SHA-512 digest, so the two algorithms are given
        // different payloads here the way a caller would send them.
        byte[] raw = "message".getBytes(StandardCharsets.UTF_8);
        String message = Base64.getEncoder().encodeToString(raw);
        String digest = Base64.getEncoder().encodeToString(sha512(raw));
        for (String[] pair : List.of(new String[]{"ED25519_SHA_512", "RAW", message},
                new String[]{"ED25519_PH_SHA_512", "DIGEST", digest})) {
            String signature = given()
                    .header("X-Amz-Target", "TrentService.Sign")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"KeyId\":\"%s\",\"Message\":\"%s\",\"MessageType\":\"%s\",\"SigningAlgorithm\":\"%s\"}"
                            .formatted(keyId, pair[2], pair[1], pair[0]))
                    .when().post("/")
                    .then().statusCode(200)
                    .body("SigningAlgorithm", equalTo(pair[0]))
                    .extract().path("Signature");
            assertEquals(64, Base64.getDecoder().decode(signature).length);

            given()
                    .header("X-Amz-Target", "TrentService.Verify")
                    .contentType(KMS_CONTENT_TYPE)
                    .body("{\"KeyId\":\"%s\",\"Message\":\"%s\",\"MessageType\":\"%s\",\"Signature\":\"%s\",\"SigningAlgorithm\":\"%s\"}"
                            .formatted(keyId, pair[2], pair[1], signature, pair[0]))
                    .when().post("/")
                    .then().statusCode(200)
                    .body("SignatureValid", equalTo(true));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "ML_DSA_44, 1334, 2420",
            "ML_DSA_65, 1974, 3309",
            "ML_DSA_87, 2614, 4627"
    })
    void mlDsaKeysCreateSignAndVerify(String keySpec, int publicKeyBytes, int signatureBytes) {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"SIGN_VERIFY\",\"KeySpec\":\"%s\"}".formatted(keySpec))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.KeySpec", equalTo(keySpec))
                .body("KeyMetadata.SigningAlgorithms", equalTo(List.of("ML_DSA_SHAKE_256")))
                .extract().path("KeyMetadata.KeyId");

        String publicKey = given()
                .header("X-Amz-Target", "TrentService.GetPublicKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("KeySpec", equalTo(keySpec))
                .body("SigningAlgorithms", equalTo(List.of("ML_DSA_SHAKE_256")))
                .extract().path("PublicKey");
        assertEquals(publicKeyBytes, Base64.getDecoder().decode(publicKey).length);

        String message = Base64.getEncoder().encodeToString("message".getBytes(StandardCharsets.UTF_8));
        String signature = given()
                .header("X-Amz-Target", "TrentService.Sign")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"%s\",\"SigningAlgorithm\":\"ML_DSA_SHAKE_256\"}"
                        .formatted(keyId, message))
                .when().post("/")
                .then().statusCode(200)
                .extract().path("Signature");
        assertEquals(signatureBytes, Base64.getDecoder().decode(signature).length);

        given()
                .header("X-Amz-Target", "TrentService.Verify")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"%s\",\"Signature\":\"%s\",\"SigningAlgorithm\":\"ML_DSA_SHAKE_256\"}"
                        .formatted(keyId, message, signature))
                .when().post("/")
                .then().statusCode(200)
                .body("SignatureValid", equalTo(true));
    }

    @Test
    void mlDsaRejectsDigestMessageType() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"SIGN_VERIFY\",\"KeySpec\":\"ML_DSA_44\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.Sign")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"MessageType\":\"DIGEST\",\"SigningAlgorithm\":\"ML_DSA_SHAKE_256\"}"
                        .formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Message type DIGEST is incompatible with key spec ML_DSA_44."));
    }

    @ParameterizedTest
    @CsvSource({
            "ED25519_SHA_512, DIGEST, ValidationException, Message type DIGEST is incompatible with algorithm ED25519_SHA_512.",
            "ED25519_PH_SHA_512, RAW, ValidationException, Message type RAW is incompatible with algorithm ED25519_PH_SHA_512.",
            "ECDSA_SHA_512, RAW, InvalidKeyUsageException, Algorithm ECDSA_SHA_512 is incompatible with key spec ECC_NIST_EDWARDS25519."
    })
    void ed25519RejectsTheCombinationsRealKmsRejects(String algorithm, String messageType, String error, String expectedMessage) {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"SIGN_VERIFY\",\"KeySpec\":\"ECC_NIST_EDWARDS25519\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.Sign")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"MessageType\":\"%s\",\"SigningAlgorithm\":\"%s\"}"
                        .formatted(keyId, messageType, algorithm))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo(error))
                .body("message", equalTo(expectedMessage));
    }

    /**
     * Real KMS checks that a DIGEST for ED25519_PH_SHA_512 is exactly one SHA-512 digest, on
     * Sign and on Verify alike, and answers a wrong length with a ValidationException.
     */
    @ParameterizedTest
    @CsvSource({"TrentService.Sign", "TrentService.Verify"})
    void ed25519PrehashRejectsADigestOfTheWrongLength(String target) {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"SIGN_VERIFY\",\"KeySpec\":\"ECC_NIST_EDWARDS25519\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        String tooShort = Base64.getEncoder().encodeToString("not a sha-512 digest".getBytes(StandardCharsets.UTF_8));
        String signature = Base64.getEncoder().encodeToString(new byte[64]);
        given()
                .header("X-Amz-Target", target)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"%s\",\"MessageType\":\"DIGEST\",\"Signature\":\"%s\",\"SigningAlgorithm\":\"ED25519_PH_SHA_512\"}"
                        .formatted(keyId, tooShort, signature))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Digest is invalid length for algorithm ED25519_PH_SHA_512."));
    }

    @ParameterizedTest
    @CsvSource({
            "HMAC_256, GENERATE_VERIFY_MAC, Sign",
            "HMAC_256, GENERATE_VERIFY_MAC, Verify",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, Sign",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, Verify",
            "RSA_2048, ENCRYPT_DECRYPT, Sign",
            "RSA_2048, ENCRYPT_DECRYPT, Verify",
            "ECC_NIST_P256, KEY_AGREEMENT, Sign",
            "ECC_NIST_P256, KEY_AGREEMENT, Verify",
    })
    void signAndVerifyRejectKeysWhoseUsageIsNotSignVerify(String keySpec, String keyUsage, String operation) {
        String keyArn = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"%s\",\"KeySpec\":\"%s\"}".formatted(keyUsage, keySpec))
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.Arn");

        String signature = Base64.getEncoder().encodeToString(new byte[64]);
        given()
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"MessageType\":\"RAW\",\"Signature\":\"%s\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"}"
                        .formatted(keyArn, signature))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo(keyArn + " key usage is " + keyUsage + " which is not valid for " + operation + "."));
    }

    @Test
    void signRejectsAnUnknownSigningAlgorithmBeforeLookingUpTheKey() {
        given()
                .header("X-Amz-Target", "TrentService.Sign")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"00000000-0000-0000-0000-000000000000\",\"Message\":\"bWVzc2FnZQ==\",\"SigningAlgorithm\":\"FOO\"}")
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value 'FOO' at 'signingAlgorithm' failed to "
                        + "satisfy constraint: Member must satisfy enum value set: [RSASSA_PSS_SHA_256, "
                        + "RSASSA_PSS_SHA_384, RSASSA_PSS_SHA_512, RSASSA_PKCS1_V1_5_SHA_256, RSASSA_PKCS1_V1_5_SHA_384, "
                        + "RSASSA_PKCS1_V1_5_SHA_512, ECDSA_SHA_256, ECDSA_SHA_384, ECDSA_SHA_512, ED25519_SHA_512, "
                        + "ED25519_PH_SHA_512, SM2DSA, ML_DSA_SHAKE_256]"));
    }

    @ParameterizedTest
    @CsvSource({"Sign", "Verify"})
    void signAndVerifyRequireASigningAlgorithm(String operation) {
        String keyArn = createKeyArn("RSA_2048", "SIGN_VERIFY");

        given()
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"Signature\":\"%s\"}"
                        .formatted(keyArn, Base64.getEncoder().encodeToString(new byte[64])))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value null at 'signingAlgorithm' failed to "
                        + "satisfy constraint: Member must not be null"));
    }

    /** SYMMETRIC_DEFAULT is not in the modeled enum, yet KMS answers it with the key spec error. */
    @ParameterizedTest
    @CsvSource({
            "RSA_2048, ECDSA_SHA_256, Sign",
            "RSA_2048, ECDSA_SHA_256, Verify",
            "RSA_2048, SYMMETRIC_DEFAULT, Sign",
            "ECC_NIST_P256, ECDSA_SHA_384, Sign",
            "ECC_NIST_P256, ECDSA_SHA_384, Verify",
            "ECC_NIST_P256, RSASSA_PSS_SHA_256, Sign",
            "ECC_NIST_P256, ED25519_PH_SHA_512, Sign",
    })
    void signAndVerifyRejectAnAlgorithmTheKeySpecDoesNotSupport(String keySpec, String algorithm, String operation) {
        String keyArn = createKeyArn(keySpec, "SIGN_VERIFY");

        given()
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"Signature\":\"%s\",\"SigningAlgorithm\":\"%s\"}"
                        .formatted(keyArn, Base64.getEncoder().encodeToString(new byte[64]), algorithm))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo("Algorithm " + algorithm + " is incompatible with key spec " + keySpec + "."));
    }

    @Test
    void signRejectsAnEncryptionAlgorithmAsASigningAlgorithm() {
        String keyArn = createKeyArn("RSA_2048", "SIGN_VERIFY");

        given()
                .header("X-Amz-Target", "TrentService.Sign")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"SigningAlgorithm\":\"RSAES_OAEP_SHA_256\"}"
                        .formatted(keyArn))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", startsWith("1 validation error detected: Value 'RSAES_OAEP_SHA_256' at 'signingAlgorithm'"));
    }

    @ParameterizedTest
    @CsvSource({
            "ECC_NIST_P256, ECDSA_SHA_256, 20, Sign",
            "ECC_NIST_P256, ECDSA_SHA_256, 48, Sign",
            "ECC_NIST_P256, ECDSA_SHA_256, 20, Verify",
            "RSA_2048, RSASSA_PKCS1_V1_5_SHA_256, 20, Sign",
            "RSA_2048, RSASSA_PSS_SHA_256, 20, Sign",
            "RSA_2048, RSASSA_PSS_SHA_384, 32, Sign",
            "RSA_2048, RSASSA_PKCS1_V1_5_SHA_384, 64, Sign",
            "RSA_2048, RSASSA_PSS_SHA_256, 20, Verify",
    })
    void signAndVerifyRejectADigestOfTheWrongLength(String keySpec, String algorithm, int digestBytes,
                                                    String operation) {
        String keyArn = createKeyArn(keySpec, "SIGN_VERIFY");

        given()
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"%s\",\"MessageType\":\"DIGEST\",\"Signature\":\"%s\",\"SigningAlgorithm\":\"%s\"}"
                        .formatted(keyArn, Base64.getEncoder().encodeToString(new byte[digestBytes]),
                                Base64.getEncoder().encodeToString(new byte[64]), algorithm))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Digest is invalid length for algorithm " + algorithm + "."));
    }

    @Test
    void signChecksTheKeySpecBeforeTheDigestLength() {
        String keyArn = createKeyArn("ECC_NIST_P256", "SIGN_VERIFY");

        given()
                .header("X-Amz-Target", "TrentService.Sign")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Message\":\"%s\",\"MessageType\":\"DIGEST\",\"SigningAlgorithm\":\"ECDSA_SHA_384\"}"
                        .formatted(keyArn, Base64.getEncoder().encodeToString(new byte[20])))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo("Algorithm ECDSA_SHA_384 is incompatible with key spec ECC_NIST_P256."));
    }

    /** The key state is checked before the algorithm. */
    @ParameterizedTest
    @CsvSource({
            "RSA_2048, SIGN_VERIFY, Sign, RSASSA_PSS_SHA_256",
            "RSA_2048, SIGN_VERIFY, Verify, RSASSA_PSS_SHA_256",
            "RSA_2048, SIGN_VERIFY, Sign, ECDSA_SHA_256",
            "HMAC_256, GENERATE_VERIFY_MAC, GenerateMac, HMAC_SHA_256",
            "HMAC_256, GENERATE_VERIFY_MAC, VerifyMac, HMAC_SHA_256",
            "HMAC_256, GENERATE_VERIFY_MAC, GenerateMac, HMAC_SHA_512",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, Encrypt, SYMMETRIC_DEFAULT",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, GenerateDataKey, SYMMETRIC_DEFAULT",
            "RSA_2048, ENCRYPT_DECRYPT, Encrypt, RSAES_OAEP_SHA_256",
            "RSA_2048, ENCRYPT_DECRYPT, Decrypt, RSAES_OAEP_SHA_256",
    })
    void cryptoOperationsRejectADisabledKey(String keySpec, String keyUsage, String operation, String algorithm) {
        String keyArn = createKeyArn(keySpec, keyUsage);
        callKms("DisableKey", "{\"KeyId\":\"%s\"}".formatted(keyArn)).then().statusCode(200);

        callKms(operation, cryptoRequest(operation, keyArn, algorithm))
                .then()
                .statusCode(400)
                .body("__type", equalTo("DisabledException"))
                .body("message", equalTo(keyArn + " is disabled."));
    }

    /** The key state is checked before the algorithm. */
    @ParameterizedTest
    @CsvSource({
            "ECC_NIST_P256, SIGN_VERIFY, Sign, ECDSA_SHA_256",
            "ECC_NIST_P256, SIGN_VERIFY, Verify, ECDSA_SHA_256",
            "ECC_NIST_P256, SIGN_VERIFY, Sign, ECDSA_SHA_384",
            "HMAC_256, GENERATE_VERIFY_MAC, GenerateMac, HMAC_SHA_256",
            "HMAC_256, GENERATE_VERIFY_MAC, VerifyMac, HMAC_SHA_256",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, Encrypt, SYMMETRIC_DEFAULT",
    })
    void cryptoOperationsRejectAKeyPendingDeletion(String keySpec, String keyUsage, String operation,
                                                   String algorithm) {
        String keyArn = createKeyArn(keySpec, keyUsage);
        callKms("ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":7}".formatted(keyArn))
                .then().statusCode(200);

        callKms(operation, cryptoRequest(operation, keyArn, algorithm))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo(keyArn + " is pending deletion."));
    }

    @ParameterizedTest
    @CsvSource({
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, Encrypt, SYMMETRIC_DEFAULT",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, GenerateDataKey, SYMMETRIC_DEFAULT",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, GenerateDataKeyWithoutPlaintext, SYMMETRIC_DEFAULT",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, EnableKey, SYMMETRIC_DEFAULT",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, DisableKey, SYMMETRIC_DEFAULT",
            "HMAC_256, GENERATE_VERIFY_MAC, GenerateMac, HMAC_SHA_256",
            "HMAC_256, GENERATE_VERIFY_MAC, VerifyMac, HMAC_SHA_256",
            "HMAC_256, GENERATE_VERIFY_MAC, GenerateMac, HMAC_SHA_512",
    })
    void operationsRejectAKeyPendingImport(String keySpec, String keyUsage, String operation, String algorithm) {
        String keyArn = callKms("CreateKey", "{\"Origin\":\"EXTERNAL\",\"KeySpec\":\"%s\",\"KeyUsage\":\"%s\"}"
                .formatted(keySpec, keyUsage)).then().statusCode(200).extract().path("KeyMetadata.Arn");

        callKms(operation, cryptoRequest(operation, keyArn, algorithm))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo(keyArn + " is pending import."));
    }

    @ParameterizedTest
    @CsvSource({
            "RSA_2048, ENCRYPT_DECRYPT, AWS_KMS",
            "RSA_2048, SIGN_VERIFY, AWS_KMS",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, EXTERNAL",
    })
    void decryptRejectsAKeyIdThatDidNotEncryptTheCiphertext(String keySpec, String keyUsage, String origin) {
        String sourceArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String otherArn = callKms("CreateKey", "{\"Origin\":\"%s\",\"KeySpec\":\"%s\",\"KeyUsage\":\"%s\"}"
                .formatted(origin, keySpec, keyUsage)).then().statusCode(200).extract().path("KeyMetadata.Arn");
        String ciphertext = callKms("Encrypt", "{\"KeyId\":\"%s\",\"Plaintext\":\"aGVsbG8=\"}".formatted(sourceArn))
                .then().statusCode(200).extract().path("CiphertextBlob");

        callKms("Decrypt", "{\"CiphertextBlob\":\"%s\",\"KeyId\":\"%s\"}".formatted(ciphertext, otherArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("IncorrectKeyException"))
                .body("message", equalTo("The key ID in the request does not identify a CMK that can perform this operation."));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GenerateDataKey|\"KeySpec\":\"FOO\"|Value 'FOO"
                    + KEY_SPEC_REFUSED,
            "GenerateDataKey|\"KeySpec\":\"RSA_2048\"|Value 'RSA_2048"
                    + KEY_SPEC_REFUSED,
            "GenerateDataKeyWithoutPlaintext|\"KeySpec\":\"FOO\"|Value 'FOO"
                    + KEY_SPEC_REFUSED,
            "GenerateDataKey|\"NumberOfBytes\":0|Value '0' at 'numberOfBytes' failed to satisfy constraint: Member must have value greater than or equal to 1",
            "GenerateDataKey|\"NumberOfBytes\":1025|Value '1025' at 'numberOfBytes' failed to satisfy constraint: Member must have value less than or equal to 1024",
    })
    void generateDataKeyValidatesItsInputBeforeLookingUpTheKey(String operation, String member, String error) {
        callKms(operation, "{\"KeyId\":\"00000000-0000-0000-0000-000000000000\",%s}".formatted(member))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: " + error));
    }

    @ParameterizedTest
    @CsvSource({
            "\"KeySpec\":\"AES_128\", 16",
            "\"KeySpec\":\"AES_256\", 32",
            "\"NumberOfBytes\":7, 7",
    })
    void generateDataKeyReturnsAPlaintextOfTheRequestedLength(String member, int length) {
        String plaintext = callKms("GenerateDataKey", "{\"KeyId\":\"%s\",%s}"
                .formatted(createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT"), member))
                .then().statusCode(200).extract().path("Plaintext");

        assertEquals(length, Base64.getDecoder().decode(plaintext).length);
    }

    @ParameterizedTest
    @CsvSource({"GenerateDataKey", "GenerateDataKeyWithoutPlaintext"})
    void generateDataKeyRejectsAnAsymmetricKey(String operation) {
        callKms(operation, "{\"KeyId\":\"%s\",\"KeySpec\":\"AES_256\"}".formatted(createKeyArn("RSA_2048", "ENCRYPT_DECRYPT")))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo("You cannot generate a data key with an asymmetric CMK"));
    }

    @ParameterizedTest
    @CsvSource({"GenerateDataKey", "GenerateDataKeyWithoutPlaintext"})
    void generateDataKeyNamesItsOperationInTheKeyUsageError(String operation) {
        String keyArn = createKeyArn("ECC_NIST_P256", "SIGN_VERIFY");

        callKms(operation, "{\"KeyId\":\"%s\",\"KeySpec\":\"AES_256\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo(keyArn + " key usage is SIGN_VERIFY which is not valid for " + operation + "."));
    }

    @Test
    void generateDataKeyChecksTheKeyStateBeforeTheKeySpec() {
        String keyArn = createKeyArn("RSA_2048", "ENCRYPT_DECRYPT");
        callKms("DisableKey", "{\"KeyId\":\"%s\"}".formatted(keyArn)).then().statusCode(200);

        callKms("GenerateDataKey", "{\"KeyId\":\"%s\",\"KeySpec\":\"AES_256\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("DisabledException"))
                .body("message", equalTo(keyArn + " is disabled."));
    }

    /** The key usage and the key state are checked after this. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GenerateDataKey|SYMMETRIC_DEFAULT|ENCRYPT_DECRYPT|",
            "GenerateDataKey|SYMMETRIC_DEFAULT|ENCRYPT_DECRYPT|,\"KeySpec\":\"AES_256\",\"NumberOfBytes\":32",
            "GenerateDataKeyWithoutPlaintext|SYMMETRIC_DEFAULT|ENCRYPT_DECRYPT|",
            "GenerateDataKey|RSA_2048|SIGN_VERIFY|",
            "GenerateDataKey|HMAC_256|GENERATE_VERIFY_MAC|",
    })
    void generateDataKeyNeedsEitherKeySpecOrNumberOfBytes(String operation, String keySpec, String keyUsage,
                                                          String members) {
        String keyArn = createKeyArn(keySpec, keyUsage);
        callKms("DisableKey", "{\"KeyId\":\"%s\"}".formatted(keyArn)).then().statusCode(200);

        callKms(operation, "{\"KeyId\":\"%s\"%s}".formatted(keyArn, members == null ? "" : members))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Please specify either number of bytes or key spec."));
    }

    @ParameterizedTest
    @CsvSource({"RSA_2048", "RSA_4096", "ECC_NIST_P256", "ECC_NIST_P521", "ECC_SECG_P256K1", "ECC_NIST_EDWARDS25519",
            "ML_KEM_768"})
    void generateDataKeyPairEncryptsItsPrivateKeyUnderTheKmsKey(String keyPairSpec) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");

        JsonPath pair = callKms("GenerateDataKeyPair",
                "{\"KeyId\":\"%s\",\"KeyPairSpec\":\"%s\",\"EncryptionContext\":{\"purpose\":\"test\"}}"
                        .formatted(keyArn, keyPairSpec))
                .then()
                .statusCode(200)
                .body("KeyId", equalTo(keyArn))
                .body("KeyPairSpec", equalTo(keyPairSpec))
                .body("PublicKey", notNullValue())
                .extract().jsonPath();

        String plaintext = callKms("Decrypt",
                "{\"CiphertextBlob\":\"%s\",\"EncryptionContext\":{\"purpose\":\"test\"}}"
                        .formatted(pair.getString("PrivateKeyCiphertextBlob")))
                .then().statusCode(200).extract().path("Plaintext");
        assertEquals(pair.getString("PrivateKeyPlaintext"), plaintext);
    }

    @Test
    void createAliasOnExistingNameReturnsAlreadyExistsAndKeepsTheFirstTarget() {
        String first = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String second = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String alias = "alias/dup-" + UUID.randomUUID();
        callKms("CreateAlias", "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(alias, first))
                .then().statusCode(200);

        callKms("CreateAlias", "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(alias, second))
                .then().statusCode(400)
                .body("__type", equalTo("AlreadyExistsException"))
                .body("message", containsString(":alias/dup-"));

        callKms("DescribeKey", "{\"KeyId\":\"%s\"}".formatted(alias))
                .then().statusCode(200)
                .body("KeyMetadata.Arn", equalTo(first));
    }

    @Test
    void generateDataKeyPairWithoutPlaintextReturnsAPublicKeyThatMatchesTheEncryptedPrivateKey() throws Exception {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String alias = "alias/data-key-pair-" + UUID.randomUUID();
        callKms("CreateAlias", "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(alias, keyArn))
                .then().statusCode(200);

        JsonPath pair = callKms("GenerateDataKeyPairWithoutPlaintext",
                "{\"KeyId\":\"%s\",\"KeyPairSpec\":\"ECC_NIST_P256\",\"EncryptionContext\":{\"kid\":\"1\"}}".formatted(alias))
                .then()
                .statusCode(200)
                .body("KeyId", equalTo(keyArn))
                .body("KeyPairSpec", equalTo("ECC_NIST_P256"))
                .body("$", not(hasKey("PrivateKeyPlaintext")))
                .extract().jsonPath();
        String privateKey = callKms("Decrypt",
                "{\"CiphertextBlob\":\"%s\",\"EncryptionContext\":{\"kid\":\"1\"}}"
                        .formatted(pair.getString("PrivateKeyCiphertextBlob")))
                .then().statusCode(200).extract().path("Plaintext");

        KeyFactory keyFactory = KeyFactory.getInstance("EC");
        PrivateKey signingKey = keyFactory.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey)));
        PublicKey verifyingKey = keyFactory.generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(pair.getString("PublicKey"))));
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(signingKey);
        signer.update("message".getBytes(StandardCharsets.UTF_8));
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(verifyingKey);
        verifier.update("message".getBytes(StandardCharsets.UTF_8));
        assertTrue(verifier.verify(signature));
    }

    @Test
    void generateDataKeyPairBindsItsCiphertextToTheEncryptionContext() {
        String ciphertext = callKms("GenerateDataKeyPairWithoutPlaintext",
                "{\"KeyId\":\"%s\",\"KeyPairSpec\":\"ECC_NIST_P256\",\"EncryptionContext\":{\"kid\":\"1\"}}"
                        .formatted(createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT")))
                .then().statusCode(200).extract().path("PrivateKeyCiphertextBlob");

        callKms("Decrypt", "{\"CiphertextBlob\":\"%s\",\"EncryptionContext\":{\"kid\":\"2\"}}".formatted(ciphertext))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidCiphertextException"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GenerateDataKeyPair||Value null at 'keyPairSpec' failed to satisfy constraint: Member must not be null",
            "GenerateDataKeyPairWithoutPlaintext||Value null at 'keyPairSpec' failed to satisfy constraint: Member must not be null",
            "GenerateDataKeyPair|,\"KeyPairSpec\":\"AES_256\"|Value 'AES_256"
                    + KEY_PAIR_SPEC_REFUSED,
            "GenerateDataKeyPairWithoutPlaintext|,\"KeyPairSpec\":\"HMAC_256\"|Value 'HMAC_256"
                    + KEY_PAIR_SPEC_REFUSED,
    })
    void generateDataKeyPairValidatesItsKeyPairSpecBeforeLookingUpTheKey(String operation, String member, String error) {
        List<String> keysBefore = listKeyIds();

        callKms(operation, "{\"KeyId\":\"00000000-0000-0000-0000-000000000000\"%s}".formatted(member == null ? "" : member))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: " + error));

        assertEquals(keysBefore, listKeyIds());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GenerateDataKeyPair|\"kid-1\"|STRING_VALUE can not be converted to a Map",
            "GenerateDataKeyPair|[\"kid\",\"1\"]|START_ARRAY can not be converted to a Map",
            "GenerateDataKeyPairWithoutPlaintext|1|NUMBER_VALUE can not be converted to a Map",
            "GenerateDataKeyPairWithoutPlaintext|true|TRUE_VALUE can not be converted to a Map",
            "GenerateDataKeyPair|{\"kid\":1}|NUMBER_VALUE can not be converted to a String",
            "GenerateDataKeyPairWithoutPlaintext|{\"kid\":{\"nested\":\"1\"}}|START_OBJECT can not be converted to a String",
    })
    void generateDataKeyPairRejectsAnEncryptionContextThatIsNotAStringMap(String operation, String context,
                                                                          String error) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        List<String> keysBefore = listKeyIds();

        callKms(operation, "{\"KeyId\":\"%s\",\"KeyPairSpec\":\"ECC_NIST_P256\",\"EncryptionContext\":%s}"
                .formatted(keyArn, context))
                .then()
                .statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo(error));

        assertEquals(keysBefore, listKeyIds());
    }

    /**
     * Every operation taking an encryption context refuses one that is not a map of strings, as the data key pair
     * operations do, rather than using a value's text the context's condition keys never hold.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Encrypt|EncryptionContext|{\"kid\":1}|NUMBER_VALUE can not be converted to a String",
            "Decrypt|EncryptionContext|{\"kid\":null}|VALUE_NULL can not be converted to a String",
            "GenerateDataKey|EncryptionContext|{\"kid\":true}|TRUE_VALUE can not be converted to a String",
            "GenerateDataKeyWithoutPlaintext|EncryptionContext|[\"kid\"]|START_ARRAY can not be converted to a Map",
            "ReEncrypt|SourceEncryptionContext|{\"kid\":[\"1\"]}|START_ARRAY can not be converted to a String",
            "ReEncrypt|DestinationEncryptionContext|{\"kid\":{}}|START_OBJECT can not be converted to a String",
    })
    void anEncryptionContextThatIsNotAStringMapIsRefused(String operation, String member, String context,
                                                         String error) {
        String fields = switch (operation) {
            case "Encrypt" -> "\"KeyId\":\"%s\",\"Plaintext\":\"eA==\"";
            case "Decrypt" -> "\"KeyId\":\"%s\",\"CiphertextBlob\":\"AA==\"";
            case "ReEncrypt" -> "\"DestinationKeyId\":\"%s\",\"CiphertextBlob\":\"AA==\"";
            default -> "\"KeyId\":\"%s\",\"KeySpec\":\"AES_256\"";
        };
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");

        callKms(operation, ("{" + fields + ",\"%s\":%s}").formatted(keyArn, member, context))
                .then()
                .statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo(error));
    }

    @ParameterizedTest
    @CsvSource({"GenerateDataKeyPair", "GenerateDataKeyPairWithoutPlaintext"})
    void generateDataKeyPairRejectsAnAsymmetricKey(String operation) {
        callKms(operation, "{\"KeyId\":\"%s\",\"KeyPairSpec\":\"ECC_NIST_P256\"}"
                .formatted(createKeyArn("RSA_2048", "ENCRYPT_DECRYPT")))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo("You cannot generate a data key pair with an asymmetric CMK"));
    }

    @ParameterizedTest
    @CsvSource({"GenerateDataKeyPair", "GenerateDataKeyPairWithoutPlaintext"})
    void generateDataKeyPairNamesItsOperationInTheKeyUsageError(String operation) {
        String keyArn = createKeyArn("ECC_NIST_P256", "SIGN_VERIFY");

        callKms(operation, "{\"KeyId\":\"%s\",\"KeyPairSpec\":\"ECC_NIST_P256\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo(keyArn + " key usage is SIGN_VERIFY which is not valid for " + operation + "."));
    }

    @ParameterizedTest
    @CsvSource({"Sign", "Verify"})
    void messageTypeValidationListsTheEnumBeforeLookingUpTheKey(String operation) {
        callKms(operation, ("{\"KeyId\":\"00000000-0000-0000-0000-000000000000\",\"Message\":\"bWVzc2FnZQ==\","
                + "\"Signature\":\"AAAA\",\"SigningAlgorithm\":\"ECDSA_SHA_256\",\"MessageType\":\"FOO\"}"))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value 'FOO' at 'messageType' failed to satisfy "
                        + "constraint: Member must satisfy enum value set: [RAW, DIGEST, EXTERNAL_MU]"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "12345678-1234-1234-1234-123456789012|Key '{arn}12345678-1234-1234-1234-123456789012' does not exist",
            "786CA7CD-B74B-42B3-B887-902AD7AB6429|Key '{arn}786CA7CD-B74B-42B3-B887-902AD7AB6429' does not exist",
            "mrk-1234567812341234123412345678901a|Key '{arn}mrk-1234567812341234123412345678901a' does not exist",
            "{arn}12345678-1234-1234-1234-123456789012|Key '{arn}12345678-1234-1234-1234-123456789012' does not exist",
            "{arn}foo|Invalid keyId foo",
            "foo|Invalid keyId 'foo'",
            "12345678123412341234123456789012|Invalid keyId '12345678123412341234123456789012'",
            "mrk-1234|Invalid keyId 'mrk-1234'",
    })
    void describeKeyNamesAMissingKey(String keyId, String message) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String arnPrefix = keyArn.substring(0, keyArn.lastIndexOf('/') + 1);

        callKms("DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId.replace("{arn}", arnPrefix)))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo(message.replace("{arn}", arnPrefix)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeKey|{}|1 validation error detected: Value null at 'keyId' failed to satisfy constraint: Member must not be null",
            "Sign|{\"Message\":\"bWVzc2FnZQ==\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"}|1 validation error detected: Value null at 'keyId' failed to satisfy constraint: Member must not be null",
            "ScheduleKeyDeletion|{}|1 validation error detected: Value null at 'keyId' failed to satisfy constraint: Member must not be null",
            "ReEncrypt|{\"CiphertextBlob\":\"AAAA\"}|1 validation error detected: Value null at 'destinationKeyId' failed to satisfy constraint: Member must not be null",
            "CreateAlias|{\"AliasName\":\"alias/x\"}|1 validation error detected: Value null at 'targetKeyId' failed to satisfy constraint: Member must not be null",
            "GetPublicKey|{\"KeyId\":\"\"}|2 validation errors detected: Value '' at 'keyId' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '' at 'keyId' failed to satisfy constraint: Member must satisfy regular expression pattern: ^\\p{ASCII}+$",
            "DescribeKey|{\"KeyId\":\"\\u30ad\\u30fc\"}|1 validation error detected: Value 'キー' at 'keyId' failed to satisfy constraint: Member must satisfy regular expression pattern: ^\\p{ASCII}+$",
    })
    void operationsValidateTheKeyIdMember(String operation, String body, String message) {
        callKms(operation, body)
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(message));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Encrypt|\"Plaintext\":\"\"|Value at 'plaintext' failed to satisfy constraint: Member must have length greater than or equal to 1",
            "Encrypt|\"Plaintext\":\"{4097}\"|Value at 'plaintext' failed to satisfy constraint: Member must have length less than or equal to 4096",
            "Encrypt||Value at 'plaintext' failed to satisfy constraint: Member must not be null",
            "Sign|\"Message\":\"\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must have length greater than or equal to 1",
            "Sign|\"Message\":\"{4097}\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must have length less than or equal to 4096",
            "Sign|\"SigningAlgorithm\":\"ECDSA_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must not be null",
            "Verify|\"Message\":\"bWVzc2FnZQ==\",\"Signature\":\"\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"|Value at 'signature' failed to satisfy constraint: Member must have length greater than or equal to 1",
            "Verify|\"Message\":\"bWVzc2FnZQ==\",\"Signature\":\"{6145}\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"|Value at 'signature' failed to satisfy constraint: Member must have length less than or equal to 6144",
            "Verify|\"Message\":\"bWVzc2FnZQ==\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"|Value null at 'signature' failed to satisfy constraint: Member must not be null",
            "Verify|\"Message\":\"{4097}\",\"Signature\":\"AAAA\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must have length less than or equal to 4096",
            "Verify|\"Signature\":\"AAAA\",\"SigningAlgorithm\":\"ECDSA_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must not be null",
            "GenerateMac|\"Message\":\"\",\"MacAlgorithm\":\"HMAC_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must have length greater than or equal to 1",
            "GenerateMac|\"Message\":\"{4097}\",\"MacAlgorithm\":\"HMAC_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must have length less than or equal to 4096",
            "GenerateMac|\"MacAlgorithm\":\"HMAC_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must not be null",
            "VerifyMac|\"Message\":\"bWVzc2FnZQ==\",\"Mac\":\"\",\"MacAlgorithm\":\"HMAC_SHA_256\"|Value at 'mac' failed to satisfy constraint: Member must have length greater than or equal to 1",
            "VerifyMac|\"Message\":\"bWVzc2FnZQ==\",\"Mac\":\"{6145}\",\"MacAlgorithm\":\"HMAC_SHA_256\"|Value at 'mac' failed to satisfy constraint: Member must have length less than or equal to 6144",
            "VerifyMac|\"Message\":\"bWVzc2FnZQ==\",\"MacAlgorithm\":\"HMAC_SHA_256\"|Value null at 'mac' failed to satisfy constraint: Member must not be null",
            "VerifyMac|\"Message\":\"\",\"Mac\":\"AAAA\",\"MacAlgorithm\":\"HMAC_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must have length greater than or equal to 1",
            "VerifyMac|\"Mac\":\"AAAA\",\"MacAlgorithm\":\"HMAC_SHA_256\"|Value at 'message' failed to satisfy constraint: Member must not be null",
            "Decrypt|\"CiphertextBlob\":\"\"|Value at 'ciphertextBlob' failed to satisfy constraint: Member must have length greater than or equal to 1",
            "Decrypt|\"CiphertextBlob\":\"{6145}\"|Value at 'ciphertextBlob' failed to satisfy constraint: Member must have length less than or equal to 6144",
            "ReEncrypt|\"DestinationKeyId\":\"alias/floci-missing\",\"CiphertextBlob\":\"\"|Value at 'ciphertextBlob' failed to satisfy constraint: Member must have length greater than or equal to 1",
            "ReEncrypt|\"DestinationKeyId\":\"alias/floci-missing\"|Value null at 'ciphertextBlob' failed to satisfy constraint: Member must not be null",
    })
    void blobMembersAreValidatedBeforeTheKeyIsLookedUp(String operation, String members, String error) {
        String blobs = members == null ? "" : members
                .replace("{4097}", Base64.getEncoder().encodeToString(new byte[4097]))
                .replace("{6145}", Base64.getEncoder().encodeToString(new byte[6145]));
        String body = "{\"KeyId\":\"00000000-0000-0000-0000-000000000000\"" + (blobs.isEmpty() ? "" : "," + blobs) + "}";

        callKms(operation, body)
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: " + error));
    }

    @ParameterizedTest
    @CsvSource({
            "ScheduleKeyDeletion", "CancelKeyDeletion", "EnableKey", "DisableKey", "TagResource", "UntagResource",
            "ListResourceTags", "UpdateKeyDescription", "GetKeyPolicy", "PutKeyPolicy", "ListKeyPolicies",
            "GetKeyRotationStatus", "EnableKeyRotation", "DisableKeyRotation", "RotateKeyOnDemand", "CreateGrant",
            "ListGrants", "RevokeGrant", "GetParametersForImport", "ImportKeyMaterial", "DeleteImportedKeyMaterial",
            "GetKeyLastUsage", "ListAliases",
    })
    void keyOnlyOperationsRejectAnAliasBeforeLookingItUp(String operation) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String aliasArn = keyArn.substring(0, keyArn.lastIndexOf(':') + 1) + "alias/floci-missing";

        for (String alias : List.of("alias/floci-missing", aliasArn)) {
            callKms(operation, "{\"KeyId\":\"%s\"}".formatted(alias))
                    .then()
                    .statusCode(400)
                    .body("__type", equalTo("InvalidArnException"))
                    .body("message", equalTo("Key Aliases are not supported for this operation."));
        }
    }

    /**
     * CreateAlias and UpdateAlias name their target by its key ID or key ARN alone and give no InvalidArnException, so
     * an alias there, one that exists included, is a key ID naming no key, answered before it is looked up: CreateAlias
     * makes no alias, and UpdateAlias leaves its alias on the key it pointed at, not the one the target alias names.
     */
    @ParameterizedTest
    @CsvSource({"CreateAlias", "UpdateAlias"})
    void anAliasAsTheTargetOfAnAliasNamesNoKey(String operation) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String otherKeyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String existing = "alias/target-" + UUID.randomUUID();
        String other = "alias/other-" + UUID.randomUUID();
        for (String[] alias : List.of(new String[] {existing, keyArn}, new String[] {other, otherKeyArn})) {
            callKms("CreateAlias", "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(alias[0], alias[1]))
                    .then().statusCode(200);
        }
        String otherArn = keyArn.substring(0, keyArn.lastIndexOf(':') + 1) + other;
        String named = "CreateAlias".equals(operation) ? "alias/new-" + UUID.randomUUID() : existing;

        for (String target : List.of(other, otherArn, "alias/floci-missing")) {
            String shown = target.startsWith("arn:") ? other : "'" + target + "'";
            callKms(operation, "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(named, target))
                    .then().statusCode(400)
                    .body("__type", equalTo("NotFoundException"))
                    .body("message", equalTo("Invalid keyId " + shown));
        }
        callKms("ListAliases", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(200)
                .body("Aliases.AliasName", equalTo(List.of(existing)));
        callKms("ListAliases", "{\"KeyId\":\"%s\"}".formatted(otherKeyArn))
                .then().statusCode(200)
                .body("Aliases.AliasName", equalTo(List.of(other)));
    }

    /**
     * CreateAlias refuses a name without the alias/ prefix and one in the reserved alias/aws/ namespace as AWS answers
     * each, its message naming nothing of the request.
     */
    @Test
    void createAliasRefusesANameAsAwsAnswersIt() {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");

        callKms("CreateAlias", "{\"AliasName\":\"no-prefix\",\"TargetKeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Alias must start with the prefix \"alias/\". Please see "
                        + "https://docs.aws.amazon.com/kms/latest/developerguide/kms-alias.html"));
        callKms("CreateAlias", "{\"AliasName\":\"alias/aws/reserved\",\"TargetKeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(400)
                .body("__type", equalTo("NotAuthorizedException"))
                .body("message", equalTo("The alias name for a customer managed CMK cannot begin with alias/aws/."));
        // The model says the name "must begin with alias/ followed by a name": the bare prefix has none.
        callKms("CreateAlias", "{\"AliasName\":\"alias/\",\"TargetKeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", startsWith("Alias must start with the prefix \"alias/\"."));
        callKms("ListAliases", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(200)
                .body("Aliases", equalTo(List.of()));
    }

    /**
     * Each alias operation requires its AliasName, a string of 1 to 256 characters, as botocore's model gives it: one
     * missing or null, of another JSON type, empty or too long is refused before it is looked up, every violation
     * listed.
     */
    @ParameterizedTest
    @CsvSource({"CreateAlias", "UpdateAlias", "DeleteAlias"})
    void anAliasNameTheModelDoesNotTakeIsRefused(String operation) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String target = "DeleteAlias".equals(operation) ? "" : ",\"TargetKeyId\":\"" + keyArn + "\"";
        String at = "' at 'aliasName' failed to satisfy constraint: Member must ";
        String longName = "alias/" + "a".repeat(251);

        List<String> withoutAName = List.of("{" + target.replaceFirst("^,", "") + "}",
                "{\"AliasName\":null" + target + "}");
        for (String body : withoutAName) {
            callKms(operation, body)
                    .then().statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("1 validation error detected: Value null at 'aliasName' failed to "
                            + "satisfy constraint: Member must not be null"));
        }
        callKms(operation, "{\"AliasName\":7" + target + "}")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo("NUMBER_VALUE can not be converted to a String"));
        callKms(operation, "{\"AliasName\":\"\"" + target + "}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("2 validation errors detected: Value '" + at
                        + "have length greater than or equal to 1; Value '" + at
                        + "satisfy regular expression pattern: ^[a-zA-Z0-9:/_-]+$"));
        callKms(operation, "{\"AliasName\":\"" + longName + "\"" + target + "}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value '" + longName + at
                        + "have length less than or equal to 256"));
    }

    /** The alias operations refuse an alias name the pattern botocore's model gives it does not match. */
    @ParameterizedTest
    @CsvSource({"CreateAlias", "UpdateAlias", "DeleteAlias"})
    void anAliasNameThePatternDoesNotMatchIsRefused(String operation) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String body = "DeleteAlias".equals(operation) ? "{\"AliasName\":\"alias/my alias\"}"
                : "{\"AliasName\":\"alias/my alias\",\"TargetKeyId\":\"%s\"}".formatted(keyArn);

        callKms(operation, body)
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value 'alias/my alias' at 'aliasName' failed "
                        + "to satisfy constraint: Member must satisfy regular expression pattern: ^[a-zA-Z0-9:/_-]+$"));
    }

    /**
     * A key ARN names the id after its {@code key/} and nothing more, so one with more path before the id names no
     * key, and neither does a KMS ARN whose resource is the bare id; and only an alias name or a KMS ARN whose
     * resource is an alias names an alias, so an id that merely carries {@code :alias/} names a key, which is not
     * found, rather than the alias after it, even where aliases are refused.
     */
    @Test
    void onlyAKeyArnOrAnAliasAsWrittenNamesAKey() {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String keyId = keyArn.substring(keyArn.lastIndexOf('/') + 1);
        String alias = "alias/written-" + UUID.randomUUID();
        callKms("CreateAlias", "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(alias, keyId))
                .then().statusCode(200);
        String pathed = keyArn.replace(":key/", ":key/x/");

        for (String operation : List.of("DescribeKey", "EnableKey")) {
            callKms(operation, "{\"KeyId\":\"%s\"}".formatted(pathed))
                    .then().statusCode(400)
                    .body("__type", equalTo("NotFoundException"))
                    .body("message", equalTo("Invalid keyId x/" + keyId));
            callKms(operation, "{\"KeyId\":\"x:%s\"}".formatted(alias))
                    .then().statusCode(400)
                    .body("__type", equalTo("NotFoundException"))
                    .body("message", equalTo("Invalid keyId 'x:" + alias + "'"));
        }
        callKms("Encrypt", "{\"KeyId\":\"%s\",\"Plaintext\":\"AA==\"}".formatted(pathed))
                .then().statusCode(400)
                .body("__type", equalTo("NotFoundException"));
        callKms("DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyArn.replace(":key/", ":")))
                .then().statusCode(400)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo("Invalid keyId " + keyId));
        callKms("DescribeKey", "{\"KeyId\":\"%s\"}".formatted(alias))
                .then().statusCode(200)
                .body("KeyMetadata.KeyId", equalTo(keyId));
    }

    /**
     * ScheduleKeyDeletion takes a PendingWindowInDays of 7 to 30, as the API reference says, and 30 when it is not
     * given; a value outside the model's range is refused as the model refuses it, and one that is no integer as
     * Limit is. A refused request leaves the key as it was.
     */
    @Test
    void scheduleKeyDeletionTakesOnlyTheDocumentedWaitingPeriod() {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");

        for (String days : List.of("6", "31")) {
            callKms("ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":%s}".formatted(keyArn, days))
                    .then().statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("PendingWindowInDays must be between 7 and 30"));
        }
        callKms("ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":0}".formatted(keyArn))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value '0' at 'pendingWindowInDays' failed to "
                        + "satisfy constraint: Member must have value greater than or equal to 1"));
        for (String days : List.of("7.5", "\"7\"")) {
            callKms("ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":%s}".formatted(keyArn, days))
                    .then().statusCode(400)
                    .body("__type", equalTo("SerializationException"))
                    .body("message", equalTo((days.startsWith("\"") ? "STRING_VALUE" : "NUMBER_VALUE")
                            + " can not be converted to an Integer"));
        }
        callKms("DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(200)
                .body("KeyMetadata.KeyState", equalTo("Enabled"));

        callKms("ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":30}".formatted(keyArn))
                .then().statusCode(200)
                .body("PendingWindowInDays", equalTo(30));
    }

    /**
     * GetKeyPolicy and PutKeyPolicy take the key policy names the model gives, {@code default} when none is named.
     * Floci shares no key through RAM, so no key has an {@code AWS_RAM} policy to get, and PutKeyPolicy cannot set it,
     * as the API reference says; another name is refused as AWS refuses it on PutKeyPolicy.
     */
    @Test
    void keyPolicyNamesAreTheOnesTheModelGives() {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String policy = callKms("GetKeyPolicy", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(200)
                .body("PolicyName", equalTo("default"))
                .body("Policy", containsString("\"Id\":\"key-default-1\""))
                .extract().path("Policy");

        callKms("GetKeyPolicy", "{\"KeyId\":\"%s\",\"PolicyName\":\"default\"}".formatted(keyArn))
                .then().statusCode(200)
                .body("PolicyName", equalTo("default"))
                .body("Policy", equalTo(policy));
        callKms("GetKeyPolicy", "{\"KeyId\":\"%s\",\"PolicyName\":\"AWS_RAM\"}".formatted(keyArn))
                .then().statusCode(400)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo("No such policy exists"));
        String named = """
                {"KeyId":"%s","PolicyName":"%s","Policy":"{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[]}"}
                """;
        for (String operation : List.of("GetKeyPolicy", "PutKeyPolicy")) {
            callKms(operation, named.formatted(keyArn, "workflow"))
                    .then().statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("Invalid policy name"));
        }
        callKms("GetKeyPolicy", "{\"KeyId\":\"%s\",\"PolicyName\":5}".formatted(keyArn))
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo("NUMBER_VALUE can not be converted to a String"));
        callKms("PutKeyPolicy", named.formatted(keyArn, "AWS_RAM"))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("The AWS_RAM policy can only be managed by the RAM service."));

        callKms("GetKeyPolicy", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(200)
                .body("Policy", equalTo(policy));
    }

    /**
     * GetKeyLastUsage answers a key named by its key ID or key ARN with its creation date and the date tracking
     * started, the same for a key made since, and an empty {@code KeyLastUsage} until the key is used; a successful
     * use is then its last, with the operation and when. A key the account does not hold is not found.
     */
    @Test
    void getKeyLastUsageAnswersTheKeysLastSuccessfulUse() {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String keyId = keyArn.substring(keyArn.lastIndexOf('/') + 1);

        JsonPath unused = callKms("GetKeyLastUsage", "{\"KeyId\":\"%s\"}".formatted(keyId))
                .then().statusCode(200)
                .body("KeyId", equalTo(keyId))
                .body("KeyLastUsage", equalTo(Map.of()))
                .extract().jsonPath();
        long created = unused.getLong("KeyCreationDate");
        assertEquals(created, unused.getLong("TrackingStartDate"));

        callKms("Encrypt", "{\"KeyId\":\"%s\",\"Plaintext\":\"%s\"}".formatted(keyArn,
                Base64.getEncoder().encodeToString("used".getBytes(StandardCharsets.UTF_8))))
                .then().statusCode(200);
        JsonPath used = callKms("GetKeyLastUsage", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(200)
                .body("KeyId", equalTo(keyId))
                .body("KeyLastUsage.Operation", equalTo("Encrypt"))
                .extract().jsonPath(EXACT_NUMBERS);
        Number timestamp = used.get("KeyLastUsage.Timestamp");
        BigDecimal usedAt = new BigDecimal(timestamp.toString());
        assertTrue(usedAt.compareTo(BigDecimal.valueOf(created)) >= 0, usedAt + " is before " + created);

        callKms("GetKeyLastUsage", "{\"KeyId\":\"%s\"}".formatted(UUID.randomUUID()))
                .then().statusCode(400)
                .body("__type", equalTo("NotFoundException"));
    }

    /**
     * A use's KmsRequestId is the request ID the request that used the key answered with, and its CloudTrailEventId
     * one of its own. ReEncrypt records its one request ID on both its keys, with one event ID, both keys being the
     * account's.
     */
    @Test
    void getKeyLastUsageGivesTheRequestIdTheUseAnsweredWith() {
        String source = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String destination = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        Response encrypted = callKms("Encrypt", "{\"KeyId\":\"%s\",\"Plaintext\":\"aGVsbG8=\"}".formatted(source));
        encrypted.then().statusCode(200);
        String encryptId = encrypted.header("x-amzn-RequestId");
        assertEquals(encryptId, encrypted.header("x-amz-request-id"));

        JsonPath first = callKms("GetKeyLastUsage", "{\"KeyId\":\"%s\"}".formatted(source))
                .then().statusCode(200)
                .body("KeyLastUsage.Operation", equalTo("Encrypt"))
                .body("KeyLastUsage.KmsRequestId", equalTo(encryptId))
                .extract().jsonPath();
        String firstEvent = first.getString("KeyLastUsage.CloudTrailEventId");
        assertEquals(firstEvent, UUID.fromString(firstEvent).toString());

        Response reEncrypted = callKms("ReEncrypt", "{\"CiphertextBlob\":\"%s\",\"DestinationKeyId\":\"%s\"}"
                .formatted(encrypted.jsonPath().getString("CiphertextBlob"), destination));
        reEncrypted.then().statusCode(200);
        String reEncryptId = reEncrypted.header("x-amzn-RequestId");
        assertNotEquals(encryptId, reEncryptId);
        List<String> events = new ArrayList<>();
        for (String key : List.of(source, destination)) {
            events.add(callKms("GetKeyLastUsage", "{\"KeyId\":\"%s\"}".formatted(key))
                    .then().statusCode(200)
                    .body("KeyLastUsage.Operation", equalTo("ReEncrypt"))
                    .body("KeyLastUsage.KmsRequestId", equalTo(reEncryptId))
                    .extract().path("KeyLastUsage.CloudTrailEventId"));
        }
        assertEquals(events.getFirst(), events.getLast());
        assertNotEquals(firstEvent, events.getFirst());
    }

    @Test
    void decryptRequiresACiphertextBlob() {
        callKms("Decrypt", "{}")
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value null at 'ciphertextBlob' failed to satisfy "
                        + "constraint: Member must not be null"));
    }

    @ParameterizedTest
    @CsvSource({"key/", "alias/floci-missing"})
    void describeKeyRejectsAnArnFromAnotherRegion(String resource) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String otherRegion = keyArn.contains(":us-west-2:") ? "eu-west-1" : "us-west-2";
        String foreignArn = keyArn.replaceFirst(":kms:[^:]+:", ":kms:" + otherRegion + ":");
        String requested = "key/".equals(resource)
                ? foreignArn : foreignArn.substring(0, foreignArn.lastIndexOf(':') + 1) + resource;

        callKms("DescribeKey", "{\"KeyId\":\"%s\"}".formatted(requested))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo("Invalid arn " + otherRegion));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeKey|{\"KeyId\":\"alias/floci-missing\"}|alias/floci-missing",
            "DescribeKey|{\"KeyId\":\"{arn}alias/floci-missing\"}|alias/floci-missing",
            "DescribeKey|{\"KeyId\":\"alias/aws/floci-missing\"}|alias/aws/floci-missing",
            "Encrypt|{\"KeyId\":\"alias/floci-missing\",\"Plaintext\":\"AAAA\"}|alias/floci-missing",
            "UpdateAlias|{\"AliasName\":\"alias/floci-missing\",\"TargetKeyId\":\"{key}\"}|alias/floci-missing",
            "DeleteAlias|{\"AliasName\":\"alias/floci-missing\"}|alias/floci-missing",
    })
    void operationsNameAMissingAlias(String operation, String body, String aliasName) {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String arnPrefix = keyArn.substring(0, keyArn.lastIndexOf(':') + 1);

        callKms(operation, body.replace("{arn}", arnPrefix).replace("{key}", keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo("Alias " + arnPrefix + aliasName + " is not found."));
    }

    @ParameterizedTest
    @CsvSource({"Encrypt", "Decrypt"})
    void encryptionAlgorithmValidationListsTheEnumInAwsOrder(String operation) {
        callKms(operation, "{\"KeyId\":\"%s\",\"Plaintext\":\"aGVsbG8=\",\"CiphertextBlob\":\"AAAA\",\"EncryptionAlgorithm\":\"FOO\"}"
                .formatted(createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT")))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value 'FOO' at 'encryptionAlgorithm' failed to "
                        + "satisfy constraint: Member must satisfy enum value set: "
                        + "[RSAES_OAEP_SHA_1, RSAES_OAEP_SHA_256, SM2PKE, SYMMETRIC_DEFAULT]"));
    }

    @ParameterizedTest
    @CsvSource({"garbage", "wrong context", "rsa garbage", "rsa short"})
    void decryptRejectsAnInvalidCiphertextWithoutAMessage(String kind) {
        String body = switch (kind) {
            case "garbage" -> "{\"CiphertextBlob\":\"AAAA\"}";
            case "wrong context" -> {
                String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
                String ciphertext = callKms("Encrypt", "{\"KeyId\":\"%s\",\"Plaintext\":\"aGVsbG8=\",\"EncryptionContext\":{\"a\":\"b\"}}"
                        .formatted(keyArn)).then().statusCode(200).extract().path("CiphertextBlob");
                yield "{\"CiphertextBlob\":\"%s\",\"EncryptionContext\":{\"a\":\"c\"}}".formatted(ciphertext);
            }
            default -> {
                byte[] ciphertext = new byte["rsa garbage".equals(kind) ? 256 : 10];
                Arrays.fill(ciphertext, (byte) 1);
                yield "{\"CiphertextBlob\":\"%s\",\"KeyId\":\"%s\",\"EncryptionAlgorithm\":\"RSAES_OAEP_SHA_256\"}"
                        .formatted(Base64.getEncoder().encodeToString(ciphertext), createKeyArn("RSA_2048", "ENCRYPT_DECRYPT"));
            }
        };

        callKms("Decrypt", body)
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidCiphertextException"))
                .body("message", nullValue());
    }

    @Test
    void reEncryptRejectsADestinationKeyPendingImport() {
        String sourceArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String destinationArn = callKms("CreateKey", "{\"Origin\":\"EXTERNAL\"}")
                .then().statusCode(200).extract().path("KeyMetadata.Arn");
        String ciphertext = callKms("Encrypt", "{\"KeyId\":\"%s\",\"Plaintext\":\"aGVsbG8=\"}".formatted(sourceArn))
                .then().statusCode(200).extract().path("CiphertextBlob");

        callKms("ReEncrypt", "{\"CiphertextBlob\":\"%s\",\"DestinationKeyId\":\"%s\"}".formatted(ciphertext, destinationArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo(destinationArn + " is pending import."));
    }

    @ParameterizedTest
    @CsvSource({"Decrypt, false", "Decrypt, true", "ReEncrypt, false"})
    void ciphertextOfDeletedKeyMaterialReportsPendingImport(String operation, boolean withKeyId) throws Exception {
        String keyId = createExternalSymmetricKey();
        importFreshMaterial(keyId);
        String keyArn = describeKey(keyId).extract().path("KeyMetadata.Arn");
        String ciphertext = callKms("Encrypt", "{\"KeyId\":\"%s\",\"Plaintext\":\"aGVsbG8=\"}".formatted(keyArn))
                .then().statusCode(200).extract().path("CiphertextBlob");
        callKms("DeleteImportedKeyMaterial", "{\"KeyId\":\"%s\"}".formatted(keyArn)).then().statusCode(200);
        String body = "ReEncrypt".equals(operation)
                ? "{\"CiphertextBlob\":\"%s\",\"DestinationKeyId\":\"%s\"}"
                        .formatted(ciphertext, createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT"))
                : withKeyId
                        ? "{\"CiphertextBlob\":\"%s\",\"KeyId\":\"%s\"}".formatted(ciphertext, keyArn)
                        : "{\"CiphertextBlob\":\"%s\"}".formatted(ciphertext);

        callKms(operation, body)
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo(keyArn + " is pending import."));
    }

    @ParameterizedTest
    @CsvSource({
            "EnableKey, AWS_KMS",
            "DisableKey, AWS_KMS",
            "UpdateKeyDescription, AWS_KMS",
            "TagResource, AWS_KMS",
            "UntagResource, AWS_KMS",
            "CreateGrant, AWS_KMS",
            "ScheduleKeyDeletion, AWS_KMS",
            "CreateAlias, AWS_KMS",
            "UpdateAlias, AWS_KMS",
            "GetParametersForImport, EXTERNAL",
            "ImportKeyMaterial, EXTERNAL",
    })
    void keyManagementRejectsAKeyPendingDeletion(String operation, String origin) {
        String keyArn = callKms("CreateKey", "{\"Origin\":\"%s\"}".formatted(origin))
                .then().statusCode(200).extract().path("KeyMetadata.Arn");
        String request = keyManagementRequest(operation, keyArn);
        callKms("ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":7}".formatted(keyArn))
                .then().statusCode(200);

        callKms(operation, request)
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo(keyArn + " is pending deletion."));
    }

    /** The key state is checked before the key spec. */
    @ParameterizedTest
    @CsvSource({
            "ECC_NIST_P256, SIGN_VERIFY, AWS_KMS, is pending deletion.",
            "HMAC_256, GENERATE_VERIFY_MAC, AWS_KMS, is pending deletion.",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, EXTERNAL, is pending import.",
    })
    void getPublicKeyRejectsAKeyPendingDeletionOrImport(String keySpec, String keyUsage, String origin,
                                                        String state) {
        String keyArn = callKms("CreateKey", "{\"Origin\":\"%s\",\"KeySpec\":\"%s\",\"KeyUsage\":\"%s\"}"
                .formatted(origin, keySpec, keyUsage)).then().statusCode(200).extract().path("KeyMetadata.Arn");
        if ("AWS_KMS".equals(origin)) {
            callKms("ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":7}".formatted(keyArn))
                    .then().statusCode(200);
        }

        callKms("GetPublicKey", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo(keyArn + " " + state));
    }

    @Test
    void getPublicKeyRejectsASymmetricKeyWithoutAMessage() {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");

        callKms("GetPublicKey", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("UnsupportedOperationException"))
                .body("message", nullValue());
    }

    @Test
    void getPublicKeyWorksOnADisabledKey() {
        String keyArn = createKeyArn("RSA_2048", "SIGN_VERIFY");
        callKms("DisableKey", "{\"KeyId\":\"%s\"}".formatted(keyArn)).then().statusCode(200);

        callKms("GetPublicKey", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then()
                .statusCode(200)
                .body("KeyId", equalTo(keyArn));
    }

    /** The key state is checked before the key spec. */
    @ParameterizedTest
    @CsvSource({
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, EnableKeyRotation",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, DisableKeyRotation",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, RotateKeyOnDemand",
            "HMAC_256, GENERATE_VERIFY_MAC, EnableKeyRotation",
            "HMAC_256, GENERATE_VERIFY_MAC, DisableKeyRotation",
            "HMAC_256, GENERATE_VERIFY_MAC, RotateKeyOnDemand",
    })
    void rotationRejectsADisabledKey(String keySpec, String keyUsage, String operation) {
        String keyArn = createKeyArn(keySpec, keyUsage);
        callKms("DisableKey", "{\"KeyId\":\"%s\"}".formatted(keyArn)).then().statusCode(200);

        callKms(operation, "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("DisabledException"))
                .body("message", equalTo(keyArn + " is disabled."));
    }

    /** The key state is checked before the key spec. */
    @ParameterizedTest
    @CsvSource({"EnableKeyRotation", "DisableKeyRotation", "RotateKeyOnDemand"})
    void rotationRejectsAKeyPendingDeletion(String operation) {
        String keyArn = createKeyArn("HMAC_256", "GENERATE_VERIFY_MAC");
        callKms("ScheduleKeyDeletion", "{\"KeyId\":\"%s\",\"PendingWindowInDays\":7}".formatted(keyArn))
                .then().statusCode(200);

        callKms(operation, "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo(keyArn + " is pending deletion."));
    }

    @ParameterizedTest
    @CsvSource({
            "HMAC_256, GENERATE_VERIFY_MAC, EnableKeyRotation",
            "HMAC_256, GENERATE_VERIFY_MAC, RotateKeyOnDemand",
            "RSA_2048, ENCRYPT_DECRYPT, EnableKeyRotation",
            "RSA_2048, ENCRYPT_DECRYPT, RotateKeyOnDemand",
    })
    void rotationRejectsAKeySpecThatDoesNotRotateWithoutAMessage(String keySpec, String keyUsage, String operation) {
        String keyArn = createKeyArn(keySpec, keyUsage);

        callKms(operation, "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("UnsupportedOperationException"))
                .body("message", nullValue());
    }

    @ParameterizedTest
    @CsvSource({
            "HMAC_256, GENERATE_VERIFY_MAC",
            "RSA_2048, ENCRYPT_DECRYPT",
            "RSA_2048, SIGN_VERIFY",
            "ECC_NIST_P256, SIGN_VERIFY",
            "ML_DSA_44, SIGN_VERIFY",
    })
    void disableKeyRotationAcceptsAKeySpecThatDoesNotRotate(String keySpec, String keyUsage) {
        String keyArn = createKeyArn(keySpec, keyUsage);

        callKms("DisableKeyRotation", "{\"KeyId\":\"%s\"}".formatted(keyArn)).then().statusCode(200);
    }

    @ParameterizedTest
    @CsvSource({
            "EnableKeyRotation, EXTERNAL",
            "DisableKeyRotation, EXTERNAL",
            "GetParametersForImport, AWS_KMS",
            "ImportKeyMaterial, AWS_KMS",
            "DeleteImportedKeyMaterial, AWS_KMS",
    })
    void operationsRejectAKeyWithTheWrongOrigin(String operation, String origin) {
        String keyArn = callKms("CreateKey", "{\"Origin\":\"%s\"}".formatted(origin))
                .then().statusCode(200).extract().path("KeyMetadata.Arn");

        callKms(operation, keyManagementRequest(operation, keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("UnsupportedOperationException"))
                .body("message", equalTo(keyArn + " origin is " + origin + " which is not valid for this operation."));
    }

    @Test
    void rotateKeyOnDemandNeedsNewKeyMaterialForAnExternalKey() throws Exception {
        String keyId = createExternalSymmetricKey();
        importFreshMaterial(keyId);
        String keyArn = describeKey(keyId).extract().path("KeyMetadata.Arn");

        callKms("RotateKeyOnDemand", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo("No available key material pending rotation for the key: " + keyArn + "."));
    }

    /** The key spec is checked before the key material. */
    @Test
    void rotateKeyOnDemandRejectsAnExternalHmacKeyForItsKeySpec() throws Exception {
        String keyId = callKms("CreateKey", "{\"Origin\":\"EXTERNAL\",\"KeySpec\":\"HMAC_256\",\"KeyUsage\":\"GENERATE_VERIFY_MAC\"}")
                .then().statusCode(200).extract().path("KeyMetadata.KeyId");
        importFreshMaterial(keyId);

        callKms("RotateKeyOnDemand", "{\"KeyId\":\"%s\"}".formatted(keyId))
                .then()
                .statusCode(400)
                .body("__type", equalTo("UnsupportedOperationException"))
                .body("message", nullValue());
    }

    @ParameterizedTest
    @CsvSource({
            "89, greater than or equal to 90",
            "2561, less than or equal to 2560",
    })
    void enableKeyRotationValidatesTheRotationPeriodBeforeLookingUpTheKey(int days, String constraint) {
        callKms("EnableKeyRotation", "{\"KeyId\":\"00000000-0000-0000-0000-000000000000\",\"RotationPeriodInDays\":%d}"
                .formatted(days))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value '" + days + "' at 'rotationPeriodInDays' "
                        + "failed to satisfy constraint: Member must have value " + constraint));
    }

    @Test
    void rotateKeyOnDemandRejectsAKeyPendingImport() {
        String keyArn = callKms("CreateKey", "{\"Origin\":\"EXTERNAL\"}")
                .then().statusCode(200).extract().path("KeyMetadata.Arn");

        callKms("RotateKeyOnDemand", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"))
                .body("message", equalTo(keyArn + " is pending import."));
    }

    private static String keyManagementRequest(String operation, String keyArn) {
        return switch (operation) {
            case "UpdateAlias" -> {
                String aliasName = "alias/pending-deletion-" + keyArn.substring(keyArn.lastIndexOf('/') + 1);
                callKms("CreateAlias", "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}"
                        .formatted(aliasName, createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT")))
                        .then().statusCode(200);
                yield "{\"AliasName\":\"%s\",\"TargetKeyId\":\"%s\"}".formatted(aliasName, keyArn);
            }
            case "GetParametersForImport" ->
                    "{\"KeyId\":\"%s\",\"WrappingAlgorithm\":\"RSAES_OAEP_SHA_256\",\"WrappingKeySpec\":\"RSA_2048\"}"
                            .formatted(keyArn);
            case "ImportKeyMaterial" -> ("{\"KeyId\":\"%s\",\"ImportToken\":\"AAAA\",\"EncryptedKeyMaterial\":\"AAAA\","
                    + "\"ExpirationModel\":\"KEY_MATERIAL_DOES_NOT_EXPIRE\"}").formatted(keyArn);
            case "UpdateKeyDescription" -> "{\"KeyId\":\"%s\",\"Description\":\"x\"}".formatted(keyArn);
            case "TagResource" -> "{\"KeyId\":\"%s\",\"Tags\":[{\"TagKey\":\"a\",\"TagValue\":\"b\"}]}".formatted(keyArn);
            case "UntagResource" -> "{\"KeyId\":\"%s\",\"TagKeys\":[\"a\"]}".formatted(keyArn);
            case "CreateGrant" -> ("{\"KeyId\":\"%s\",\"GranteePrincipal\":\"arn:aws:iam::000000000000:root\","
                    + "\"Operations\":[\"Encrypt\"]}").formatted(keyArn);
            case "ScheduleKeyDeletion" -> "{\"KeyId\":\"%s\",\"PendingWindowInDays\":7}".formatted(keyArn);
            case "CreateAlias" -> "{\"AliasName\":\"alias/pending-deletion-%s\",\"TargetKeyId\":\"%s\"}"
                    .formatted(keyArn.substring(keyArn.lastIndexOf('/') + 1), keyArn);
            default -> "{\"KeyId\":\"%s\"}".formatted(keyArn);
        };
    }

    @ParameterizedTest
    @CsvSource({
            "HMAC_256, GENERATE_VERIFY_MAC, DisableKey, Sign, RSASSA_PSS_SHA_256",
            "HMAC_256, GENERATE_VERIFY_MAC, ScheduleKeyDeletion, Sign, RSASSA_PSS_SHA_256",
            "RSA_2048, SIGN_VERIFY, DisableKey, Encrypt, RSAES_OAEP_SHA_256",
    })
    void keyUsageIsCheckedBeforeTheKeyState(String keySpec, String keyUsage, String stateChange, String operation,
                                            String algorithm) {
        String keyArn = createKeyArn(keySpec, keyUsage);
        callKms(stateChange, "{\"KeyId\":\"%s\",\"PendingWindowInDays\":7}".formatted(keyArn)).then().statusCode(200);

        callKms(operation, cryptoRequest(operation, keyArn, algorithm))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo(keyArn + " key usage is " + keyUsage + " which is not valid for " + operation + "."));
    }

    @ParameterizedTest
    @CsvSource({
            "ECC_NIST_P256, ECDSA_SHA_256, true",
            "ECC_NIST_P256, ECDSA_SHA_256, false",
            "RSA_2048, RSASSA_PSS_SHA_256, true",
            "RSA_2048, RSASSA_PSS_SHA_256, false",
    })
    void verifyRejectsASignatureThatDoesNotMatch(String keySpec, String algorithm, boolean realSignature) {
        String keyArn = createKeyArn(keySpec, "SIGN_VERIFY");
        String signature = realSignature
                ? callKms("Sign", "{\"KeyId\":\"%s\",\"Message\":\"b3RoZXI=\",\"SigningAlgorithm\":\"%s\"}"
                        .formatted(keyArn, algorithm)).then().statusCode(200).extract().path("Signature")
                : "AAAAAAAAAAAAAA==";

        callKms("Verify", "{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"Signature\":\"%s\",\"SigningAlgorithm\":\"%s\"}"
                .formatted(keyArn, signature, algorithm))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidSignatureException"))
                .body("message", nullValue());
    }

    @ParameterizedTest
    @CsvSource({
            "RSA_2048, RSASSA_PSS_SHA_256, RAW, 1, 1",
            "RSA_2048, RSASSA_PKCS1_V1_5_SHA_256, RAW, 6144, 97",
            "RSA_2048, RSASSA_PKCS1_V1_5_SHA_256, DIGEST, 6144, 97",
            "ECC_NIST_P256, ECDSA_SHA_256, RAW, 1, 1",
            "ECC_SECG_P256K1, ECDSA_SHA_256, RAW, 1, 1",
            "ECC_SECG_P256K1, ECDSA_SHA_256, RAW, 6144, 97",
            "ECC_NIST_EDWARDS25519, ED25519_SHA_512, RAW, 1, 1",
            "ML_DSA_44, ML_DSA_SHAKE_256, RAW, 6144, 97",
    })
    void verifyRejectsAMalformedSignature(String keySpec, String algorithm, String messageType, int length,
                                          byte fill) {
        String keyArn = createKeyArn(keySpec, "SIGN_VERIFY");
        String message = "DIGEST".equals(messageType)
                ? Base64.getEncoder().encodeToString(new byte[32]) : "bWVzc2FnZQ==";
        byte[] signature = new byte[length];
        Arrays.fill(signature, fill);

        callKms("Verify", ("{\"KeyId\":\"%s\",\"Message\":\"%s\",\"MessageType\":\"%s\",\"Signature\":\"%s\","
                + "\"SigningAlgorithm\":\"%s\"}").formatted(keyArn, message, messageType,
                Base64.getEncoder().encodeToString(signature), algorithm))
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidSignatureException"))
                .body("message", nullValue());
    }

    @ParameterizedTest
    @CsvSource({
            "RSA_2048, SIGN_VERIFY, GenerateMac",
            "RSA_2048, SIGN_VERIFY, VerifyMac",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, GenerateMac",
            "SYMMETRIC_DEFAULT, ENCRYPT_DECRYPT, VerifyMac",
    })
    void macOperationsRejectKeysWhoseUsageIsNotGenerateVerifyMac(String keySpec, String keyUsage, String operation) {
        String keyArn = createKeyArn(keySpec, keyUsage);

        callKms(operation, cryptoRequest(operation, keyArn, "HMAC_SHA_256"))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo(keyArn + " key usage is " + keyUsage + " which is not valid for " + operation + "."));
    }

    @ParameterizedTest
    @CsvSource({"GenerateMac, FOO", "VerifyMac, FOO", "GenerateMac, hmac_sha_256"})
    void macOperationsRejectAnUnknownMacAlgorithmBeforeLookingUpTheKey(String operation, String algorithm) {
        callKms(operation, cryptoRequest(operation, "00000000-0000-0000-0000-000000000000", algorithm))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value '" + algorithm + "' at 'macAlgorithm' "
                        + "failed to satisfy constraint: Member must satisfy enum value set: "
                        + "[HMAC_SHA_384, HMAC_SHA_256, HMAC_SHA_224, HMAC_SHA_512]"));
    }

    @ParameterizedTest
    @CsvSource({"GenerateMac", "VerifyMac"})
    void macOperationsRequireAMacAlgorithm(String operation) {
        callKms(operation, "{\"KeyId\":\"00000000-0000-0000-0000-000000000000\",\"Message\":\"bWVzc2FnZQ==\",\"Mac\":\"%s\"}"
                .formatted(Base64.getEncoder().encodeToString(new byte[32])))
                .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value null at 'macAlgorithm' failed to "
                        + "satisfy constraint: Member must not be null"));
    }

    @ParameterizedTest
    @CsvSource({"GenerateMac, HMAC_SHA_512", "GenerateMac, HMAC_SHA_224", "VerifyMac, HMAC_SHA_384"})
    void macOperationsRejectAnAlgorithmTheKeySpecDoesNotSupport(String operation, String algorithm) {
        String keyArn = createKeyArn("HMAC_256", "GENERATE_VERIFY_MAC");

        callKms(operation, cryptoRequest(operation, keyArn, algorithm))
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo("Algorithm " + algorithm + " is incompatible with key spec HMAC_256."));
    }

    private static String cryptoRequest(String operation, String keyArn, String algorithm) {
        String blob = Base64.getEncoder().encodeToString(new byte[64]);
        return switch (operation) {
            case "Sign", "Verify" ->
                    "{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"Signature\":\"%s\",\"SigningAlgorithm\":\"%s\"}"
                            .formatted(keyArn, blob, algorithm);
            case "GenerateMac", "VerifyMac" ->
                    "{\"KeyId\":\"%s\",\"Message\":\"bWVzc2FnZQ==\",\"Mac\":\"%s\",\"MacAlgorithm\":\"%s\"}"
                            .formatted(keyArn, blob, algorithm);
            case "Encrypt" -> "{\"KeyId\":\"%s\",\"Plaintext\":\"bWVzc2FnZQ==\",\"EncryptionAlgorithm\":\"%s\"}"
                    .formatted(keyArn, algorithm);
            case "Decrypt" -> "{\"KeyId\":\"%s\",\"CiphertextBlob\":\"%s\",\"EncryptionAlgorithm\":\"%s\"}"
                    .formatted(keyArn, blob, algorithm);
            case "GenerateDataKey", "GenerateDataKeyWithoutPlaintext" ->
                    "{\"KeyId\":\"%s\",\"KeySpec\":\"AES_256\"}".formatted(keyArn);
            case "EnableKey", "DisableKey" -> "{\"KeyId\":\"%s\"}".formatted(keyArn);
            default -> throw new IllegalArgumentException(operation);
        };
    }

    private static Response callKms(String operation, String body) {
        return given()
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType(KMS_CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }

    private static Response kmsAs(String authorization, String operation, String body) {
        return given()
                .header("Authorization", authorization)
                .header("X-Amz-Target", "TrentService." + operation)
                .contentType(KMS_CONTENT_TYPE)
                .body(body)
                .when().post("/");
    }

    private static List<String> listKeyIds() {
        return callKms("ListKeys", "{}").then().statusCode(200).extract().jsonPath().getList("Keys.KeyId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ML_KEM_512", "ML_KEM_768", "ML_KEM_1024"})
    void decapsulateAnswersTheSecretEncapsulatedInAndOutsideKms(String keySpec) throws Exception {
        String keyArn = createKeyArn(keySpec, "ENCAPSULATE_DECAPSULATE");

        JsonPath encapsulated = callKms("Encapsulate", encapsulation(keyArn, ""))
                .then().statusCode(200)
                .body("KeyId", equalTo(keyArn))
                .body("EncapsulationAlgorithm", equalTo("ML_KEM"))
                .extract().jsonPath();
        assertDecapsulates(keyArn, encapsulated.getString("SharedSecretCiphertextBlob"),
                encapsulated.getString("SharedSecret"));

        String publicKey = callKms("GetPublicKey", "{\"KeyId\":\"%s\"}".formatted(keyArn))
                .then().statusCode(200).extract().path("PublicKey");
        KEM.Encapsulated outside = KEM.getInstance("ML-KEM").newEncapsulator(KeyFactory.getInstance("ML-KEM")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)))).encapsulate();
        assertDecapsulates(keyArn, Base64.getEncoder().encodeToString(outside.encapsulation()),
                Base64.getEncoder().encodeToString(outside.key().getEncoded()));
    }

    @Test
    void encapsulateAndDecapsulateAnswerTheirErrors() {
        String keyArn = createKeyArn("ML_KEM_768", "ENCAPSULATE_DECAPSULATE");
        String shortCiphertext = ",\"SharedSecretCiphertextBlob\":\"%s\""
                .formatted(Base64.getEncoder().encodeToString(new byte[768]));

        assertKmsError("Decapsulate", encapsulation(keyArn, shortCiphertext), "InvalidCiphertextException");
        assertKmsError("Decapsulate", encapsulation(keyArn, ""), "ValidationException");
        assertKmsError("Encapsulate", encapsulation(createKeyArn("ML_DSA_44", "SIGN_VERIFY"), ""),
                "InvalidKeyUsageException");
        assertKmsError("Encapsulate", encapsulation(UUID.randomUUID().toString(), ""), "NotFoundException");
        callKms("DisableKey", "{\"KeyId\":\"%s\"}".formatted(keyArn)).then().statusCode(200);
        assertKmsError("Encapsulate", encapsulation(keyArn, ""), "DisabledException");
    }

    @Test
    void anMlKemDataKeyPairWithoutPlaintextGivesItsPrivateKeyEncryptedOnly() {
        String wrappingArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");

        String ciphertext = callKms("GenerateDataKeyPairWithoutPlaintext",
                "{\"KeyId\":\"%s\",\"KeyPairSpec\":\"ML_KEM_768\"}".formatted(wrappingArn))
                .then().statusCode(200)
                .body("KeyPairSpec", equalTo("ML_KEM_768"))
                .body("PublicKey", notNullValue())
                .body("PrivateKeyPlaintext", nullValue())
                .extract().path("PrivateKeyCiphertextBlob");

        callKms("Decrypt", "{\"CiphertextBlob\":\"%s\"}".formatted(ciphertext))
                .then().statusCode(200)
                .body("KeyId", equalTo(wrappingArn))
                .body("Plaintext", notNullValue());
    }

    private static String encapsulation(String keyId, String members) {
        return "{\"KeyId\":\"%s\",\"EncapsulationAlgorithm\":\"ML_KEM\"%s}".formatted(keyId, members);
    }

    private static void assertDecapsulates(String keyArn, String ciphertext, String secret) {
        callKms("Decapsulate", encapsulation(keyArn, ",\"SharedSecretCiphertextBlob\":\"%s\"".formatted(ciphertext)))
                .then().statusCode(200)
                .body("KeyId", equalTo(keyArn))
                .body("SharedSecret", equalTo(secret));
    }

    private static void assertKmsError(String operation, String request, String code) {
        callKms(operation, request).then().statusCode(400).body("__type", equalTo(code));
    }

    private static String createKeyArn(String keySpec, String keyUsage) {
        return given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"%s\",\"KeySpec\":\"%s\"}".formatted(keyUsage, keySpec))
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.Arn");
    }

    private static byte[] sha512(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-512").digest(value);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Real KMS applies RSAES-OAEP with the key's actual RSA material, so the ciphertext for an
     * RSA_2048 key is exactly 256 bytes of raw RSA output, and both Encrypt and Decrypt echo the
     * EncryptionAlgorithm. Checked against real AWS in us-east-1.
     */
    @Test
    void rsaOaepEncryptDecryptRoundTripThroughJsonHandler() {
        String keyId = createRsaEncryptionKey();
        String plaintext = Base64.getEncoder().encodeToString("secret payload".getBytes(StandardCharsets.UTF_8));

        JsonPath encryptResponse = given()
                .header("X-Amz-Target", "TrentService.Encrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Plaintext\":\"%s\",\"EncryptionAlgorithm\":\"RSAES_OAEP_SHA_256\"}"
                        .formatted(keyId, plaintext))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyId", startsWith("arn:aws:kms:"))
                .body("EncryptionAlgorithm", equalTo("RSAES_OAEP_SHA_256"))
                .extract().jsonPath();

        String ciphertext = encryptResponse.getString("CiphertextBlob");
        assertEquals(256, Base64.getDecoder().decode(ciphertext).length);

        given()
                .header("X-Amz-Target", "TrentService.Decrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"CiphertextBlob\":\"%s\",\"EncryptionAlgorithm\":\"RSAES_OAEP_SHA_256\"}"
                        .formatted(keyId, ciphertext))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Plaintext", equalTo(plaintext))
                .body("KeyId", startsWith("arn:aws:kms:"))
                .body("EncryptionAlgorithm", equalTo("RSAES_OAEP_SHA_256"));
    }

    /**
     * The envelope pattern from issue #3024: only the encrypting side holds the public key from
     * GetPublicKey, encrypts locally with RSA-OAEP, and Decrypt accepts that ciphertext. Real
     * AWS returns the plaintext here.
     */
    @Test
    void decryptAcceptsRsaOaepCiphertextMadeWithGetPublicKey() throws Exception {
        String keyId = createRsaEncryptionKey();

        String publicKeyBase64 = given()
                .header("X-Amz-Target", "TrentService.GetPublicKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"" + keyId + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("KeySpec", equalTo("RSA_2048"))
                .body("KeyUsage", equalTo("ENCRYPT_DECRYPT"))
                .body("EncryptionAlgorithms", equalTo(List.of("RSAES_OAEP_SHA_1", "RSAES_OAEP_SHA_256")))
                .extract().path("PublicKey");

        PublicKey publicKey = KeyFactory.getInstance("RSA").generatePublic(
                new X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)));
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.ENCRYPT_MODE, publicKey, new OAEPParameterSpec(
                "SHA-256", "MGF1", MGF1ParameterSpec.SHA256,
                PSource.PSpecified.DEFAULT));
        byte[] localCiphertext = cipher.doFinal("secret payload".getBytes(StandardCharsets.UTF_8));

        given()
                .header("X-Amz-Target", "TrentService.Decrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"CiphertextBlob\":\"%s\",\"EncryptionAlgorithm\":\"RSAES_OAEP_SHA_256\"}"
                        .formatted(keyId, Base64.getEncoder().encodeToString(localCiphertext)))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Plaintext", equalTo(Base64.getEncoder()
                        .encodeToString("secret payload".getBytes(StandardCharsets.UTF_8))));
    }

    /**
     * Real KMS rejects Encrypt on an RSA key when EncryptionAlgorithm is left at its
     * SYMMETRIC_DEFAULT default: InvalidKeyUsageException with this exact message.
     */
    @Test
    void rsaEncryptWithDefaultAlgorithmReturnsInvalidKeyUsage() {
        String keyId = createRsaEncryptionKey();
        String plaintext = Base64.getEncoder().encodeToString("secret payload".getBytes(StandardCharsets.UTF_8));

        given()
                .header("X-Amz-Target", "TrentService.Encrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Plaintext\":\"%s\"}".formatted(keyId, plaintext))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidKeyUsageException"))
                .body("message", equalTo("Algorithm SYMMETRIC_DEFAULT is incompatible with key spec RSA_2048."));
    }

    /**
     * The Decrypt-side twin of the test above, with the algorithm left at its default.
     * Real KMS parses the ciphertext before comparing the defaulted SYMMETRIC_DEFAULT
     * algorithm with the named key's spec, so a raw RSA ciphertext answers
     * InvalidCiphertextException, measured against real AWS in us-east-1.
     */
    @Test
    void rsaDecryptWithDefaultAlgorithmReturnsInvalidCiphertext() {
        String keyId = createRsaEncryptionKey();
        String plaintext = Base64.getEncoder().encodeToString("secret payload".getBytes(StandardCharsets.UTF_8));

        String ciphertext = given()
                .header("X-Amz-Target", "TrentService.Encrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Plaintext\":\"%s\",\"EncryptionAlgorithm\":\"RSAES_OAEP_SHA_256\"}"
                        .formatted(keyId, plaintext))
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CiphertextBlob");

        given()
                .header("X-Amz-Target", "TrentService.Decrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"CiphertextBlob\":\"%s\"}".formatted(keyId, ciphertext))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidCiphertextException"));
    }

    /**
     * ReEncrypt threads SourceEncryptionAlgorithm and DestinationEncryptionAlgorithm
     * independently. Re-wrapping a symmetric ciphertext under an RSA key makes the two
     * response fields differ, which pins the source/destination wiring.
     */
    @Test
    void reEncryptFromSymmetricToRsaEchoesBothAlgorithms() {
        String symmetricKeyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\":\"symmetric source\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");
        String rsaKeyId = createRsaEncryptionKey();
        String plaintext = Base64.getEncoder().encodeToString("secret payload".getBytes(StandardCharsets.UTF_8));

        String symmetricCiphertext = given()
                .header("X-Amz-Target", "TrentService.Encrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Plaintext\":\"%s\"}".formatted(symmetricKeyId, plaintext))
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CiphertextBlob");

        JsonPath reEncryptResponse = given()
                .header("X-Amz-Target", "TrentService.ReEncrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body(("{\"CiphertextBlob\":\"%s\",\"SourceKeyId\":\"%s\",\"DestinationKeyId\":\"%s\","
                        + "\"DestinationEncryptionAlgorithm\":\"RSAES_OAEP_SHA_256\"}")
                        .formatted(symmetricCiphertext, symmetricKeyId, rsaKeyId))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyId", startsWith("arn:aws:kms:"))
                .body("SourceKeyId", startsWith("arn:aws:kms:"))
                .body("SourceEncryptionAlgorithm", equalTo("SYMMETRIC_DEFAULT"))
                .body("DestinationEncryptionAlgorithm", equalTo("RSAES_OAEP_SHA_256"))
                .extract().jsonPath();

        String rsaCiphertext = reEncryptResponse.getString("CiphertextBlob");
        assertEquals(256, Base64.getDecoder().decode(rsaCiphertext).length);

        given()
                .header("X-Amz-Target", "TrentService.Decrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"CiphertextBlob\":\"%s\",\"EncryptionAlgorithm\":\"RSAES_OAEP_SHA_256\"}"
                        .formatted(rsaKeyId, rsaCiphertext))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("Plaintext", equalTo(plaintext));
    }

    private String createRsaEncryptionKey() {
        return given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyUsage\":\"ENCRYPT_DECRYPT\",\"KeySpec\":\"RSA_2048\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");
    }

    @Test
    void importKeyMaterialRoundTripEnablesAnExternalKey() throws Exception {
        String keyId = createExternalSymmetricKey();

        describeKey(keyId)
                .body("KeyMetadata.Origin", equalTo("EXTERNAL"))
                .body("KeyMetadata.KeyState", equalTo("PendingImport"))
                .body("KeyMetadata.Enabled", equalTo(false));

        given()
                .header("X-Amz-Target", "TrentService.Encrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Plaintext\":\"%s\"}"
                        .formatted(keyId, Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8))))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("KMSInvalidStateException"));

        JsonPath parameters = given()
                .header("X-Amz-Target", "TrentService.GetParametersForImport")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"WrappingAlgorithm\":\"RSAES_OAEP_SHA_256\",\"WrappingKeySpec\":\"RSA_2048\"}"
                        .formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyId", startsWith("arn:aws:kms:"))
                .body("PublicKey", notNullValue())
                .body("ImportToken", notNullValue())
                .body("ParametersValidTo", notNullValue())
                .extract().jsonPath();

        byte[] material = new byte[32];
        Arrays.fill(material, (byte) 11);
        String wrapped = Base64.getEncoder().encodeToString(
                wrapWithRsaOaepSha256(parameters.getString("PublicKey"), material));

        given()
                .header("X-Amz-Target", "TrentService.ImportKeyMaterial")
                .contentType(KMS_CONTENT_TYPE)
                .body(("{\"KeyId\":\"%s\",\"ImportToken\":\"%s\",\"EncryptedKeyMaterial\":\"%s\","
                        + "\"ExpirationModel\":\"KEY_MATERIAL_DOES_NOT_EXPIRE\"}")
                        .formatted(keyId, parameters.getString("ImportToken"), wrapped))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyId", startsWith("arn:aws:kms:"))
                .body("KeyMaterialId", matchesPattern("[a-f0-9]{64}"));

        describeKey(keyId)
                .body("KeyMetadata.KeyState", equalTo("Enabled"))
                .body("KeyMetadata.Enabled", equalTo(true))
                .body("KeyMetadata.Origin", equalTo("EXTERNAL"))
                .body("KeyMetadata.ExpirationModel", equalTo("KEY_MATERIAL_DOES_NOT_EXPIRE"))
                .body("KeyMetadata", not(hasKey("ValidTo")));

        given()
                .header("X-Amz-Target", "TrentService.Encrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"Plaintext\":\"%s\"}"
                        .formatted(keyId, Base64.getEncoder().encodeToString("hello".getBytes(StandardCharsets.UTF_8))))
                .when().post("/")
                .then().statusCode(200);
    }

    @Test
    void deleteImportedKeyMaterialReturnsTheKeyToPendingImport() throws Exception {
        String keyId = createExternalSymmetricKey();
        importFreshMaterial(keyId);

        given()
                .header("X-Amz-Target", "TrentService.DeleteImportedKeyMaterial")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\"}".formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyId", startsWith("arn:aws:kms:"))
                .body("KeyMaterialId", matchesPattern("[a-f0-9]{64}"));

        describeKey(keyId)
                .body("KeyMetadata.KeyState", equalTo("PendingImport"))
                .body("KeyMetadata.Enabled", equalTo(false))
                .body("KeyMetadata", not(hasKey("ExpirationModel")));
    }

    @Test
    void describeKeyReportsAwsKmsOriginForAnOrdinaryKey() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");

        describeKey(keyId)
                .body("KeyMetadata.Origin", equalTo("AWS_KMS"))
                .body("KeyMetadata", not(hasKey("ExpirationModel")))
                .body("KeyMetadata", not(hasKey("ValidTo")));
    }

    @Test
    void rsaImportRoundTripDerivesThePublicKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair importedKeyPair = generator.generateKeyPair();

        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Origin\":\"EXTERNAL\",\"KeyUsage\":\"SIGN_VERIFY\",\"KeySpec\":\"RSA_2048\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.KeyState", equalTo("PendingImport"))
                .extract().path("KeyMetadata.KeyId");

        JsonPath parameters = given()
                .header("X-Amz-Target", "TrentService.GetParametersForImport")
                .contentType(KMS_CONTENT_TYPE)
                .body(("{\"KeyId\":\"%s\",\"WrappingAlgorithm\":\"RSA_AES_KEY_WRAP_SHA_256\","
                        + "\"WrappingKeySpec\":\"RSA_2048\"}").formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().jsonPath();

        String wrapped = Base64.getEncoder().encodeToString(wrapWithRsaAesSha256(
                parameters.getString("PublicKey"), importedKeyPair.getPrivate().getEncoded()));
        given()
                .header("X-Amz-Target", "TrentService.ImportKeyMaterial")
                .contentType(KMS_CONTENT_TYPE)
                .body(("{\"KeyId\":\"%s\",\"ImportToken\":\"%s\",\"EncryptedKeyMaterial\":\"%s\","
                        + "\"ExpirationModel\":\"KEY_MATERIAL_DOES_NOT_EXPIRE\"}")
                        .formatted(keyId, parameters.getString("ImportToken"), wrapped))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyMaterialId", matchesPattern("[a-f0-9]{64}"));

        String publicKey = given()
                .header("X-Amz-Target", "TrentService.GetPublicKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\"}".formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeySpec", equalTo("RSA_2048"))
                .body("KeyUsage", equalTo("SIGN_VERIFY"))
                .extract().path("PublicKey");

        assertEquals(Base64.getEncoder().encodeToString(importedKeyPair.getPublic().getEncoded()), publicKey);
        describeKey(keyId)
                .body("KeyMetadata.KeyState", equalTo("Enabled"))
                .body("KeyMetadata.Enabled", equalTo(true));
    }

    @Test
    void eccImportRoundTripDerivesThePublicKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair importedKeyPair = generator.generateKeyPair();

        String keyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Origin\":\"EXTERNAL\",\"KeyUsage\":\"SIGN_VERIFY\",\"KeySpec\":\"ECC_NIST_P256\"}")
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyMetadata.KeyState", equalTo("PendingImport"))
                .extract().path("KeyMetadata.KeyId");

        JsonPath parameters = given()
                .header("X-Amz-Target", "TrentService.GetParametersForImport")
                .contentType(KMS_CONTENT_TYPE)
                .body(("{\"KeyId\":\"%s\",\"WrappingAlgorithm\":\"RSA_AES_KEY_WRAP_SHA_256\","
                        + "\"WrappingKeySpec\":\"RSA_2048\"}").formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(200)
                .extract().jsonPath();

        String wrapped = Base64.getEncoder().encodeToString(wrapWithRsaAesSha256(
                parameters.getString("PublicKey"), importedKeyPair.getPrivate().getEncoded()));
        given()
                .header("X-Amz-Target", "TrentService.ImportKeyMaterial")
                .contentType(KMS_CONTENT_TYPE)
                .body(("{\"KeyId\":\"%s\",\"ImportToken\":\"%s\",\"EncryptedKeyMaterial\":\"%s\","
                        + "\"ExpirationModel\":\"KEY_MATERIAL_DOES_NOT_EXPIRE\"}")
                        .formatted(keyId, parameters.getString("ImportToken"), wrapped))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeyMaterialId", matchesPattern("[a-f0-9]{64}"));

        String publicKey = given()
                .header("X-Amz-Target", "TrentService.GetPublicKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\"}".formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(200)
                .body("KeySpec", equalTo("ECC_NIST_P256"))
                .body("KeyUsage", equalTo("SIGN_VERIFY"))
                .extract().path("PublicKey");

        assertEquals(Base64.getEncoder().encodeToString(importedKeyPair.getPublic().getEncoded()), publicKey);
        describeKey(keyId)
                .body("KeyMetadata.KeyState", equalTo("Enabled"))
                .body("KeyMetadata.Enabled", equalTo(true));
    }

    @Test
    void aDeprecatedWrappingAlgorithmIsRejected() {
        String keyId = createExternalSymmetricKey();

        given()
                .header("X-Amz-Target", "TrentService.GetParametersForImport")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"WrappingAlgorithm\":\"RSAES_PKCS1_V1_5\",\"WrappingKeySpec\":\"RSA_2048\"}"
                        .formatted(keyId))
                .when().post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("UnsupportedOperationException"));
    }

    private String createExternalSymmetricKey() {
        return given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Origin\":\"EXTERNAL\",\"Description\":\"external key\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("KeyMetadata.KeyId");
    }

    private ValidatableResponse describeKey(String keyId) {
        return given()
                .header("X-Amz-Target", "TrentService.DescribeKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\"}".formatted(keyId))
                .when().post("/")
                .then().statusCode(200);
    }

    private void importFreshMaterial(String keyId) throws Exception {
        JsonPath parameters = given()
                .header("X-Amz-Target", "TrentService.GetParametersForImport")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\":\"%s\",\"WrappingAlgorithm\":\"RSAES_OAEP_SHA_256\",\"WrappingKeySpec\":\"RSA_2048\"}"
                        .formatted(keyId))
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath();

        byte[] material = new byte[32];
        Arrays.fill(material, (byte) 3);
        String wrapped = Base64.getEncoder().encodeToString(
                wrapWithRsaOaepSha256(parameters.getString("PublicKey"), material));

        given()
                .header("X-Amz-Target", "TrentService.ImportKeyMaterial")
                .contentType(KMS_CONTENT_TYPE)
                .body(("{\"KeyId\":\"%s\",\"ImportToken\":\"%s\",\"EncryptedKeyMaterial\":\"%s\","
                        + "\"ExpirationModel\":\"KEY_MATERIAL_DOES_NOT_EXPIRE\"}")
                        .formatted(keyId, parameters.getString("ImportToken"), wrapped))
                .when().post("/")
                .then().statusCode(200);
    }

    /**
     * The alias/aws/* keys, over the wire. DescribeKey's KeyManager was a constant "CUSTOMER"
     * before these keys existed, so an AWS managed key has to be asked for through the handler
     * to prove the field now tracks the key rather than the code path.
     */
    @Test
    void listAliasesExposesTheAwsManagedAliasesWithTargetKeys() {
        JsonPath aliases = given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath();

        List<String> names = aliases.getList("Aliases.AliasName");
        assertTrue(names.contains("alias/aws/s3"), "alias/aws/s3 missing from " + names);
        assertTrue(names.contains("alias/aws/ebs"), "alias/aws/ebs missing from " + names);

        int index = names.indexOf("alias/aws/s3");
        String targetKeyId = aliases.getList("Aliases.TargetKeyId", String.class).get(index);
        assertNotNull(targetKeyId, "alias/aws/s3 resolves to nothing");
        assertFalse(targetKeyId.isBlank(), "alias/aws/s3 resolves to nothing");
        assertTrue(aliases.getList("Aliases.AliasArn", String.class).get(index).endsWith(":alias/aws/s3"));
    }

    @Test
    void describeKeyReportsKeyManagerPerKey() {
        given()
                .header("X-Amz-Target", "TrentService.DescribeKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\": \"alias/aws/s3\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("KeyMetadata.KeyManager", equalTo("AWS"))
                .body("KeyMetadata.Enabled", equalTo(true))
                .body("KeyMetadata.KeyState", equalTo("Enabled"));

        String customerKeyId = given()
                .header("X-Amz-Target", "TrentService.CreateKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"Description\": \"customer managed\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.DescribeKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\": \"" + customerKeyId + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("KeyMetadata.KeyManager", equalTo("CUSTOMER"));
    }

    /**
     * The lookup a module actually performs: encrypt under the service default key and read it
     * back. A resolvable alias whose key could not encrypt would satisfy DescribeKey and still
     * fail the caller.
     */
    @Test
    void encryptsAndDecryptsUnderAnAwsManagedAlias() {
        String ciphertext = given()
                .header("X-Amz-Target", "TrentService.Encrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\": \"alias/aws/secretsmanager\", \"Plaintext\": \""
                        + Base64.getEncoder().encodeToString("default key payload".getBytes(StandardCharsets.UTF_8))
                        + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("CiphertextBlob");

        String plaintext = given()
                .header("X-Amz-Target", "TrentService.Decrypt")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"CiphertextBlob\": \"" + ciphertext + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("Plaintext");

        assertEquals("default key payload",
                new String(Base64.getDecoder().decode(plaintext), StandardCharsets.UTF_8));
    }

    /**
     * CreateAlias must not hand an AWS managed key a second alias. AWS excludes them as a target,
     * so accepting one here would make a template succeed against Floci and fail against AWS,
     * which is the one failure mode nothing downstream reports.
     */
    @Test
    void refusesToPointACustomerAliasAtAnAwsManagedKey() {
        // By its key ARN, as the target takes no alias.
        String managedKeyArn = callKms("DescribeKey", "{\"KeyId\": \"alias/aws/s3\"}")
                .then().statusCode(200)
                .extract().path("KeyMetadata.Arn");
        given()
                .header("X-Amz-Target", "TrentService.CreateAlias")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"AliasName\": \"alias/borrowed-from-aws\", \"TargetKeyId\": \"%s\"}".formatted(managedKeyArn))
                .when().post("/")
                .then().statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", startsWith("User is not authorized to perform kms:CreateAlias on "));

        given()
                .header("X-Amz-Target", "TrentService.ListAliases")
                .contentType(KMS_CONTENT_TYPE)
                .body("{}")
                .when().post("/")
                .then().statusCode(200)
                .body("Aliases.AliasName", not(hasItem("alias/borrowed-from-aws")));
    }

    /**
     * An AWS managed key is AWS's, not the account's. ScheduleKeyDeletion takes a key id rather
     * than an alias, so the refusal has to be reached through the id the alias resolves to.
     */
    @Test
    void refusesToScheduleDeletionOfAnAwsManagedKey() {
        String keyId = given()
                .header("X-Amz-Target", "TrentService.DescribeKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\": \"alias/aws/ebs\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().jsonPath().getString("KeyMetadata.KeyId");

        given()
                .header("X-Amz-Target", "TrentService.ScheduleKeyDeletion")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\": \"" + keyId + "\", \"PendingWindowInDays\": 7}")
                .when().post("/")
                .then().statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", startsWith("User is not authorized to perform kms:ScheduleKeyDeletion on "));

        given()
                .header("X-Amz-Target", "TrentService.DescribeKey")
                .contentType(KMS_CONTENT_TYPE)
                .body("{\"KeyId\": \"" + keyId + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .body("KeyMetadata.KeyState", equalTo("Enabled"));
    }

    @Test
    void operationsWithoutOutputReturnEmptyBody() {
        String keyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String otherKeyArn = createKeyArn("SYMMETRIC_DEFAULT", "ENCRYPT_DECRYPT");
        String keyBody = "{\"KeyId\":\"%s\"}".formatted(keyArn);
        String grantBody = """
                {"KeyId":"%s","GranteePrincipal":"arn:aws:iam::000000000000:user/grantee","Operations":["Encrypt"]}
                """.formatted(keyArn);
        String revokableGrantId = callKms("CreateGrant", grantBody).then().statusCode(200).extract().path("GrantId");
        String retirableGrantToken = callKms("CreateGrant", grantBody).then().statusCode(200).extract().path("GrantToken");

        assertEmptyBody("DisableKey", keyBody);
        assertEmptyBody("EnableKey", keyBody);
        assertEmptyBody("EnableKeyRotation", keyBody);
        assertEmptyBody("DisableKeyRotation", keyBody);
        assertEmptyBody("UpdateKeyDescription",
                "{\"KeyId\":\"%s\",\"Description\":\"updated\"}".formatted(keyArn));
        assertEmptyBody("PutKeyPolicy", """
                {"KeyId":"%s","PolicyName":"default","Policy":"{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[]}"}
                """.formatted(keyArn));
        assertEmptyBody("TagResource",
                "{\"KeyId\":\"%s\",\"Tags\":[{\"TagKey\":\"env\",\"TagValue\":\"test\"}]}".formatted(keyArn));
        assertEmptyBody("UntagResource", "{\"KeyId\":\"%s\",\"TagKeys\":[\"env\"]}".formatted(keyArn));
        assertEmptyBody("CreateAlias",
                "{\"AliasName\":\"alias/empty-body\",\"TargetKeyId\":\"%s\"}".formatted(keyArn));
        assertEmptyBody("UpdateAlias",
                "{\"AliasName\":\"alias/empty-body\",\"TargetKeyId\":\"%s\"}".formatted(otherKeyArn));
        assertEmptyBody("DeleteAlias", "{\"AliasName\":\"alias/empty-body\"}");
        assertEmptyBody("RevokeGrant",
                "{\"KeyId\":\"%s\",\"GrantId\":\"%s\"}".formatted(keyArn, revokableGrantId));
        assertEmptyBody("RetireGrant", "{\"GrantToken\":\"%s\"}".formatted(retirableGrantToken));
    }

    private static void assertEmptyBody(String operation, String body) {
        callKms(operation, body).then()
                .statusCode(200)
                .body(emptyString());
    }

    /**
     * Wraps key material exactly as a caller would: the point of the round trip is that the
     * emulator unwraps what a standard RSAES-OAEP-SHA-256 client produces, not a shape of its own.
     */
    private static byte[] wrapWithRsaOaepSha256(String publicKeyEncoded, byte[] material) throws Exception {
        PublicKey wrappingKey = KeyFactory.getInstance("RSA")
                .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyEncoded)));
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey, new OAEPParameterSpec("SHA-256", "MGF1",
                new MGF1ParameterSpec("SHA-256"), PSource.PSpecified.DEFAULT));
        return cipher.doFinal(material);
    }

    private static byte[] wrapWithRsaAesSha256(String publicKeyEncoded, byte[] material) throws Exception {
        byte[] aesKeyBytes = new byte[32];
        Arrays.fill(aesKeyBytes, (byte) 23);
        Cipher aesKwp = Cipher.getInstance("AES/KWP/NoPadding");
        aesKwp.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKeyBytes, "AES"));
        byte[] wrappedMaterial = aesKwp.doFinal(material);
        byte[] wrappedAesKey = wrapWithRsaOaepSha256(publicKeyEncoded, aesKeyBytes);

        byte[] payload = Arrays.copyOf(wrappedAesKey, wrappedAesKey.length + wrappedMaterial.length);
        System.arraycopy(wrappedMaterial, 0, payload, wrappedAesKey.length, wrappedMaterial.length);
        return payload;
    }
}
