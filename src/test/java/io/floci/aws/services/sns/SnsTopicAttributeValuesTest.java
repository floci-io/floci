package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The topic attributes that take one of a fixed set of values. */
class SnsTopicAttributeValuesTest {

    private static final String REGION = "us-east-1";

    private final SnsService sns = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new RegionResolver(REGION, "000000000000"), null, null);

    @ParameterizedTest
    @CsvSource({
            "SignatureVersion, 3, 3, 1 or 2",
            "SignatureVersion, '', null, 1 or 2",
            "TracingConfig, active, active, PassThrough or Active"
    })
    void anUnsupportedValueIsRefusedOnCreateAndOnSet(String name, String value, String reported, String supported) {
        String reason = name + ": Invalid value '[" + reported + "]'. Must be " + supported + ".";

        AwsException onCreate = assertThrows(AwsException.class,
                () -> sns.createTopic("events", Map.of(name, value), null, REGION));
        assertEquals("InvalidParameter", onCreate.getErrorCode());
        assertEquals("Invalid parameter: Attributes Reason: " + reason, onCreate.getMessage());
        assertTrue(sns.listTopics(REGION).isEmpty());

        String arn = sns.createTopic("events", null, null, REGION).getTopicArn();
        AwsException onSet = assertThrows(AwsException.class,
                () -> sns.setTopicAttributes(arn, name, value, REGION));
        assertEquals("InvalidParameter", onSet.getErrorCode());
        assertEquals("Invalid parameter: " + reason, onSet.getMessage());
    }

    @Test
    void theSupportedValuesAreStored() {
        String arn = sns.createTopic("events", Map.of("SignatureVersion", "2", "TracingConfig", "Active"), null,
                REGION).getTopicArn();
        assertEquals("2", sns.getTopicAttributes(arn, REGION).get("SignatureVersion"));

        sns.setTopicAttributes(arn, "SignatureVersion", "1", REGION);
        sns.setTopicAttributes(arn, "TracingConfig", "PassThrough", REGION);

        assertEquals("1", sns.getTopicAttributes(arn, REGION).get("SignatureVersion"));
        assertEquals("PassThrough", sns.getTopicAttributes(arn, REGION).get("TracingConfig"));
    }
}
