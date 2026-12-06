package io.floci.aws.core.common;

import java.io.IOException;

/**
 * Jackson 2 reported a read or write failure as a checked {@link IOException}, and code that wrapped it in an
 * {@link java.io.UncheckedIOException} or passed it on as one still does; Jackson 3's exceptions are unchecked
 * and are not {@code IOException}s, so they are wrapped here to reach the same handlers.
 */
public final class JacksonExceptions {

    private JacksonExceptions() {
    }

    /** {@code failure} itself when it is an {@link IOException}, otherwise an {@code IOException} caused by it. */
    public static IOException asIOException(Exception failure) {
        return failure instanceof IOException io ? io : new IOException(failure.getMessage(), failure);
    }
}
