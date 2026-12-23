package io.floci.aws.core.common;

import java.util.Optional;

/**
 * Port that maps an IAM or STS access key ID to the AWS account the request should resolve to.
 *
 * <p>Declared in {@code core.common} so {@link AccountContextFilter} can route
 * assumed-role and other temporary credentials to the correct account without
 * {@code core} depending on the {@code services.iam} package (which owns the
 * session store) — keeping the dependency direction services → core.
 */
public interface SessionAccountLookup {

    /**
     * Returns the account ID associated with the given access key ID, or
     * {@link Optional#empty()} if it is not a known, active credential.
     */
    Optional<String> resolveAccountId(String accessKeyId);

    /**
     * Returns the permanently closed account an access key ID was deleted with, or {@link Optional#empty()}. The key
     * is no known credential any more, but a request that carries it is still the closed account's to refuse rather
     * than the default account's to serve.
     */
    default Optional<String> purgedAccountOf(String accessKeyId) {
        return Optional.empty();
    }

    /**
     * Returns the account a request that carries the access key ID is from: the one {@link #resolveAccountId} names,
     * or else the one {@link #purgedAccountOf} does.
     */
    default Optional<String> requestAccountOf(String accessKeyId) {
        return resolveAccountId(accessKeyId).or(() -> purgedAccountOf(accessKeyId));
    }
}
