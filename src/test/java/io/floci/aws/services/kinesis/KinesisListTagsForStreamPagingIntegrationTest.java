package io.floci.aws.services.kinesis;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.ListTagsForStreamRequest;
import software.amazon.awssdk.services.kinesis.model.ListTagsForStreamResponse;
import software.amazon.awssdk.services.kinesis.model.Tag;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the paging contract of ListTagsForStream as an SDK client sees it: {@code Limit} bounds a page and
 * {@code HasMoreTags} reports the remainder, while {@code ExclusiveStartTagKey} resumes with the tag that follows
 * the key it names. The response carries no cursor member, so a client has to carry the last {@code Key} of a page
 * into the next request itself, which is only possible if the tags come back in one stable order.
 */
@QuarkusTest
class KinesisListTagsForStreamPagingIntegrationTest {

    /** Tags whose insertion order differs from the order of their keys, so a resumed page cannot rely on it. */
    private static final List<String> TAG_KEYS = List.of("zebra", "mango", "apple", "kiwi", "grape");

    private KinesisClient kinesis;
    private final List<String> streams = new ArrayList<>();

    @BeforeEach
    void createClient() {
        kinesis = AwsTestClients.create(KinesisClient.builder(), "test", Region.EU_CENTRAL_2);
    }

    @AfterEach
    void deleteOwnedStreams() {
        for (String stream : streams) {
            kinesis.deleteStream(request -> request.streamName(stream));
        }
        streams.clear();
        kinesis.close();
    }

    @Test
    void limitsEachPageToTheRequestedTagsAndReportsMoreTags() {
        String stream = streamWithTags("tags-paging", TAG_KEYS);

        ListTagsForStreamResponse page = kinesis.listTagsForStream(request -> request.streamName(stream).limit(2));

        assertEquals(2, page.tags().size());
        assertTrue(page.hasMoreTags());
    }

    /**
     * AWS caps a page at 50 tags and a resource holds at most 50, so a call without {@code Limit} reads the whole
     * set and reports nothing more.
     */
    @Test
    void returnsEveryTagAndStopsReportingMoreTagsWithinTheDefaultLimit() {
        String stream = streamWithTags("tags-default", TAG_KEYS);

        ListTagsForStreamResponse page = kinesis.listTagsForStream(request -> request.streamName(stream));

        assertEquals(TAG_KEYS.size(), page.tags().size());
        assertFalse(page.hasMoreTags());
    }

    @Test
    void resumesWithTheTagsThatFollowTheExclusiveStartKey() {
        String stream = streamWithTags("tags-resume", TAG_KEYS);
        List<String> listed = tagKeys(kinesis.listTagsForStream(request -> request.streamName(stream)));

        ListTagsForStreamResponse page = kinesis.listTagsForStream(request -> request.streamName(stream)
                .exclusiveStartTagKey(listed.get(1))
                .limit(2));

        assertEquals(listed.subList(2, 4), tagKeys(page));
        assertTrue(page.hasMoreTags());
    }

    /**
     * The walk the response text describes: {@code Limit} bounds a page, {@code HasMoreTags} says whether another
     * one exists and the last {@code Key} seen is the next {@code ExclusiveStartTagKey}. Following it has to visit
     * every tag exactly once, so a page that overruns the limit or a {@code HasMoreTags} that lies ends the walk
     * with tags missing or duplicated.
     */
    @Test
    void thePaginatorWalkReachesEveryTagByCarryingTheLastKeyForward() {
        String stream = streamWithTags("tags-walk", TAG_KEYS);

        List<String> walked = new ArrayList<>();
        String cursor = null;
        boolean exhausted = false;
        for (int pages = 0; !exhausted && pages < 10; pages++) {
            ListTagsForStreamRequest.Builder builder = ListTagsForStreamRequest.builder()
                    .streamName(stream)
                    .limit(2);
            if (cursor != null) {
                builder.exclusiveStartTagKey(cursor);
            }
            ListTagsForStreamResponse page = kinesis.listTagsForStream(builder.build());
            List<String> keys = tagKeys(page);
            assertTrue(keys.size() <= 2, "ListTagsForStream returned a page of " + keys.size() + " tags");
            walked.addAll(keys);
            exhausted = !page.hasMoreTags();
            cursor = keys.getLast();
        }

        assertTrue(exhausted, "ListTagsForStream kept reporting more tags on a 5 tag stream");
        assertEquals(TAG_KEYS.size(), walked.size());
        assertEquals(TAG_KEYS.stream().sorted().toList(), walked.stream().sorted().toList());
    }

    /** A stream created with one tag per {@code keys} entry, in that insertion order, deleted after the test. */
    private String streamWithTags(String prefix, List<String> keys) {
        String stream = prefix + "-" + UUID.randomUUID();
        Map<String, String> tags = new LinkedHashMap<>();
        for (String key : keys) {
            tags.put(key, "value-of-" + key);
        }
        kinesis.createStream(request -> request.streamName(stream).shardCount(1).tags(tags));
        streams.add(stream);
        return stream;
    }

    private List<String> tagKeys(ListTagsForStreamResponse response) {
        return response.tags().stream().map(Tag::key).toList();
    }
}
