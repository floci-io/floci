package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The shape AMP's ValidationException takes for a refused member, asserted alike by the AMP tests. */
final class ApsValidationAssertions {

    private ApsValidationAssertions() {
    }

    /**
     * Asserts {@code refused} is the ValidationException of the member {@code field}: 400, FIELD_VALIDATION_FAILED and
     * the member in fieldList with the refusal's message.
     */
    static void assertInvalidField(String field, AwsException refused) {
        assertEquals("ValidationException", refused.getErrorCode(), field);
        assertEquals(400, refused.getHttpStatus(), field);
        assertEquals(Map.of("reason", "FIELD_VALIDATION_FAILED", "fieldList",
                List.of(Map.of("name", field, "message", refused.getMessage()))), refused.getExtendedData(), field);
    }
}
