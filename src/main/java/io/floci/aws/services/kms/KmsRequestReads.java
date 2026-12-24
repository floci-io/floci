package io.floci.aws.services.kms;

import io.floci.aws.core.common.RequestContext;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;

import java.util.Optional;

/** Finds what the API request being served has read of KMS, which its IAM check and its operation share. */
final class KmsRequestReads {

    private KmsRequestReads() {
    }

    /** The active request scope's {@code reads}: none outside one, or outside an API request if {@code apiRequest}. */
    static <T> Optional<T> inScope(Class<T> reads, boolean apiRequest) {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning() || !container.requestContext().isActive()
                || apiRequest && !container.instance(RequestContext.class).get().isApiRequest()) {
            return Optional.empty();
        }
        return Optional.of(container.instance(reads).get());
    }
}
