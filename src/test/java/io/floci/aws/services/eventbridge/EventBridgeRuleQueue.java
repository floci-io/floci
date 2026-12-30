package io.floci.aws.services.eventbridge;

import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.UUID;

/** A queue and a rule on the default bus that delivers to it, made through the SDK and deleted on close. */
final class EventBridgeRuleQueue implements AutoCloseable {

    private final EventBridgeClient events;
    private final SqsClient sqs;
    private final String name;
    private final String queueUrl;
    private boolean ruleCreated;

    EventBridgeRuleQueue(EventBridgeClient events, SqsClient sqs, String prefix) {
        this.events = events;
        this.sqs = sqs;
        this.name = prefix + "-" + UUID.randomUUID();
        this.queueUrl = sqs.createQueue(request -> request.queueName(name)).queueUrl();
    }

    /** Creates the rule with the queue as its target, or gives the existing rule another pattern. */
    void putRule(String pattern) {
        events.putRule(request -> request.name(name).eventPattern(pattern));
        if (ruleCreated) {
            return;
        }
        ruleCreated = true;
        String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
        events.putTargets(request -> request.rule(name).targets(target -> target.id("q").arn(queueArn)));
    }

    String rulePattern() {
        return events.describeRule(request -> request.name(name)).eventPattern();
    }

    void putEvent(String detail) {
        events.putEvents(request -> request.entries(entry -> entry
                .source("example.test").detailType("Example").detail(detail)));
    }

    int receivedWithin(int seconds) {
        return sqs.receiveMessage(request -> request.queueUrl(queueUrl).waitTimeSeconds(seconds)).messages().size();
    }

    @Override
    public void close() {
        try {
            if (ruleCreated) {
                events.removeTargets(request -> request.rule(name).ids("q"));
            }
        } finally {
            try {
                if (ruleCreated) {
                    events.deleteRule(request -> request.name(name));
                }
            } finally {
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }
}
