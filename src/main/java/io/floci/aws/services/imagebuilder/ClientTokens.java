package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.imagebuilder.model.IdempotentRecord;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Predicate;

/** The client tokens creates were made with, so that a repeated request answers with the resource it made. */
final class ClientTokens {

    private final AccountAwareStorageBackend<IdempotentRecord> records;

    ClientTokens(AccountAwareStorageBackend<IdempotentRecord> records) {
        this.records = records;
    }

    /**
     * The ARN an earlier request with this token made, or empty for a new token. A token used with other parameters,
     * or whose resource is gone, is refused.
     */
    Optional<String> replay(String region, String operation, String token, JsonNode request, Predicate<String> exists) {
        Optional<IdempotentRecord> made = records.get(key(region, operation, token));
        if (made.isPresent()
                && !(made.get().requestDigest().equals(digest(request)) && exists.test(made.get().arn()))) {
            throw ImageBuilderErrors.idempotentMismatch();
        }
        return made.map(IdempotentRecord::arn);
    }

    void record(String region, String operation, String token, JsonNode request, String arn) {
        records.put(key(region, operation, token), new IdempotentRecord(operation, digest(request), arn, token));
    }

    void clear() {
        records.clear();
    }

    private static String key(String region, String operation, String token) {
        return region + "|" + operation + "|" + token;
    }

    private static String digest(JsonNode request) {
        return Digests.sha256Hex(canonical(request));
    }

    /** The JSON text of {@code node} with the members of every object in order. */
    private static String canonical(JsonNode node) {
        if (node.isObject()) {
            Map<String, String> members = new TreeMap<>();
            node.properties().forEach(member -> members.put(member.getKey(), canonical(member.getValue())));
            return members.toString();
        }
        return node.toString();
    }
}
