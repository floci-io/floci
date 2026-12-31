package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The refusals are worded as measured on AWS, {@code <arn>} being the whole ARN. */
class KinesisConsumerArnTest {

    private static final String PREFIX = "arn:aws:kinesis:us-east-1:000000000000:";

    @Test
    void aConsumerArnGivesItsStreamNameAndTimestamp() {
        assertEquals(new KinesisConsumerArn(PREFIX + "stream/s", "c", "17"),
                KinesisConsumerArn.parse(PREFIX + "stream/s/consumer/c:17"));
    }

    @ParameterizedTest
    @CsvSource({"c:1:2, 1", "c:0001, 0001", "c:-1, -1", "c:9223372036854775807, 9223372036854775807"})
    void theTimestampIsAnyLongAfterTheFirstColon(String id, String timestamp) {
        assertEquals(new KinesisConsumerArn(PREFIX + "stream/s", "c", timestamp),
                KinesisConsumerArn.parse(PREFIX + "stream/s/consumer/" + id));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "stream/s/consumer/c     | The input ARN \"<arn>\" is invalid",
            "stream/s/consumer/c:    | The input ARN \"<arn>\" is invalid",
            "stream/s/consumer/:1    | The input ARN \"<arn>\" is invalid",
            "stream/s/consumer/c:1/x | The input ARN \"<arn>\" is invalid",
            "stream/s/               | The trailing slash in the ARN is not valid",
            "stream/s/consumer/      | The trailing slash in the ARN is not valid",
            "stream/s/consumer/c:1/  | The trailing slash in the ARN is not valid",
            "stream/s/foo            | The realm specified in the ARN \"<arn>\" does not match the endpoint",
            "stream/s/consumer       | The realm specified in the ARN \"<arn>\" does not match the endpoint",
            "stream/s//consumer/c:1  | The format of the consumer ARN is invalid.",
            "stream/s/foo/c:1        | The resource type \"foo\" is not supported in the ARN \"<arn>\"",
            "xstream/s/consumer/c:1  | The resource type \"xstream\" is not supported in the ARN \"<arn>\"",
            "a/stream/s/consumer/c:1 | The resource type \"a\" is not supported in the ARN \"<arn>\"",
            "stream/s/consumer/c:x   | The creation timestamp \"x\" in the ARN \"<arn>\" is invalid",
            "stream/s/consumer/c:9223372036854775808 | The creation timestamp \"9223372036854775808\" in the ARN \"<arn>\" is invalid"})
    void aBadlyFormedArnIsAnInvalidArgument(String resource, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> KinesisConsumerArn.parse(PREFIX + resource));

        assertEquals("InvalidArgumentException", refused.getErrorCode());
        assertEquals(message.replace("<arn>", PREFIX + resource), refused.getMessage());
    }
}
