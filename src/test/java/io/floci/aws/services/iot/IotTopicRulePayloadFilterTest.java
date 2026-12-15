package io.floci.aws.services.iot;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class IotTopicRulePayloadFilterTest {

    private final IotTopicRulePayloadFilter filter = new IotTopicRulePayloadFilter(null, JacksonConfig.jsonMapper());

    /** A payload wrapped under {@code topicRulePayload} becomes the whole body, as AWS's wire form sends it. */
    @Test
    void aWrappedPayloadBecomesTheBody() {
        String unwrapped = new String(filter.unwrapped(bytes(
                "{\"topicRulePayload\":{\"sql\":\"SELECT * FROM 'a'\",\"actions\":[]}}")), StandardCharsets.UTF_8);

        assertEquals("{\"sql\":\"SELECT * FROM 'a'\",\"actions\":[]}", unwrapped);
    }

    /** A body that is the payload already, an empty one and a malformed one are left exactly as sent. */
    @Test
    void anyOtherBodyIsLeftAsSent() {
        for (String body : new String[] {"{\"sql\":\"SELECT * FROM 'a'\"}", "", "{not json", "[1]"}) {
            assertArrayEquals(bytes(body), filter.unwrapped(bytes(body)), body);
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
