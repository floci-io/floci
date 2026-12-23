package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.node.StringNode;

import java.util.List;

/**
 * Checks the {@code X-Amzn-Bedrock-Trace} header of InvokeModel and InvokeModelWithResponseStream against the shapes
 * {@code tools/aws/regen_bedrock_runtime_shapes.py} generates. Only {@code trace} is enforced: the other members were
 * not recorded, and {@code modelId} has its own path handling.
 */
final class InvokeModelRequestShapes {

    private static final String VALIDATION = "ValidationException";

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/bedrock-runtime-request-shapes.json", "Bedrock Runtime request shapes",
            RequestConstraintCheck.standardMessages(VALIDATION));

    private InvokeModelRequestShapes() {
    }

    /** Refuses a trace outside the model's enum; an absent or empty header, which AWS was not recorded on, passes. */
    static void checkTrace(String operation, String trace) {
        if (trace == null || trace.isEmpty()) {
            return;
        }
        List<String> violations = CHECK.violations(operation, "trace", StringNode.valueOf(trace));
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception(VALIDATION, violations);
        }
    }
}
