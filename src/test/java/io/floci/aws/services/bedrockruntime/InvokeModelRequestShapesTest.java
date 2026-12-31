package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InvokeModelRequestShapesTest {

    /** aws-emulator-evaluation-suite check invoke-model-with-response-stream-trace-value-outside-enum-rejected. */
    static final String VERBOSE_TRACE_REFUSED = "1 validation error detected: Value 'VERBOSE' at 'trace' failed to "
            + "satisfy constraint: Member must satisfy enum value set: [ENABLED, ENABLED_FULL, DISABLED]";

    @ParameterizedTest
    @ValueSource(strings = {"InvokeModel", "InvokeModelWithResponseStream"})
    void checkTrace_refusesAValueOutsideTheEnumAsAwsWordsIt(String operation) {
        AwsException error = assertThrows(AwsException.class,
                () -> InvokeModelRequestShapes.checkTrace(operation, "VERBOSE"));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals(VERBOSE_TRACE_REFUSED, error.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
        "InvokeModel, ENABLED", "InvokeModel, ENABLED_FULL", "InvokeModel, DISABLED",
        "InvokeModelWithResponseStream, ENABLED", "InvokeModelWithResponseStream, ENABLED_FULL",
        "InvokeModelWithResponseStream, DISABLED",
    })
    void checkTrace_acceptsEachValueOfTheEnum(String operation, String trace) {
        assertDoesNotThrow(() -> InvokeModelRequestShapes.checkTrace(operation, trace));
    }

    @ParameterizedTest
    @ValueSource(strings = {"InvokeModel", "InvokeModelWithResponseStream"})
    void checkTrace_acceptsARequestWithoutTheHeaderOrWithAnEmptyOne(String operation) {
        assertDoesNotThrow(() -> InvokeModelRequestShapes.checkTrace(operation, null));
        assertDoesNotThrow(() -> InvokeModelRequestShapes.checkTrace(operation, ""));
    }
}
