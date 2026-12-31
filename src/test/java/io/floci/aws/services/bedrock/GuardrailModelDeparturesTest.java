package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each departure from the generated Bedrock shapes holds only while botocore still says what AWS was measured not to
 * do. When a botocore bump catches up with AWS, the matching assertion fails and the departure goes.
 */
class GuardrailModelDeparturesTest {

    private static final JsonNode SHAPES = VendoredResources.read("aws/bedrock-request-shapes.json",
            "Bedrock request shapes", input -> JacksonConfig.jsonMapper().readTree(input)).path("shapes");

    private static List<String> enumValues(String shape) {
        List<String> values = new ArrayList<>();
        SHAPES.path(shape).path("enum").forEach(value -> values.add(value.stringValue()));
        return values;
    }

    @Test
    void theModelStillListsDenyAsTheOnlyTopicType() {
        assertEquals(List.of("DENY"), enumValues("GuardrailTopicType"));
    }

    @Test
    void theModelStillBoundsTheQuotasAwsAnswersWithItsOwnMessages() {
        assertEquals(30, SHAPES.path("GuardrailTopicsConfig").path("max").asInt());
        assertEquals(5, SHAPES.path("GuardrailTopicExamples").path("max").asInt());
        assertEquals(100, SHAPES.path("GuardrailWordConfigTextString").path("max").asInt());
        assertEquals(30, SHAPES.path("GuardrailRegexesConfig").path("max").asInt());
    }

    @Test
    void theModelStillListsTheMeasuredEnumsInAnotherOrderThanAws() {
        // The model's values are the ones AWS listed, only ordered differently: a new or dropped value fails here.
        List<String> awsStrengths = List.of("HIGH", "LOW", "MEDIUM", "NONE");
        assertNotEquals(awsStrengths, enumValues("GuardrailFilterStrength"));
        assertEquals(new HashSet<>(awsStrengths), new HashSet<>(enumValues("GuardrailFilterStrength")));
        List<String> modelPiiTypes = enumValues("GuardrailPiiEntityType");
        assertEquals("ADDRESS", modelPiiTypes.getFirst(), "E2 listed US_INDIVIDUAL_TAX_IDENTIFICATION_NUMBER first");
        assertEquals(31, new HashSet<>(modelPiiTypes).size());
    }

    @Test
    void theModelStillLeavesTheFilterTypeAndStrengthUnmarked() {
        assertFalse(SHAPES.path("GuardrailContentFilterType").path("sensitive").asBoolean(false));
        assertFalse(SHAPES.path("GuardrailFilterStrength").path("sensitive").asBoolean(false));
    }

    @Test
    void theModelStillMarksTheModalityAndNotItsList() {
        assertTrue(SHAPES.path("GuardrailModality").path("sensitive").asBoolean(false));
        assertFalse(SHAPES.path("GuardrailModalities").path("sensitive").asBoolean(false));
    }
}
