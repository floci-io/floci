package io.floci.aws.services.eventbridgev2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridgev2.model.SubscriberV2;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Delivers the events a subscriber's filters matched to its target. An Amazon SQS queue gets one message per event,
 * whose body {@code Transformer.Type} decides, {@code RAW} the event's data unchanged and {@code WITH_METADATA}
 * its data, metadata and system metadata, with the queue parameters {@code SqsParameters} gives. An AWS Lambda
 * function gets a JSON array of events in those forms, at most {@code MaxBatchSize} to an invocation, which
 * {@code LambdaParameters} shapes. With a {@code MaxBatchSize} of 1 the function gets the event alone.
 */
@ApplicationScoped
public class EventBridgeV2Delivery {

    private static final Logger LOG = Logger.getLogger(EventBridgeV2Delivery.class);

    private static final int DEFAULT_MAX_BATCH_SIZE = 10;

    record LambdaBatch(SubscriberV2 subscriber, String qualifier, String durableExecutionName,
                               ArrayNode events, boolean singleEvent) {

        JsonNode payload() {
            return singleEvent ? events.get(0) : events;
        }
    }

    private final SqsService sqsService;
    private final LambdaService lambdaService;
    private final String baseUrl;

    @Inject
    public EventBridgeV2Delivery(SqsService sqsService, LambdaService lambdaService, EmulatorConfig config) {
        this.sqsService = sqsService;
        this.lambdaService = lambdaService;
        this.baseUrl = config.baseUrl();
    }

    /**
     * Delivers the events one publish matched to the subscriber, in sequence order. A queue is sent each at once.
     * A function's batches are returned for the caller to queue and invoke in order, so a slow function holds up
     * neither the publisher nor the bus. A delivery that fails is logged and its events dropped.
     */
    List<LambdaBatch> deliver(SubscriberV2 subscriber, List<PublishedEvent> events) {
        if (AwsArnUtils.isArnFor(subscriber.getInvokeConfiguration().path("TargetArn").asText(), "lambda")) {
            return batches(subscriber, events);
        }
        for (PublishedEvent event : events) {
            deliverToQueue(subscriber, event);
        }
        return List.of();
    }

    private List<LambdaBatch> batches(SubscriberV2 subscriber, List<PublishedEvent> events) {
        JsonNode parameters = subscriber.getInvokeConfiguration().path("LambdaParameters");
        int maxBatchSize = subscriber.getBatchConfiguration() == null ? DEFAULT_MAX_BATCH_SIZE
                : subscriber.getBatchConfiguration().path("MaxBatchSize").asInt(DEFAULT_MAX_BATCH_SIZE);
        boolean withMetadata = withMetadata(subscriber);
        List<LambdaBatch> batches = new ArrayList<>();
        LambdaBatch current = null;
        for (PublishedEvent event : events) {
            String qualifier;
            String durableExecutionName;
            try {
                qualifier = parameter(parameters, "LambdaParameters", "Qualifier", event);
                durableExecutionName = parameter(parameters, "LambdaParameters", "DurableExecutionName", event);
            } catch (IllegalArgumentException e) {
                LOG.warnv("EventBridge V2 subscriber {0} failed to deliver an event to {1}: {2}", subscriber.getArn(),
                        subscriber.getInvokeConfiguration().path("TargetArn").asText(), e.getMessage());
                continue;
            }
            if (current == null || current.events().size() >= maxBatchSize
                    || !Objects.equals(current.qualifier(), qualifier)
                    || !Objects.equals(current.durableExecutionName(), durableExecutionName)) {
                current = new LambdaBatch(subscriber, qualifier, durableExecutionName,
                        JsonNodeFactory.instance.arrayNode(), maxBatchSize == 1);
                batches.add(current);
            }
            current.events().add(withMetadata ? event.withMetadata() : event.data());
        }
        return batches;
    }

