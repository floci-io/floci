package io.floci.aws.services.dynamodb.backend;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

/**
 * The shard iterators Floci hands out for DynamoDB Local's: Local's own, with the stream it was taken on as Floci names
 * it. Local keeps each account in a namespace of its own, and its iterator names the stream in that namespace, with no
 * account. The stream a request reads through an iterator ({@code ShardIterator}), and the account that stream is of,
 * is then read off Floci's, as off an iterator of Floci's own streams.
 */
public final class DynamoDbLocalIterators {

    private static final String PREFIX = "floci-local|";

    private DynamoDbLocalIterators() {}

    /** The iterator handed out for Local's {@code localIterator}, taken on the stream {@code streamArn}. */
    static String wrap(String streamArn, String localIterator) {
        return Base64.getEncoder().encodeToString((PREFIX + streamArn + "|" + localIterator)
                .getBytes(StandardCharsets.UTF_8));
    }

    /** The stream an iterator handed out for Local's was taken on; empty for any other iterator. */
    public static Optional<String> streamArnOf(String iterator) {
        return decoded(iterator).map(parts -> parts[0]);
    }

    /** Local's iterator that one handed out for it holds; any other iterator as it is. */
    static String unwrap(String iterator) {
        return decoded(iterator).map(parts -> parts[1]).orElse(iterator);
    }

    private static Optional<String[]> decoded(String iterator) {
        if (iterator == null) {
            return Optional.empty();
        }
        String raw;
        try {
            raw = new String(Base64.getDecoder().decode(iterator), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!raw.startsWith(PREFIX)) {
            return Optional.empty();
        }
        // A stream ARN holds no '|', so the first one after the prefix ends it.
        String rest = raw.substring(PREFIX.length());
        int end = rest.indexOf('|');
        return end <= 0 ? Optional.empty() : Optional.of(new String[] {rest.substring(0, end), rest.substring(end + 1)});
    }
}
