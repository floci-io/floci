package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BcmDataExportsRequestShapesTest {

    private static final String ARN = "\"ResourceArn\":\"arn:aws:bcm-data-exports:us-east-1:000000000000:export/one\"";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void theTagRequestsTheModelAllowsPass() {
        assertDoesNotThrow(() -> check("TagResource", ARN + ",\"ResourceTags\":[{\"Key\":\"team\",\"Value\":\"\"}]"));
        assertDoesNotThrow(() -> check("UntagResource", ARN + ",\"ResourceTagKeys\":[\"team\"]"));
        assertDoesNotThrow(() -> check("ListTagsForResource", ARN + ",\"MaxResults\":1"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "'\"ResourceArn\":5,\"ResourceTags\":[]' | SerializationException",
            "'{ARN},\"ResourceTags\":[5]' | SerializationException",
            "'{ARN},\"ResourceTags\":[{\"Key\":5,\"Value\":\"a\"}]' | SerializationException",
            "'{ARN},\"ResourceTags\":[{\"Key\":\"team\"}]' | ValidationException",
            "'{ARN}' | ValidationException",
            "'\"ResourceArn\":\"not-an-arn\",\"ResourceTags\":[]' | ValidationException",
            "'\"ResourceArn\":\"arn:aws:s3:::a-bucket-of-another-service\",\"ResourceTags\":[]' | ValidationException"})
    void aTagRequestTheModelRefusesIsNamed(String members, String code) {
        assertEquals(code, assertThrows(AwsException.class,
                () -> check("TagResource", members.replace("{ARN}", ARN))).getErrorCode());
    }

    @Test
    void aViolationIsWordedAsAwsWordsIt() {
        String message = assertThrows(AwsException.class, () -> check("TagResource",
                ARN + ",\"ResourceTags\":[{\"Key\":\"" + "k".repeat(129) + "\",\"Value\":\"a\"}]")).getMessage();

        assertTrue(message.startsWith("1 validation error detected: "), message);
        assertTrue(message.endsWith("at 'resourceTags.1.member.key' failed to satisfy constraint: "
                + "Member must have length less than or equal to 128"), message);
    }

    private void check(String operation, String members) throws Exception {
        BcmDataExportsRequestShapes.check(operation, mapper.readTree("{" + members + "}"));
    }
}
