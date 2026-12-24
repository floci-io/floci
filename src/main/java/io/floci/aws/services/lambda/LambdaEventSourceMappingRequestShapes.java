package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

/**
 * Checks the members of a Lambda event source mapping request that Floci reads from the constraints vendored in
 * {@code aws/lambda-event-source-mapping-request-shapes.json} by
 * {@code tools/aws/regen_lambda_event_source_mapping_shapes.py}, answering {@code ValidationException}.
 */
final class LambdaEventSourceMappingRequestShapes {

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/lambda-event-source-mapping-request-shapes.json", "Lambda event source mapping request shapes",
            new RequestConstraintCheck.SmithyMessages() {
                @Override
                protected AwsException refuse(String path, String rule) {
                    return SmithyValidationErrors.validationException(
                            "Value at '" + memberName(path) + "' failed to satisfy constraint: " + rule);
                }

                @Override
                public AwsException bounds(String path, String type, Long min, Long max, Number size) {
                    if (!"integer".equals(type)) {
                        return super.bounds(path, type, min, max, size);
                    }
                    return SmithyValidationErrors.validationException(
                            SmithyValidationErrors.outOfRange(memberName(path), size.longValue(), min, max));
                }
            });

    private LambdaEventSourceMappingRequestShapes() {
    }

    static void checkBatchSize(String operation, JsonNode batchSize) {
        CHECK.checkMember(operation, "BatchSize", batchSize);
    }

    private static String memberName(String path) {
        String member = path.substring(path.indexOf('.') + 1);
        return Character.toLowerCase(member.charAt(0)) + member.substring(1);
    }
}
