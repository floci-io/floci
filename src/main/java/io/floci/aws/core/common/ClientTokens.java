package io.floci.aws.core.common;

import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Carries out a request once per client token ({@code ClientToken}, {@code ClientRequestToken},
 * {@code IdempotencyToken}, ...): a repeat with the same token gets the answer of the first call. The AWS SDKs send a
 * token of their own when the caller sets none, and send it again when they retry.
 *
 * <p>A token belongs to an account, a Region and an operation. A call that fails leaves its token unused. A repeat
 * that arrives while the first call still runs waits for it. Only the latest {@value #MAX_REMEMBERED} answers are
 * kept, in memory: a retry follows its first call within seconds, so they need not survive a restart.
 */
@ApplicationScoped
public class ClientTokens implements Resettable, AccountPurgeable {

    static final int MAX_REMEMBERED = 1000;

    private final Map<Key, Answer> answers = BoundedMaps.leastRecentlyUsed(MAX_REMEMBERED);
    private final Set<Key> running = ConcurrentHashMap.newKeySet();
    private final StripedLocks locks = new StripedLocks(256);
    private final Supplier<String> account;

    @Inject
    public ClientTokens(RegionResolver regionResolver) {
        this(regionResolver::getAccountId);
    }

    ClientTokens(Supplier<String> account) {
        this.account = account;
    }

    /**
     * A request that may carry a token.
     *
     * @param operation  service and operation, for example {@code athena:StartQueryExecution}
     * @param token      null when the request has none, and is then always carried out
     * @param parameters everything else the request says
     */
    public record Request(String operation, String region, String token, JsonNode parameters) {

        /** A JSON request with its token in {@code tokenMember}. */
        public static Request of(String operation, String region, JsonNode request, String tokenMember) {
            String token = JsonNodes.asText(request.path(tokenMember), null);
            if (token == null || token.isEmpty()) {
                return new Request(operation, region, null, null);
            }
            ObjectNode parameters = (ObjectNode) JsonNodes.withoutNulls(request);
            parameters.remove(tokenMember);
            return new Request(operation, region, token, parameters);
        }
    }

    /**
     * The answer of {@code work}, which is never null, or of the earlier call with the same token.
     *
     * @param changed the error for a token that was used with other parameters
     */
    public <T> T once(Request request, Supplier<AwsException> changed, Supplier<T> work) {
        if (request.token() == null) {
            return work.get();
        }
        Key key = new Key(account.get(), request.region(), request.operation(), request.token());
        synchronized (locks.lockFor(key)) {
            Answer known = answers.get(key);
            if (known == null) {
                return first(key, request, work);
            }
            if (!known.parameters().equals(request.parameters())) {
                throw changed.get();
            }
            @SuppressWarnings("unchecked") // the key names the operation, and an operation has one type of answer
            T answer = (T) known.value();
            return answer;
        }
    }

    private <T> T first(Key key, Request request, Supplier<T> work) {
        running.add(key);
        try {
            T answer = Objects.requireNonNull(work.get());
            synchronized (answers) {
                // A reset or a purge while the work ran has removed what it made.
                if (running.contains(key)) {
                    answers.put(key, new Answer(request.parameters(), answer));
                }
            }
            return answer;
        } finally {
            running.remove(key);
        }
    }

    @Override
    public void clear() {
        synchronized (answers) {
            running.clear();
            answers.clear();
        }
    }

    @Override
    public void purgeAccount(String accountId) {
        synchronized (answers) {
            running.removeIf(key -> key.account().equals(accountId));
            answers.keySet().removeIf(key -> key.account().equals(accountId));
        }
    }

    private record Key(String account, String region, String operation, String token) {
    }

    private record Answer(JsonNode parameters, Object value) {
    }
}
