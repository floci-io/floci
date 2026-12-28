package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;

/**
 * The rows of a table or an index between two edges, in the read direction from the first to the second. Rows are
 * ordered by the hash of their partition key, then by their sort key. Rows of an index with the same key follow the
 * hash of their table key ({@link DynamoDbKeyHash#indexTieKeyNames}).
 */
public record DynamoDbRange(DynamoDbAccessPath accessPath, Edge from, Edge to, boolean forward) {

    public sealed interface Edge {
    }

    /** Before or after all rows with these key attributes: the partition key, and as many sort keys as there are. */
    public record KeyEdge(JsonNode key, boolean before) implements Edge {
    }

    /** Before or after all rows whose partition key has this hash. */
    public record HashEdge(String hash, boolean before) implements Edge {
    }

    /** Right after the row this start key names, in the read direction, whether or not the row still exists. */
    public record StartKeyEdge(JsonNode startKey) implements Edge {
    }

    /** What a Scan reads: all rows with hashes from the first to the last, or those of them after a start key. */
    public static DynamoDbRange ofHashes(DynamoDbAccessPath accessPath, String first, String last, JsonNode startKey) {
        return new DynamoDbRange(accessPath, startKey == null ? new HashEdge(first, true) : new StartKeyEdge(startKey),
                new HashEdge(last, false), true);
    }
}
