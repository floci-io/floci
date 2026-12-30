package io.floci.aws.services.sqs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.TagFixtures.numberedTags;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tag limits of a queue, for one stored before they were checked too. */
class SqsQueueTagsTest {

    private static final String REGION = "us-west-2";
    private static final String TOO_MANY = "Too many tags added for queue orders.";
    private static final String LONG_KEY = "k".repeat(129);
    private static final String LONG_VALUE = "v".repeat(257);

    private final InMemoryStorage<String, Queue> queues = new InMemoryStorage<>();
    private final SqsService sqs = new SqsService(queues, new InMemoryStorage<>(), new InMemoryStorage<>(), 30, 1048576,
            "http://floci.test:4566", new RegionResolver(REGION, "000000000000"));
    private final String url = sqs.createQueue("orders", null, REGION).getQueueUrl();

    @Test
    void aFullQueueTakesNoFurtherTagUntilOneIsRemoved() {
        sqs.tagQueue(url, numberedTags(0, 50), REGION);

        assertRefused("InvalidParameterValue", 400, TOO_MANY, () -> sqs.tagQueue(url, Map.of("more", "v"), REGION));
        assertEquals(numberedTags(0, 50), sqs.listQueueTags(url, REGION));

        sqs.tagQueue(url, Map.of("key0", "changed"), REGION);
        sqs.untagQueue(url, List.of("key1"), REGION);
        sqs.tagQueue(url, Map.of("more", "v"), REGION);

        Map<String, String> expected = numberedTags(0, 50);
        expected.remove("key1");
        expected.putAll(Map.of("key0", "changed", "more", "v"));
        assertEquals(expected, sqs.listQueueTags(url, REGION));
    }

    @Test
    void tagsStoredBeyondTheLimitsCanBeSentAgainChangedAndRemoved() {
        Map<String, String> stored = numberedTags(0, 60);
        stored.putAll(Map.of(LONG_KEY, "v", "long", LONG_VALUE, "aws:owner", "me"));
        queues.scan(key -> true).getFirst().setTags(stored);

        Map<String, String> again = new HashMap<>(stored);
        again.put("key0", "changed");
        sqs.tagQueue(url, again, REGION);
        assertEquals(again, sqs.listQueueTags(url, REGION));
        assertRefused("InvalidParameterValue", 400, TOO_MANY, () -> sqs.tagQueue(url, Map.of("more", "v"), REGION));
        assertRefused("InvalidParameterValue", 400, "Tag values must be between 0 and 256 characters in length.",
                () -> sqs.tagQueue(url, Map.of("key0", LONG_VALUE), REGION));

        sqs.untagQueue(url, List.of(LONG_KEY, "long", "aws:owner", "key0"), REGION);
        assertEquals(59, sqs.listQueueTags(url, REGION).size());
    }

    @Test
    void aFullSetReplacesAnotherButOneMoreIsRefused() {
        Map<String, String> held = numberedTags(0, 50);
        held.put("aws:owner", "me");

        SqsQueueTags.checkReplacement("orders", held, numberedTags(50, 100));
        SqsQueueTags.checkReplacement("orders", held, Map.of("aws:owner", "me"));
        assertRefused("InvalidParameterValue", 400, TOO_MANY,
                () -> SqsQueueTags.checkReplacement("orders", held, numberedTags(50, 101)));
    }
}
