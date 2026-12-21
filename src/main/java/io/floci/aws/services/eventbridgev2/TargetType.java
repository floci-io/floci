package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;

import java.util.Arrays;
import java.util.Optional;

enum TargetType {
    QUEUE("sqs", "SqsParameters", 10, 10, SqsService.AWS_MAXIMUM_MESSAGE_SIZE * 95L / 100, null),
    TOPIC("sns", "SnsParameters", 10, 10, SnsService.DEFAULT_MAX_MESSAGE_SIZE * 95L / 100, null),
    FUNCTION("lambda", "LambdaParameters", 100, 10, Long.MAX_VALUE, null),
    BUS("events", "EventBusV2Parameters", 100, 100, RawEvents.MAX_TOTAL_BYTES * 95L / 100, "events:PutRawEvents"),
    CLASSIC_BUS("events", null, 10, 10, Long.MAX_VALUE, "events:PutEvents"),
    UNIVERSAL("events", "UniversalTargetParameters", 500, 500, Long.MAX_VALUE, null);

    private static final String EVENT_BUS_V2 = "event-busv2";
    private static final String CLASSIC_EVENT_BUS = "event-bus";

    private final String service;
    private final String parametersBlock;
    private final int maxBatchSizeLimit;
    private final int defaultMaxBatchSize;
    private final long maxBatchBytes;
    /** The call a delivery makes to the target, as {@code <namespace>:<Operation>}, where the guide names none. */
    private final String operation;

    TargetType(String service, String parametersBlock, int maxBatchSizeLimit, int defaultMaxBatchSize,
               long maxBatchBytes, String operation) {
        this.service = service;
        this.parametersBlock = parametersBlock;
        this.maxBatchSizeLimit = maxBatchSizeLimit;
        this.defaultMaxBatchSize = defaultMaxBatchSize;
        this.maxBatchBytes = maxBatchBytes;
        this.operation = operation;
    }

    /**
     * The call a delivery makes to the target, as {@code <namespace>:<Operation>}: the one the EventBridge user guide's
     * page on the target names, by the service its ARN names ({@link IamAuthorizedActions#subscriberDelivery}), else
     * the one given here.
     */
    String operation() {
        if (operation != null) {
            return operation;
        }
        return IamAuthorizedActions.subscriberDelivery().call(service)
                .orElseThrow(() -> new IllegalStateException(this + " has no single operation"));
    }

    String parametersBlock() {
        return parametersBlock;
    }

    int maxBatchSizeLimit() {
        return maxBatchSizeLimit;
    }

    int defaultMaxBatchSize() {
        return defaultMaxBatchSize;
    }

    long maxBatchBytes() {
        return maxBatchBytes;
    }

    static Optional<TargetType> of(AwsArnUtils.Arn target) {
        return Arrays.stream(values()).filter(type -> type.service.equals(target.service()))
                .filter(type -> type != BUS || EVENT_BUS_V2.equals(resourceType(target.resource())))
                .filter(type -> type != CLASSIC_BUS || CLASSIC_EVENT_BUS.equals(resourceType(target.resource())))
                .filter(type -> type != UNIVERSAL || UniversalTargets.isUniversal(target))
                .findFirst();
    }

    private static String resourceType(String resource) {
        int slash = resource.indexOf('/');
        return slash < 0 ? resource : resource.substring(0, slash);
    }

    static TargetType of(SubscriberV2 subscriber) {
        String targetArn = JsonNodes.asText(subscriber.getInvokeConfiguration().path("TargetArn"));
        return of(AwsArnUtils.parse(targetArn)).orElseThrow();
    }
}
