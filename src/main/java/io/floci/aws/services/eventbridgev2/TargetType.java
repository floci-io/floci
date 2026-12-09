package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;

import java.util.Arrays;
import java.util.Optional;

enum TargetType {
    QUEUE("sqs", "SqsParameters", 10, SqsService.AWS_MAXIMUM_MESSAGE_SIZE * 95L / 100, "sqs:SendMessage"),
    TOPIC("sns", "SnsParameters", 10, SnsService.DEFAULT_MAX_MESSAGE_SIZE * 95L / 100, "sns:Publish"),
    FUNCTION("lambda", "LambdaParameters", 100, Long.MAX_VALUE, "lambda:InvokeFunction");

    private final String service;
    private final String parametersBlock;
    private final int maxBatchSizeLimit;
    private final long maxBatchBytes;
    private final String action;

    TargetType(String service, String parametersBlock, int maxBatchSizeLimit, long maxBatchBytes, String action) {
        this.service = service;
        this.parametersBlock = parametersBlock;
        this.maxBatchSizeLimit = maxBatchSizeLimit;
        this.maxBatchBytes = maxBatchBytes;
        this.action = action;
    }

    String action() {
        return action;
    }

    String parametersBlock() {
        return parametersBlock;
    }

    int maxBatchSizeLimit() {
        return maxBatchSizeLimit;
    }

    long maxBatchBytes() {
        return maxBatchBytes;
    }

    static Optional<TargetType> of(AwsArnUtils.Arn target) {
        return Arrays.stream(values()).filter(type -> type.service.equals(target.service())).findFirst();
    }

    static TargetType of(SubscriberV2 subscriber) {
        String targetArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        return of(AwsArnUtils.parse(targetArn)).orElseThrow();
    }
}
