package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;

/** A consumer's ARN, {@code <stream ARN>/consumer/<consumer name>:<creation timestamp>}. */
record KinesisConsumerArn(String streamArn, String consumerName, String creationTimestamp) {

    static KinesisConsumerArn parse(String consumerArn) {
        String resource = AwsArnUtils.parseOrThrow(consumerArn, () -> invalidInput(consumerArn)).resource();
        if (resource.endsWith("/")) {
            throw invalid("The trailing slash in the ARN is not valid");
        }
        String[] parts = resource.split("/");
        if (!"stream".equals(parts[0])) {
            throw unsupportedType(parts[0], consumerArn);
        }
        if (parts.length < 4) {
            throw invalid("The realm specified in the ARN \"" + consumerArn + "\" does not match the endpoint");
        }
        if (parts[2].isEmpty()) {
            throw invalid("The format of the consumer ARN is invalid.");
        }
        if (!"consumer".equals(parts[2])) {
            throw unsupportedType(parts[2], consumerArn);
        }
        String[] id = parts[3].split(":");
        if (parts.length > 4 || id.length < 2 || id[0].isEmpty() || id[1].isEmpty()) {
            throw invalidInput(consumerArn);
        }
        requireTimestamp(id[1], consumerArn);
        String streamArn = consumerArn.substring(0, consumerArn.length() - "/consumer/".length() - parts[3].length());
        return new KinesisConsumerArn(streamArn, id[0], id[1]);
    }

    private static void requireTimestamp(String timestamp, String consumerArn) {
        try {
            Long.parseLong(timestamp);
        } catch (NumberFormatException e) {
            throw invalid("The creation timestamp \"" + timestamp + "\" in the ARN \"" + consumerArn
                    + "\" is invalid");
        }
    }

    private static AwsException unsupportedType(String type, String consumerArn) {
        return invalid("The resource type \"" + type + "\" is not supported in the ARN \"" + consumerArn + "\"");
    }

    private static AwsException invalidInput(String consumerArn) {
        return invalid("The input ARN \"" + consumerArn + "\" is invalid");
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidArgumentException", message, 400);
    }
}
