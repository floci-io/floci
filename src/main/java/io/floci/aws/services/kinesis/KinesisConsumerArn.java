package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsException;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A consumer's ARN, {@code <stream ARN>/consumer/<consumer name>:<creation timestamp>}. */
record KinesisConsumerArn(String streamArn, String consumerName, String creationTimestamp) {

    private static final Pattern FORM = Pattern.compile("(.+:stream/[^/]+)/consumer/([^/:]+):(\\d+)");

    static KinesisConsumerArn parse(String consumerArn) {
        Matcher form = FORM.matcher(consumerArn);
        if (!form.matches()) {
            throw new AwsException("ResourceNotFoundException", "Consumer not found", 400);
        }
        return new KinesisConsumerArn(form.group(1), form.group(2), form.group(3));
    }
}
