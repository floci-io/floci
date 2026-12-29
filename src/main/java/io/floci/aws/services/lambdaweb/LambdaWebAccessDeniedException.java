package io.floci.aws.services.lambdaweb;

import java.util.Map;

/** An access denial. AWS writes its message under {@code Message}, not {@code message}. */
public final class LambdaWebAccessDeniedException extends LambdaWebErrorBodyException {

    static final String CODE = "AccessDeniedException";

    LambdaWebAccessDeniedException(String message) {
        super(CODE, message, 403);
    }

    @Override
    Map<String, String> body() {
        return Map.of("Message", getMessage());
    }
}
