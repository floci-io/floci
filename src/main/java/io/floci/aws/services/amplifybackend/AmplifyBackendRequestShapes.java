package io.floci.aws.services.amplifybackend;

import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

import java.util.List;

/** Checks requests against the constraints {@code tools/aws/regen_amplifybackend_shapes.py} generates. */
final class AmplifyBackendRequestShapes {

    static final String INVALID = "ValidationException";

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/amplifybackend-request-shapes.json", "Amplify Backend request shapes",
            RequestConstraintCheck.standardMessages(INVALID));

    private AmplifyBackendRequestShapes() {
    }

    /** Checks {@code request}, the members of {@code operation} its path and body carry together. */
    static void check(String operation, JsonNode request) {
        List<String> violations = CHECK.violations(operation, request);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }
}
