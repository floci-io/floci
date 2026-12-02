package io.floci.aws.services.redshiftdata;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@ApplicationScoped
class RedshiftDataIdempotencyStore {
    private static final Duration TOKEN_TTL = Duration.ofHours(8);

    private final AccountAwareStorageBackend<Receipt> receipts;
    private final Clock clock;
    private final ReentrantReadWriteLock mutations = new ReentrantReadWriteLock();

    @Inject
    RedshiftDataIdempotencyStore(StorageFactory factory) {
        this(factory.create("redshift-data", "idempotency.json", new TypeReference<Map<String, Receipt>>() { }),
                Clock.systemUTC());
    }

    RedshiftDataIdempotencyStore(AccountAwareStorageBackend<Receipt> receipts, Clock clock) {
        this.receipts = receipts;
        this.clock = clock;
    }

    static String clientToken(JsonNode request) {
        JsonNode token = request.get("ClientToken");
        if (token == null) {
            return null;
        }
        if (!token.isString() || token.stringValue(null).isEmpty() || token.stringValue(null).length() > 64) {
            throw new AwsException("ValidationException", "ClientToken must be a string between 1 and 64 characters", 400);
        }
        return token.stringValue(null);
    }

    Receipt find(Scope scope) {
        Receipt receipt = receipts.getForAccount(scope.accountId(), scope.key()).orElse(null);
        if (receipt != null && !clock.instant().isBefore(receipt.expiresAt)) {
            return null;
        }
        return receipt == null ? null : receipt.snapshot();
    }

    void put(Scope scope, ObjectNode response) {
        put(scope, response, null);
    }

    void put(Scope scope, ObjectNode response, String sessionOwner) {
        Receipt receipt = new Receipt();
        receipt.acceptedAt = clock.instant();
        receipt.expiresAt = receipt.acceptedAt.plus(TOKEN_TTL);
        receipt.response = response.deepCopy();
        receipt.sessionOwner = sessionOwner;
        mutations.readLock().lock();
        try {
            receipts.putAllAtomicallyForAccount(scope.accountId(), Map.of(scope.key(), receipt));
        } finally {
            mutations.readLock().unlock();
        }
    }

    void removeIfStatement(Scope scope, String statementId) {
        mutations.writeLock().lock();
        try {
            Receipt receipt = receipts.getForAccount(scope.accountId(), scope.key()).orElse(null);
            if (receipt != null && statementId.equals(JsonNodes.asText(receipt.response.path("Id")))) {
                receipts.deleteAllAtomicallyForAccounts(Map.of(scope.accountId(), Set.of(scope.key())));
            }
        } finally {
            mutations.writeLock().unlock();
        }
    }

    void clear() {
        mutations.writeLock().lock();
        try {
            Map<String, Set<String>> keys = new LinkedHashMap<>();
            for (AccountAwareStorageBackend.AccountEntry<Receipt> entry : receipts.scanAllAccountEntries(key -> true)) {
                keys.computeIfAbsent(entry.accountId(), ignored -> new LinkedHashSet<>()).add(entry.key());
            }
            receipts.deleteAllAtomicallyForAccounts(keys);
        } finally {
            mutations.writeLock().unlock();
        }
    }

    void sweep() {
        Instant now = clock.instant();
        List<AccountAwareStorageBackend.AccountEntry<Receipt>> expired = receipts.scanAllAccountEntries(key -> true).stream()
                .filter(entry -> !now.isBefore(entry.value().expiresAt)).toList();
        if (expired.isEmpty()) {
            return;
        }
        mutations.writeLock().lock();
        try {
            Map<String, Set<String>> keys = new LinkedHashMap<>();
            for (AccountAwareStorageBackend.AccountEntry<Receipt> entry : expired) {
                Receipt current = receipts.getForAccount(entry.accountId(), entry.key()).orElse(null);
                if (current == entry.value()) {
                    keys.computeIfAbsent(entry.accountId(), ignored -> new LinkedHashSet<>()).add(entry.key());
                }
            }
            receipts.deleteAllAtomicallyForAccounts(keys);
        } finally {
            mutations.writeLock().unlock();
        }
    }

    record Scope(String accountId, String region, String operation, String token) {
        String key() {
            return encode(region) + "." + encode(operation) + "." + encode(token);
        }

        private static String encode(String value) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }
    }

    @RegisterForReflection
    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    static final class Receipt {
        Instant acceptedAt;
        Instant expiresAt;
        ObjectNode response;
        String sessionOwner;

        Receipt snapshot() {
            Receipt copy = new Receipt();
            copy.acceptedAt = acceptedAt;
            copy.expiresAt = expiresAt;
            copy.response = response.deepCopy();
            copy.sessionOwner = sessionOwner;
            return copy;
        }
    }
}
