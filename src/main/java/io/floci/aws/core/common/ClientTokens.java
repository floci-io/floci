package io.floci.aws.core.common;

import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Objects;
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

    private final Map<Key, Call> calls = BoundedMaps.leastRecentlyUsed(MAX_REMEMBERED);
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
        while (true) {
            Call call = calls.computeIfAbsent(key, missing -> new Call());
            synchronized (call) {
                if (calls.get(key) != call) {
                    continue; // The call this one waited for has failed.
                }
                if (call.answer == null) {
                    return first(key, call, request, work);
                }
                if (!call.parameters.equals(request.parameters())) {
                    throw changed.get();
                }
                @SuppressWarnings("unchecked") // the key names the operation, and an operation has one type of answer
                T known = (T) call.answer;
                return known;
            }
        }
    }

    private <T> T first(Key key, Call call, Request request, Supplier<T> work) {
        try {
            T answer = Objects.requireNonNull(work.get());
            call.parameters = request.parameters();
            call.answer = answer;
            // Newer tokens may have pushed it out while the work ran.
            calls.put(key, call);
            return answer;
        } catch (RuntimeException e) {
            calls.remove(key, call);
            throw e;
        }
    }

    @Override
    public void clear() {
        calls.clear();
    }

    @Override
    public void purgeAccount(String accountId) {
        calls.keySet().removeIf(key -> key.account().equals(accountId));
    }

    private record Key(String account, String region, String operation, String token) {
    }

    /** One call and its answer, null until it succeeded. Written under its own lock. */
    private static final class Call {
        private JsonNode parameters;
        private Object answer;
    }
}
