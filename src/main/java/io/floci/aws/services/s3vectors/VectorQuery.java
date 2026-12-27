package io.floci.aws.services.s3vectors;

import java.util.List;

/**
 * What a QueryVectors request asks for: by {@code vector}, by {@code texts}, or by both.
 *
 * @param vector the query vector, null for a full-text search alone
 * @param texts the text to search each metadata key for, empty for a vector search alone
 * @param mode the index mode to run the query in, null for the index's own
 */
public record VectorQuery(List<Float> vector, List<Text> texts, Object filter, int topK, String mode) {

    /** The text to search the values of {@code metadataKey} for. */
    public record Text(String metadataKey, String text) {}

    static VectorQuery byVector(List<Float> vector, Object filter, int topK, String mode) {
        return new VectorQuery(vector, List.of(), filter, topK, mode);
    }
}
