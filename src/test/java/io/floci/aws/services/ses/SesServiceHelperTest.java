package io.floci.aws.services.ses;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ses.model.BulkEmailEntryResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Unit tests for the static helpers left on the {@link SesService} facade: the bulk-send
 * template-data merge and the bulk error-code mapping.
 */
class SesServiceHelperTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void bothNull_returnsNull() {
        assertNull(SesService.mergeTemplateData(null, null));
    }

    @Test
    void emptyReplacement_returnsDefaultsWithoutCopy() {
        JsonNode defaults = MAPPER.createObjectNode().put("team", "floci");
        JsonNode replacement = MAPPER.createObjectNode();
        assertSame(defaults, SesService.mergeTemplateData(defaults, replacement));
    }

    @Test
    void emptyDefaults_returnsReplacementWithoutCopy() {
        JsonNode defaults = MAPPER.createObjectNode();
        JsonNode replacement = MAPPER.createObjectNode().put("name", "Alice");
        assertSame(replacement, SesService.mergeTemplateData(defaults, replacement));
    }

    @Test
    void bothNonEmpty_replacementOverridesDefaults() {
        JsonNode defaults = MAPPER.createObjectNode().put("team", "floci").put("name", "default");
        JsonNode replacement = MAPPER.createObjectNode().put("name", "Alice");
        JsonNode merged = SesService.mergeTemplateData(defaults, replacement);
        assertEquals("Alice", merged.path("name").asString());
        assertEquals("floci", merged.path("team").asString());
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("mapErrorCodeToBulkStatusCases")
    void mapErrorCodeToBulkStatus_returnsExpected(String errorCode, BulkEmailEntryResult.Status expected) {
        assertEquals(expected, SesService.mapErrorCodeToBulkStatus(errorCode));
    }

    static Stream<Arguments> mapErrorCodeToBulkStatusCases() {
        return Stream.of(
                Arguments.of("InvalidParameterValue",     BulkEmailEntryResult.Status.INVALID_PARAMETER),
                Arguments.of("MissingRenderingAttribute", BulkEmailEntryResult.Status.INVALID_PARAMETER),
                Arguments.of("InvalidRenderingParameter", BulkEmailEntryResult.Status.INVALID_PARAMETER),
                Arguments.of("SomethingElse",             BulkEmailEntryResult.Status.FAILED)
        );
    }
}
