package io.floci.aws.services.kms;

import io.floci.aws.core.common.RequestContext;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.RequestScoped;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Keeps an alias's target stable between IAM evaluation and the operation in the same API request: the enforcement
 * filter checks the key an alias points at, and the operation acts on that key even if another request moves the
 * alias in between, so moving an alias cannot pass an operation through a policy on a key it was never checked on.
 * Work that is no API request ({@link RequestContext#isApiRequest}) reads each alias as it stands, so a Step Functions
 * execution, which runs in one scope for as long as it lasts, never keeps a target another request has since moved.
 * Looked up rather than injected, so the application-scoped {@link KmsService} and its non-CDI constructions share one
 * path, and kept although no bean injects it.
 */
@RequestScoped
@Unremovable
public class KmsAliasReads {

    record Key(String account, String region, String aliasName) {
    }

    /** A null key id records that the alias did not exist when the request first read it. */
    private record Read(String targetKeyId) {
    }

    private final Map<Key, Read> reads = new ConcurrentHashMap<>();

    /**
     * The key id the alias {@code aliasName} of {@code account} points at in {@code region}, as {@code lookup} reads
     * it the first time the API request being served reads the alias, or as it stands outside one.
     */
    static Optional<String> target(String account, String region, String aliasName,
                                   Supplier<Optional<String>> lookup) {
        Optional<KmsAliasReads> served = inScope(true);
        return served.isEmpty() ? lookup.get() : served.get().read(new Key(account, region, aliasName), lookup);
    }

    /**
     * Drops the request's read of the alias, which it has just written, so it reads what it wrote, whether or not
     * the write was made as part of an API request.
     */
    static void forget(String account, String region, String aliasName) {
        inScope(false).ifPresent(served -> served.drop(new Key(account, region, aliasName)));
    }

    // Called on the bean's client proxy, which hands a method call, never a field, to the request's own instance.
    Optional<String> read(Key key, Supplier<Optional<String>> lookup) {
        return Optional.ofNullable(reads.computeIfAbsent(key, ignored -> new Read(lookup.get().orElse(null)))
                .targetKeyId());
    }

    void drop(Key key) {
        reads.remove(key);
    }

    /** The active request scope's reads, none outside one, or outside an API request when {@code apiRequest}. */
    private static Optional<KmsAliasReads> inScope(boolean apiRequest) {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning() || !container.requestContext().isActive()
                || apiRequest && !container.instance(RequestContext.class).get().isApiRequest()) {
            return Optional.empty();
        }
        return Optional.of(container.instance(KmsAliasReads.class).get());
    }
}
