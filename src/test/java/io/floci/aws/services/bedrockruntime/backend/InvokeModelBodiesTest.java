package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The base64 check for InvokeModel image data, which shares the proxy backend's chunked check
 * ({@link BedrockOpenAiTranslator#checkBase64}) and adds the 400 for empty data.
 */
class InvokeModelBodiesTest {

    private static final String MESSAGE = "image source.data must be non-empty base64.";

    @Test
    void requireBase64_acceptsDataSpanningSeveralChunks() {
        String data = Base64.getEncoder().encodeToString(new byte[20_001]);

        assertDoesNotThrow(() -> InvokeModelBodies.requireBase64(data, MESSAGE));
    }

    @Test
    void requireBase64_rejectsABadCharacterAfterTheFirstChunk() {
        StringBuilder data = new StringBuilder(Base64.getEncoder().encodeToString(new byte[24_000]));
        data.setCharAt(17_000, '!');

        AwsException error = assertThrows(AwsException.class,
                () -> InvokeModelBodies.requireBase64(data.toString(), MESSAGE));

        assertEquals(MESSAGE, error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "A", "AA==AAAA", "AA=A", "QUJDé"})
    void requireBase64_rejectsMalformedData(String data) {
        assertThrows(AwsException.class, () -> InvokeModelBodies.requireBase64(data, MESSAGE));
    }

    @Test
    void requireBase64_rejectsPaddingAtTheEndOfAnEarlierChunk() {
        String chunk = "A".repeat(8_188) + "AA==";
        String data = chunk + "AAAA";

        assertThrows(AwsException.class, () -> InvokeModelBodies.requireBase64(data, MESSAGE));
    }
}
