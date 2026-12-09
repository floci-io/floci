package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SqsRequestShapesTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @ParameterizedTest
    @CsvSource({
            "451, NUMBER_VALUE cannot be converted to String",
            "1.5, NUMBER_VALUE cannot be converted to String",
            "true, TRUE_VALUE cannot be converted to String",
            "false, FALSE_VALUE cannot be converted to String",
            "{}, Start of structure or map found where not expected",
            "[], Start of list found where not expected"
    })
    void bothModeledStringMembersUseSqsDeserializerMessages(String value, String message) {
        for (String member : new String[]{"QueueName", "QueueOwnerAWSAccountId"}) {
            AwsException error = assertThrows(AwsException.class, () -> SqsRequestShapes.check("GetQueueUrl",
                    mapper.readTree("{\"" + member + "\":" + value + "}")));
            assertEquals("com.amazon.coral.service#SerializationException", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            assertEquals(message, error.getMessage());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"QueueName\":null}", "{\"QueueOwnerAWSAccountId\":null}",
            "{\"QueueName\":\"queue\",\"QueueOwnerAWSAccountId\":\"123456789012\"}",
            "{\"QueueName\":\"\",\"QueueOwnerAWSAccountId\":\"\"}", "{\"Unknown\":[]}"})
    void absentNullAndStringMembersRemainForOperationValidation(String body) {
        assertDoesNotThrow(() -> SqsRequestShapes.check("GetQueueUrl", mapper.readTree(body)));
    }
}
