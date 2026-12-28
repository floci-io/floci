package io.floci.aws.services.rekognition;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BoundedMaps;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * The answers to the latest user requests that carried a {@code ClientRequestToken}, for a repeat of one to get the
 * same answer. Not thread-safe: {@link RekognitionCollectionService} calls it under its own lock.
 */
final class IdempotentUserRequests {

    private static final int MAX_REMEMBERED = 1000;

    private final Map<Key, Answered> answers = BoundedMaps.leastRecentlyUsed(MAX_REMEMBERED);

    private record Key(String collectionArn, String operation, String token) {
    }

    private record Answered(ObjectNode request, String userId, ObjectNode answer) {
    }

    /** The answer to give again, or null for a request to carry out. */
    ObjectNode repeated(String collectionArn, String operation, JsonNode request) {
        String token = token(request);
        Answered before = token == null ? null : answers.get(new Key(collectionArn, operation, token));
        if (before == null) {
            return null;
        }
        if (!before.request().equals(request)) {
            // AWS sends this message with the code, not one about the token.
            throw new AwsException("IdempotentParameterMismatchException", "Service Unavailable", 400);
        }
        return before.answer().deepCopy();
    }

    ObjectNode remember(String collectionArn, String operation, JsonNode request, ObjectNode answer) {
        String token = token(request);
        if (token != null) {
            answers.put(new Key(collectionArn, operation, token), new Answered((ObjectNode) request.deepCopy(),
                    JsonNodes.asText(request.path("UserId")), answer.deepCopy()));
        }
        return answer;
    }

    /** Drops what was answered about a user, whose creation or deletion starts it anew. */
    void forgetUser(String collectionArn, String userId) {
        answers.entrySet().removeIf(entry -> entry.getKey().collectionArn().equals(collectionArn)
                && entry.getValue().userId().equals(userId));
    }

    void forgetCollection(String collectionArn) {
        answers.keySet().removeIf(key -> key.collectionArn().equals(collectionArn));
    }

    void clear() {
        answers.clear();
    }

    private static String token(JsonNode request) {
        return JsonNodes.asText(request.path("ClientRequestToken"), null);
    }
}
