package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.NitroAttestation;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * With {@code iam.enforcement-enabled=true}, the {@code kms:RecipientAttestation} keys hold what the verified
 * attestation document of a request's {@code Recipient} gives them, as the KMS developer guide's pages on attested
 * platforms say: "If the request does not include a valid attestation document [...], permission is denied because this
 * condition is not satisfied."
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class KmsAttestationEnforcementIntegrationTest {

    private static final String ACCOUNT = "111111111111";
    private static final String IMAGE = "ab".repeat(48);
    private static byte[] publicKey;

    @ConfigProperty(name = "floci.services.kms.attestation.trusted-root-certificates-path")
    String trustedRoot;

    @TestHTTPResource
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private NitroAttestation nitro;

    @BeforeAll
    static void createEnclaveKey() throws GeneralSecurityException {
        RestAssuredJsonUtils.configureAwsContentTypes();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        publicKey = generator.generateKeyPair().getPublic().getEncoded();
    }

    @BeforeEach
    void loadTrustedRoot() {
        nitro = NitroAttestation.load(trustedRoot);
    }

    @Test
    void aKeyIsUsedForTheEnclaveOfTheImageThePolicyNamesAlone() {
        String key = createKey("");
        Session session = allowedWhere("StringEqualsIgnoreCase", "kms:RecipientAttestation:ImageSha384", IMAGE);

        dataKey(session, key, "").then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
        dataKey(session, key, enclave(nitro, 0, 0xcd)).then().statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        dataKey(session, key, enclave(NitroAttestation.create(), 0, 0xab)).then().statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));
        // The register's value in plain JSON, which nothing signed.
        dataKey(session, key, ", \"Recipient\": {\"AttestationDocument\": \"{\\\"pcrs\\\":{\\\"0\\\":\\\"" + IMAGE
                + "\\\"}}\"}").then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
        dataKey(session, key, enclave(nitro, 0, 0xab)).then().statusCode(200)
                .body("CiphertextForRecipient", notNullValue()).body("Plaintext", nullValue());
    }

    @Test
    void eachPlatformsRegistersAreItsOwnKeys() {
        Session session = allowedWhere("StringEquals", "kms:RecipientAttestation:NitroTPMPCR4", "04".repeat(48));
        String random = "{\"NumberOfBytes\": 16%s}";

        keyCall(session, "GenerateRandom", random.formatted(enclave(nitro, 4, 0x04)))
                .then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
        keyCall(session, "GenerateRandom", random.formatted(recipient(nitro, "nitrotpm_pcrs", 4, 0x04, Instant.now())))
                .then().statusCode(200).body("CiphertextForRecipient", notNullValue());
    }

    @Test
    void aPolicyBoundsTheDocumentsAge() {
        String key = createKey("");
        Session session = allowedWhere("NumericLessThan", "kms:RecipientAttestationDocumentAgeInSeconds", "100");

        dataKey(session, key, recipient(nitro, "pcrs", 0, 1, Instant.now().minusSeconds(200)))
                .then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
        dataKey(session, key, recipient(nitro, "pcrs", 0, 1, Instant.now().minusSeconds(5)))
                .then().statusCode(200);
    }

    @Test
    void aSharedSecretIsDerivedForAnImageItsServiceSigned() {
        String key = createKey(", \"KeyUsage\": \"KEY_AGREEMENT\", \"KeySpec\": \"ECC_NIST_P256\"");
        String peer = accountCall("GetPublicKey", "{\"KeyId\": \"" + key + "\"}").then().statusCode(200)
                .extract().path("PublicKey");
        Session session = allowedWhere("StringEquals", "kms:RecipientAttestation:PCR8:ServiceName",
                "ecs.amazonaws.com");
        String request = "{\"KeyId\": \"" + key + "\", \"KeyAgreementAlgorithm\": \"ECDH\", \"PublicKey\": \"" + peer
                + "\"%s}";

        keyCall(session, "DeriveSharedSecret", request.formatted(enclave(nitro, 8, 0x09)))
                .then().statusCode(400).body("__type", equalTo("AccessDeniedException"));
        keyCall(session, "DeriveSharedSecret", request.formatted(enclave(nitro, 8, 0x08)))
                .then().statusCode(200).body("CiphertextForRecipient", notNullValue())
                .body("SharedSecret", nullValue());
    }

    /** With no condition on it, a document KMS does not take is the operation's to refuse. */
    @Test
    void anAllowedRequestWithADocumentOfAnotherRootIsRefusedAsInvalid() {
        String key = createKey("");

        accountCall("GenerateDataKey", "{\"KeyId\": \"" + key + "\", \"KeySpec\": \"AES_256\""
                + enclave(NitroAttestation.create(), 0, 0xab) + "}")
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
    }

    private static String enclave(NitroAttestation signer, int register, int fill) {
        return recipient(signer, "pcrs", register, fill, Instant.now());
    }

    /** A request's {@code Recipient}, led by a comma, whose document holds one register. */
    private static String recipient(NitroAttestation signer, String field, int register, int fill, Instant signedAt) {
        byte[] document = signer.sign(NitroAttestation.document(field,
                Map.of(register, NitroAttestation.register(fill)), signedAt, publicKey));
        return ", \"Recipient\": {\"KeyEncryptionAlgorithm\": \"RSAES_OAEP_SHA_256\", \"AttestationDocument\": \""
                + Base64.getEncoder().encodeToString(document) + "\"}";
    }

    private Session allowedWhere(String operator, String key, String value) {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "kms-attested-" + UUID.randomUUID().toString().substring(0, 8), """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                          "Action":["kms:GenerateDataKey","kms:GenerateRandom","kms:DeriveSharedSecret"],
                          "Resource":"*","Condition":{"%s":{"%s":"%s"}}}]}""".formatted(operator, key, value));
        return EnforcementFixtures.assumeRole(baseUri.getPort(), ACCOUNT, role);
    }

    private String createKey(String members) {
        return accountCall("CreateKey", "{\"Description\": \"kms-attestation\"" + members + "}")
                .then().statusCode(200).extract().path("KeyMetadata.Arn");
    }

    private static Response dataKey(Session session, String key, String recipient) {
        return keyCall(session, "GenerateDataKey", "{\"KeyId\": \"" + key + "\", \"KeySpec\": \"AES_256\""
                + recipient + "}");
    }

    private Response accountCall(String action, String body) {
        return given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "kms"))
                .header("X-Amz-Target", "TrentService." + action)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/");
    }

    private static Response keyCall(Session session, String action, String body) {
        return given().header("Authorization", auth(session.accessKeyId(), "kms"))
                .header("X-Amz-Security-Token", session.sessionToken())
                .header("X-Amz-Target", "TrentService." + action)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/");
    }
}
