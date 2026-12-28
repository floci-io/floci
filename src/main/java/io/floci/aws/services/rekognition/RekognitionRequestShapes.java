package io.floci.aws.services.rekognition;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Request constraints vendored from botocore by regen_rekognition_shapes.py. A member of the wrong JSON type answers
 * {@code SerializationException}; every other violation is listed in one {@code ValidationException}, as AWS words it.
 */
final class RekognitionRequestShapes {

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.load(
            "aws/rekognition-request-shapes.json", "Rekognition request shapes",
            new RequestConstraintCheck.StandardMessages("ValidationException") {
                @Override
                public AwsException type(String path, String type) {
                    return new AwsException("SerializationException", path + " must be a " + type + ".", 400);
                }
            },
            // The rules of a face ID in a list do not say that it must not be null.
            new RequestConstraintCheck.ViolationOrder(false, false, false));

    private RekognitionRequestShapes() {
    }

    static void check(String operation, JsonNode request) {
        List<String> violations = CHECK.violations(operation, request);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }
}
