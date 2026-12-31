package io.floci.aws.services.kinesis;

import java.math.BigInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A request's shard ID. AWS reads any {@code <word>-<number>}, or the number alone, as {@code shardId-<number>} where the
 * number fits an {@code int}.
 */
final class KinesisShardId {

    private static final Pattern NUMBERED = Pattern.compile("(?:[^-]+-)?(\\d+)");

    private KinesisShardId() {
    }

    static boolean isNumbered(String shardId) {
        Matcher numbered = NUMBERED.matcher(shardId);
        return numbered.matches() && new BigInteger(numbered.group(1)).bitLength() < Integer.SIZE;
    }

    /** The ID as shards are named, or the text itself when it has no number to read. */
    static String canonical(String shardId) {
        return isNumbered(shardId)
                ? String.format("shardId-%012d", Integer.parseInt(shardId.substring(shardId.indexOf('-') + 1)))
                : shardId;
    }
}
