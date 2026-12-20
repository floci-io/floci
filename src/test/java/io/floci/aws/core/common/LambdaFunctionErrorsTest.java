package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class LambdaFunctionErrorsTest {

    private static final ObjectReader READER = JacksonConfig.jsonMapper().reader();

    @Test
    void returnsTheTextualErrorMessage() {
        assertEquals("boom", LambdaFunctionErrors.errorMessage(READER,
                "{\"errorMessage\":\"boom\",\"errorType\":\"Error\"}"));
        assertEquals("boom", LambdaFunctionErrors.errorMessage(READER,
                "{\"errorMessage\":\"boom\"}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void returnsNullWhenThePayloadCarriesNoTextualErrorMessage() {
        assertNull(LambdaFunctionErrors.errorMessage(READER, (String) null));
        assertNull(LambdaFunctionErrors.errorMessage(READER, (byte[]) null));
        assertNull(LambdaFunctionErrors.errorMessage(READER, ""));
        assertNull(LambdaFunctionErrors.errorMessage(READER, new byte[0]));
        assertNull(LambdaFunctionErrors.errorMessage(READER, "{}"));
        assertNull(LambdaFunctionErrors.errorMessage(READER, "{\"errorMessage\":null}"));
        assertNull(LambdaFunctionErrors.errorMessage(READER, "{\"errorMessage\":{\"code\":1}}"));
        assertNull(LambdaFunctionErrors.errorMessage(READER, "[\"errorMessage\"]"));
        assertNull(LambdaFunctionErrors.errorMessage(READER, "not json"));
    }

    @Test
    void theCallersReaderDecidesWhatCountsAsJson() {
        ObjectReader strict = READER.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        String trailing = "{\"errorMessage\":\"boom\"} extra";

        assertEquals("boom", LambdaFunctionErrors.errorMessage(READER, trailing));
        assertNull(LambdaFunctionErrors.errorMessage(strict, trailing));
    }
}
