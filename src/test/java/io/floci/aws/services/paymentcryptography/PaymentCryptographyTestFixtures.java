package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The builders the payment cryptography tests share.
 *
 * <p>A key and a request are built the same way whichever operation is under test, so
 * they are built here once. A change to how they are built is then a change in one
 * place.
 */
final class PaymentCryptographyTestFixtures {

    /** The cross-account grant the reference's own page shows. */
    static final String CROSS_ACCOUNT_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
             "Principal":{"AWS":"arn:aws:iam::111122223333:role/ExampleRole"},
             "Action":["payment-cryptography:GenerateCardValidationData",
              "payment-cryptography:VerifyCardValidationData"],"Resource":"*"}]}""";

    private PaymentCryptographyTestFixtures() {
    }

    /**
     * The members the parameters of an operation fill.
     *
     * <p>The import and the export fill members of the same names but not the same
     * members, and the test classes that serve them ask for the same table, so it is
     * here.
     *
     * @param operation the operation the parameters are for
     * @param materialType the material type the parameters are for
     * @param tokenMember the member the token is in
     * @param algorithmMember the member the algorithm is in
     * @param certificateMember the member the certificate is in
     * @param chainMember the member the certificate chain is in
     */
    record ParameterMembers(String operation, String materialType, String tokenMember,
            String algorithmMember, String certificateMember, String chainMember) {
    }

    /** The members the parameters of the import fill. */
    static final ParameterMembers IMPORT_PARAMETERS = new ParameterMembers("Import",
            "KEY_CRYPTOGRAM", "ImportToken", "WrappingKeyAlgorithm", "WrappingKeyCertificate",
            "WrappingKeyCertificateChain");

    /** The members the parameters of the export fill. */
    static final ParameterMembers EXPORT_PARAMETERS = new ParameterMembers("Export",
            "TR34_KEY_BLOCK", "ExportToken", "SigningKeyAlgorithm", "SigningKeyCertificate",
            "SigningKeyCertificateChain");

    /**
     * A key of the algorithm and the usage, with the modes of use the test names.
     *
     * @param service the service the key is made in
     * @param algorithm the key's algorithm
     * @param usage the key's usage
     * @param modes the modes of use the key allows
     * @return the key that was made
     */
    static PaymentCryptographyKey createKey(PaymentCryptographyService service, String algorithm,
                                            String usage, String... modes) {
        return key(service, algorithm, usage, true, modes);
    }

    /**
     * A key that was made disabled, and may therefore not be used.
     *
     * @param service the service the key is made in
     * @param algorithm the key's algorithm
     * @param usage the key's usage
     * @param modes the modes of use the key allows
     * @return the key that was made
     */
    static PaymentCryptographyKey createDisabledKey(PaymentCryptographyService service, String algorithm,
                                                     String usage, String... modes) {
        return key(service, algorithm, usage, false, modes);
    }

    private static PaymentCryptographyKey key(PaymentCryptographyService service, String algorithm,
                                               String usage, boolean enabled, String... modes) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("KeyAlgorithm", algorithm);
        attributes.put("KeyClass", "SYMMETRIC_KEY");
        attributes.put("KeyUsage", usage);
        Map<String, Boolean> declared = new LinkedHashMap<>();
        for (String mode : modes) {
            declared.put(mode, Boolean.TRUE);
        }
        return service.createKey("us-east-1", attributes, declared, true, enabled, Map.of());
    }

    /**
     * A request body of the members the test names.
     *
     * @param members the members of the request
     * @return the body
     */
    static JsonNode request(Map<String, Object> members) {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode node = mapper.createObjectNode();
        members.forEach((name, value) -> {
            if (value instanceof JsonNode json) {
                node.set(name, json);
            } else if (value instanceof Number number) {
                node.put(name, number.intValue());
            } else {
                node.put(name, String.valueOf(value));
            }
        });
        return node;
    }

    /**
     * Expects the call to be refused as a validation error.
     *
     * @param message what the refusal has to say
     * @param call the call
     */
    static void assertRefused(String message, Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }
}
