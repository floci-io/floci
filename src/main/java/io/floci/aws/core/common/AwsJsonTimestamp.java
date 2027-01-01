package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.time.Instant;

/** Reads the numeric epoch seconds of the AWS JSON protocols at millisecond precision. */
public final class AwsJsonTimestamp {

    private AwsJsonTimestamp() {
    }

    public static Instant epochSeconds(JsonNode request, String field, String errorCode) {
        JsonNode node = request.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isNumber()) {
            throw new AwsException(errorCode, field + " must be a timestamp.", 400);
        }
        double epochSeconds = JsonNodes.asDouble(node, 0.0);
        double epochMillis = epochSeconds * 1000;
        if (!Double.isFinite(epochMillis) || epochMillis < Long.MIN_VALUE || epochMillis >= 0x1.0p63) {
            throw new AwsException(errorCode, field + " is outside the timestamp range.", 400);
        }
        return instant(epochSeconds);
    }

    static Instant instant(double epochSeconds) {
        return Instant.ofEpochMilli(Math.round(epochSeconds * 1000));
    }
}
