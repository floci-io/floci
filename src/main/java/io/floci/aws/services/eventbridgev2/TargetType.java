package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;

import java.util.Arrays;
import java.util.Optional;

enum TargetType {
    QUEUE("sqs", "SqsParameters", 10, SqsService.AWS_MAXIMUM_MESSAGE_SIZE * 95L / 100),
    TOPIC("sns", "SnsParameters", 10, SnsService.DEFAULT_MAX_MESSAGE_SIZE * 95L / 100),
    FUNCTION("lambda", "LambdaParameters", 100, Long.MAX_VALUE);

    private final String service;
    private final String parametersBlock;
    private final int maxBatchSizeLimit;
    private final long maxBatchBytes;

    TargetType(String service, String parametersBlock, int maxBatchSizeLimit, long maxBatchBytes) {
        this.service = service;
        this.parametersBlock = parametersBlock;
        this.maxBatchSizeLimit = maxBatchSizeLimit;
        this.maxBatchBytes = maxBatchBytes;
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
