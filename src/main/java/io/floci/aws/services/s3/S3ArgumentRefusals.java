package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;

import java.util.LinkedHashMap;
import java.util.Map;

/** The {@code InvalidArgument} S3 answers with the argument it refuses. */
final class S3ArgumentRefusals {

    private S3ArgumentRefusals() {
    }

    /** The response leaves out an {@code argumentValue} that is null. */
    static AwsException invalidArgument(String message, String argumentName, String argumentValue) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("ArgumentName", argumentName);
        detail.put("ArgumentValue", argumentValue);
        return new AwsException("InvalidArgument", message, 400, detail);
    }
}