    void invoke(LambdaBatch batch) {
        SubscriberV2 subscriber = batch.subscriber();
        JsonNode configuration = subscriber.getInvokeConfiguration();
        String functionArn = configuration.path("TargetArn").asText();
        InvocationType type = "EVENT".equals(configuration.path("LambdaParameters").path("InvocationType").asText())
                ? InvocationType.Event : InvocationType.RequestResponse;
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
            byte[] payload = batch.payload().toString().getBytes(StandardCharsets.UTF_8);
            InvokeResult result = RequestScopes.callAs(arn.accountId(), arn.region(), () -> lambdaService.invoke(
                    arn.region(), functionArn, batch.qualifier(), payload, type, null, batch.durableExecutionName()));
            if (result != null && result.getFunctionError() != null) {
                LOG.warnv("EventBridge V2 subscriber {0} invoked {1} and the function failed: {2}",
                        subscriber.getArn(), functionArn, result.getFunctionError());
            } else {
                LOG.debugv("EventBridge V2 subscriber {0} invoked {1} with {2} events", subscriber.getArn(),
                        functionArn, batch.events().size());
            }
        } catch (RuntimeException e) {
            LOG.warnv("EventBridge V2 subscriber {0} failed to invoke {1}: {2}", subscriber.getArn(), functionArn,
                    e.getMessage());
        }
    }

    private void deliverToQueue(SubscriberV2 subscriber, PublishedEvent event) {
        String queueArn = subscriber.getInvokeConfiguration().path("TargetArn").asText();
        try {
            JsonNode parameters = subscriber.getInvokeConfiguration().path("SqsParameters");
            String groupId = parameter(parameters, "SqsParameters", "MessageGroupId", event);
            String deduplicationId = parameter(parameters, "SqsParameters", "MessageDeduplicationId", event);
            String delay = parameter(parameters, "SqsParameters", "DelaySeconds", event);
            Map<String, MessageAttributeValue> attributes = messageAttributes(parameters.path("MessageAttributes"), event);
            String region = AwsArnUtils.parse(queueArn).region();
            sqsService.sendMessage(AwsArnUtils.arnToQueueUrl(queueArn, baseUrl), body(subscriber, event),
                    delay == null ? null : Integer.valueOf(delay), groupId, deduplicationId,
                    attributes.isEmpty() ? null : attributes, region);
            LOG.debugv("EventBridge V2 subscriber {0} delivered to {1}", subscriber.getArn(), queueArn);
        } catch (AwsException | IllegalArgumentException e) {
            LOG.warnv("EventBridge V2 subscriber {0} failed to deliver to {1}: {2}", subscriber.getArn(), queueArn,
                    e.getMessage());
        }
    }

    static String body(SubscriberV2 subscriber, PublishedEvent event) {
        if (withMetadata(subscriber)) {
            return event.withMetadata().toString();
        }
        if (event.rawData() != null) {
            return event.rawData();
        }
        JsonNode data = event.data();
        return data.isTextual() ? data.textValue() : data.toString();
    }

    private static boolean withMetadata(SubscriberV2 subscriber) {
        JsonNode transformer = subscriber.getTransformer();
        return transformer != null && "WITH_METADATA".equals(transformer.path("Type").asText("RAW"));
    }

    private static String parameter(JsonNode parameters, String block, String name, PublishedEvent event) {
        JsonNode value = parameters.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        return resolve(value.asText(), block + "." + name, event);
    }

    private static Map<String, MessageAttributeValue> messageAttributes(JsonNode attributes, PublishedEvent event) {
        Map<String, MessageAttributeValue> resolved = new LinkedHashMap<>();
        attributes.properties().forEach(attribute -> {
            JsonNode value = attribute.getValue();
            String dataType = value.path("DataType").asText("String");
            String name = resolve(attribute.getKey(), "SqsParameters.MessageAttributes", event);
            if (value.hasNonNull("BinaryValue")) {
                resolved.put(name, new MessageAttributeValue(Base64.getDecoder().decode(value.get("BinaryValue").asText()),
                        dataType));
            } else {
                resolved.put(name, new MessageAttributeValue(
                        resolve(value.path("StringValue").asText(""), "SqsParameters.MessageAttributes." + name, event), dataType));
            }
        });
        return resolved;
    }

    private static String resolve(String value, String parameter, PublishedEvent event) {
        Optional<String> resolved = EventExpressions.resolve(value, event);
        return resolved.orElseThrow(() -> new IllegalArgumentException(
                parameter + " expression " + value + " produced no value"));
    }
}
