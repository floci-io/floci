package io.floci.aws.services.paymentcryptography;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The members that name a key, checked against the vendored constraints in every published region.
 *
 * <p>The data plane's identifier names a key by its ARN or by an alias, and the identifier of a
 * key on its own names none of them, so a request that carries one is refused.
 */
class PaymentCryptographyDataRequestShapesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String KEY_ID = "0123456789abcdef0123456789abcdef";

    /** An encryption request, which the model asks for the identifier, the plaintext and the attributes of. */
    private static ObjectNode request(String identifier) {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("KeyIdentifier", identifier);
        request.put("PlainText", "00112233445566778899aabbccddeeff");
        request.putObject("EncryptionAttributes").putObject("Symmetric").put("Mode", "CBC");
        return request;
    }

    @Test
    void everyPublishedRegionIsTaken() {
        assertFalse(AwsPartitions.allRegionIds().isEmpty());
        for (String region : AwsPartitions.allRegionIds()) {
            AwsPartition partition = AwsPartitions.forRegion(region).orElseThrow();
            String prefix = "arn:" + partition.id() + ":payment-cryptography:" + region + ":000000000000:";
            String key = prefix + "key/" + KEY_ID;

            assertDoesNotThrow(() -> PaymentCryptographyDataRequestShapes.check(
                    "EncryptData", request(key)), key);
            assertDoesNotThrow(() -> PaymentCryptographyDataRequestShapes.check(
                    "EncryptData", request(prefix + "alias/team/card-key")), region);
            assertDoesNotThrow(() -> PaymentCryptographyDataRequestShapes.check(
                    "EncryptData", request("alias/team/card-key")), region);
        }
    }

    @Test
    void anIdentifierThatNamesNoKeyIsRefused() {
        // The identifier of a key on its own is not the ARN of a key nor an alias, and the
        // model says so.
        AwsException refused = assertThrows(AwsException.class,
                () -> PaymentCryptographyDataRequestShapes.check(
                        "EncryptData", request(KEY_ID)));

        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void theCardOperationsAreCheckedAgainstTheModelToo() {
        // The card operations' constraints are vendored, so a request that names a key by
        // its identifier on its own is refused the way the other operations' is.
        ObjectNode attributes = MAPPER.createObjectNode();
        ObjectNode value = attributes.putObject("CardVerificationValue1");
        value.put("CardExpiryDate", "3003");
        value.put("ServiceCode", "201");
        ObjectNode card = MAPPER.createObjectNode();
        card.put("KeyIdentifier", KEY_ID);
        card.put("PrimaryAccountNumber", "4111111111111111");
        card.set("GenerationAttributes", attributes);

        AwsException refused = assertThrows(AwsException.class,
                () -> PaymentCryptographyDataRequestShapes.check("GenerateCardValidationData", card));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("KeyIdentifier"), refused.getMessage());
    }
}
