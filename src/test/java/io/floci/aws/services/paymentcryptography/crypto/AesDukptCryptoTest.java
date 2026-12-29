package io.floci.aws.services.paymentcryptography.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The AES DUKPT derivation, against the test vectors ANSI publishes as a supplement to X9.24-3. */
class AesDukptCryptoTest {

    private static final String BDK_128 = "FEDCBA9876543210F1F1F1F1F1F1F1F1";
    private static final String BDK_256 = BDK_128 + BDK_128;
    private static final String DEVICE = "1234567890123456";

    @ParameterizedTest
    @CsvSource({
            BDK_128 + ", 1273671EA26AC29AFA4D1084127652A1",
            BDK_256 + ", CE9CE0C101D1138F97FB6CAD4DF045A7083D4EAE2D35A31789D01CCF0949550F"
    })
    void theInitialKeyIsTheOneOfTheStandard(String bdk, String key) {
        assertEquals(key, hex(AesDukptCrypto.deriveInitialKey(bytes(bdk), DEVICE + "00000001")));
    }

    @ParameterizedTest
    @CsvSource({
            BDK_128 + ", 00000001, 4F21B565BAD9835E112B6465635EAE44",
            BDK_128 + ", 00000002, 2F34D68DE10F68D38091A73B9E7C437C",
            BDK_128 + ", 00000003, 031504E530365CF81264238540518318",
            BDK_128 + ", 00000007, A8253CEED9AC042C54F75D35C8352278",
            BDK_128 + ", 0001FFFE, E21E8C8D347F8561A2BE752DAA85A111",
            BDK_128 + ", 00020001, 692C8EA4013645135B36497131DF9D2C",
            BDK_256 + ", 00020001, 44110A1102748D4A3AC326F53D8CAC650212590CA7126D54546DDE0F20E89CEE"
    })
    void theTransactionKeyIsTheOneOfTheStandard(String bdk, String counter, String key) {
        assertEquals(key, hex(AesDukptCrypto.deriveTransactionKey(bytes(bdk), DEVICE + counter)));
    }

    @ParameterizedTest
    @CsvSource({
            BDK_128 + ", 00000001, AES_128, A2DC23DE6FDE0824A2BC321E08E4B8B7",
            BDK_128 + ", 00000003, AES_128, A5DF7D9D800CA769766F0C77CA4E6E6C",
            BDK_128 + ", 00000008, AES_128, 6FD572E5D59E618875F193484F9178FB",
            BDK_256 + ", 00000001, AES_128, F04A1FABD4176E15490CEC82E217A96D",
            BDK_256 + ", 00000001, AES_256, 61DABDF4B340CF461EE860B1D1AB55357142BD2D6977306859CF49AEFE8F1549"
    })
    void theMacGenerationKeyIsTheOneOfTheStandard(String bdk, String counter, AesDukptCrypto.KeyType type,
                                                  String key) {
        assertEquals(key, hex(AesDukptCrypto.macKey(bytes(bdk), DEVICE + counter,
                AesDukptCrypto.MacUsage.GENERATION, type)));
    }

    @Test
    void aCounterOfZeroHasNoTransaction() {
        assertThrows(IllegalArgumentException.class,
                () -> AesDukptCrypto.deriveTransactionKey(bytes(BDK_128), DEVICE + "00000000"));
    }

    private static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().withUpperCase().formatHex(bytes);
    }
}
