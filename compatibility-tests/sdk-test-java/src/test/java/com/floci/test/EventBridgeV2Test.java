package com.floci.test;

import org.jboss.logging.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.BusState;
import software.amazon.awssdk.services.eventbridgev2.model.CreateEventBusResponse;
import software.amazon.awssdk.services.eventbridgev2.model.DescribeEventBusResponse;
import software.amazon.awssdk.services.eventbridgev2.model.FilterScope;
import software.amazon.awssdk.services.eventbridgev2.model.InvalidInputException;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsResponse;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceAlreadyExistsException;
import software.amazon.awssdk.services.eventbridgev2.model.TransformerType;
import software.amazon.awssdk.services.eventbridgev2.model.UpdateEventBusResponse;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

@DisplayName("EventBridge V2 event buses")
class EventBridgeV2Test {

    private static final Logger LOG = Logger.getLogger(EventBridgeV2Test.class);

    @Test
    @DisplayName("CreateEventBus returns an event-busv2 ARN and refuses a second bus of the same name")
    void createEventBus() {
        String name = TestFixtures.uniqueName("sdk-busv2");
        try (EventBridgeV2Client client = TestFixtures.eventBridgeV2Client()) {
            String arn = null;
            try {
                CreateEventBusResponse created = client.createEventBus(request -> request.name(name)
                        .description("Order events")
                        .storageConfiguration(storage -> storage.retentionPeriodInDays(7))
                        .tags(Map.of("team", "orders")));
                arn = created.eventBusArn();

                assertThat(arn).matches("arn:aws[a-z-]*:events:[a-z0-9-]+:\\d{12}:event-busv2/" + name + "/[a-z0-9]{25}");
                assertThat(created.name()).isEqualTo(name);
                assertThat(created.description()).isEqualTo("Order events");
                assertThat(created.storageConfiguration().retentionPeriodInDays()).isEqualTo(7);
                assertThat(created.state()).isIn(BusState.CREATING, BusState.ACTIVE);
                assertThat(created.creationTime()).isBefore(Instant.now().plusSeconds(60));

                assertThatThrownBy(() -> client.createEventBus(request -> request.name(name)))
                        .isInstanceOf(ResourceAlreadyExistsException.class);
            } finally {
                deleteBestEffort(client, arn);
            }
        }
    }

    @Test
    @DisplayName("UpdateEventBus changes the settings it names and keeps the rest")
    void updateEventBus() {
        String name = TestFixtures.uniqueName("sdk-busv2-update");
        try (EventBridgeV2Client client = TestFixtures.eventBridgeV2Client()) {
            String arn = null;
            try {
                arn = client.createEventBus(request -> request.name(name)).eventBusArn();
                String busArn = arn;
                client.waiter().waitUntilEventBusActive(request -> request.eventBusArn(busArn));

                UpdateEventBusResponse updated = client.updateEventBus(request -> request.eventBusArn(busArn)
                        .description("Order events"));
                assertThat(updated.eventBusArn()).isEqualTo(busArn);
                assertThat(updated.name()).isEqualTo(name);
                assertThat(updated.description()).isEqualTo("Order events");
                assertThat(updated.state()).isEqualTo(BusState.ACTIVE);
                assertThat(client.describeEventBus(request -> request.eventBusArn(busArn)).description())
                        .isEqualTo("Order events");

                UpdateEventBusResponse retentionOnly = client.updateEventBus(request -> request.eventBusArn(busArn)
                        .storageConfiguration(storage -> storage.retentionPeriodInDays(7)));
                assertThat(retentionOnly.storageConfiguration().retentionPeriodInDays()).isEqualTo(7);
                DescribeEventBusResponse described = client.describeEventBus(request -> request
                        .eventBusArn(busArn));
                assertThat(described.description()).isEqualTo("Order events");
                assertThat(described.storageConfiguration().retentionPeriodInDays()).isEqualTo(7);
            } finally {
                deleteBestEffort(client, arn);
            }
        }
    }

    @Test
    @DisplayName("CreateEventBus refuses an invalid name")
    void createEventBusRejectsAnInvalidName() {
        try (EventBridgeV2Client client = TestFixtures.eventBridgeV2Client()) {
            assertThatThrownBy(() -> client.createEventBus(request -> request.name("not a valid name")))
                    .isInstanceOf(InvalidInputException.class);
        }
    }

    @Test
    @DisplayName("A subscriber delivers the events its FilterConfiguration matches to an SQS queue")
    void subscriberDeliversFilteredEventsToSqs() throws Exception {
        assumeFalse(TestFixtures.isRealAws(), "Needs a delivery role with sqs:SendMessage on real AWS");
        String suffix = TestFixtures.uniqueName("busv2");
        try (EventBridgeV2Client events = TestFixtures.eventBridgeV2Client();
             SqsClient sqs = TestFixtures.sqsClient()) {
            String queueUrl = sqs.createQueue(request -> request.queueName(suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String bus = events.createEventBus(request -> request.name(suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("large-orders").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn)
                            .roleArn("arn:aws:iam::000000000000:role/EventBusDelivery"))
                    .filterConfiguration(filters -> filters.filters(filter -> filter.scope(FilterScope.DATA)
                            .pattern("{\"detail\":{\"total\":[{\"numeric\":[\">\",500]}]}}")))).subscriberArn();
            try {
                events.putEvents(request -> request.eventBusArn(bus).entries(
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"total\":750}"),
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"total\":5}")));

                List<Message> messages = sqs.receiveMessage(request -> request.queueUrl(queueUrl)
                        .maxNumberOfMessages(10).waitTimeSeconds(2)).messages();
                assertThat(messages).hasSize(1);
                assertThat(messages.get(0).body()).contains("\"total\":750").contains("\"detail-type\":\"Order Placed\"");            } finally {
                events.deleteSubscriber(request -> request.subscriberArn(subscriber));
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    @Test
    @DisplayName("A subscriber publishes its events to an SNS topic that fans them out to an SQS queue")
    void subscriberDeliversEventsToSns() {
        assumeFalse(TestFixtures.isRealAws(), "Needs a delivery role with sns:Publish on real AWS");
        String suffix = TestFixtures.uniqueName("busv2");
        try (EventBridgeV2Client events = TestFixtures.eventBridgeV2Client();
             SqsClient sqs = TestFixtures.sqsClient();
             SnsClient sns = TestFixtures.snsClient()) {
            String queueUrl = sqs.createQueue(request -> request.queueName(suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String topicArn = sns.createTopic(request -> request.name(suffix)).topicArn();
            sns.subscribe(request -> request.topicArn(topicArn).protocol("sqs").endpoint(queueArn)
                    .attributes(Map.of("RawMessageDelivery", "true")));
            String bus = events.createEventBus(request -> request.name(suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("to-topic").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(topicArn)
                            .roleArn("arn:aws:iam::000000000000:role/EventBusDelivery"))).subscriberArn();
            try {
                events.putEvents(request -> request.eventBusArn(bus).entries(
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"total\":750}"),
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"total\":5}")));

                List<Message> messages = new ArrayList<>();
                for (int poll = 0; poll < 5 && messages.size() < 2; poll++) {
                    messages.addAll(sqs.receiveMessage(request -> request.queueUrl(queueUrl)
                            .maxNumberOfMessages(10).waitTimeSeconds(2)).messages());
                }
                assertThat(messages).hasSize(2);
                assertThat(messages).extracting(Message::body).anyMatch(body -> body.contains("\"total\":750"));
            } finally {
                events.deleteSubscriber(request -> request.subscriberArn(subscriber));
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sns.deleteTopic(request -> request.topicArn(topicArn));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    @Test
    @DisplayName("PutRawEvents delivers JSON as sent and bytes as Base64 to an SQS queue")
    void putRawEventsDeliversToSqs() {
        assumeFalse(TestFixtures.isRealAws(), "Needs a delivery role with sqs:SendMessage on real AWS");
        String suffix = TestFixtures.uniqueName("busv2-raw");
        try (EventBridgeV2Client events = TestFixtures.eventBridgeV2Client();
             SqsClient sqs = TestFixtures.sqsClient()) {
            String queueUrl = sqs.createQueue(request -> request.queueName(suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String bus = events.createEventBus(request -> request.name(suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("raw").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn)
                            .roleArn("arn:aws:iam::000000000000:role/EventBusDelivery"))).subscriberArn();
            try {
                PutRawEventsResponse response = events.putRawEvents(request -> request.eventBusArn(bus).entries(
                        entry -> entry.data(SdkBytes.fromUtf8String("{\"n\":1.50}"))
                                .systemMetadata(system -> system.contentType("application/json")),
                        entry -> entry.data(SdkBytes.fromByteArray(new byte[] {1, 2, 3}))
                                .systemMetadata(system -> system.contentType("application/octet-stream"))));

                assertThat(response.failedEntryCount()).isZero();
                List<Message> messages = sqs.receiveMessage(request -> request.queueUrl(queueUrl)
                        .maxNumberOfMessages(10).waitTimeSeconds(2)).messages();
                assertThat(messages).extracting(Message::body).containsExactlyInAnyOrder("{\"n\":1.50}", "AQID");
            } finally {
                events.deleteSubscriber(request -> request.subscriberArn(subscriber));
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    @Test
    @DisplayName("A JSONATA transformer delivers the string its expression gives to an SQS queue")
    void jsonataTransformerDeliversToSqs() {
        assumeFalse(TestFixtures.isRealAws(), "Needs a delivery role with sqs:SendMessage on real AWS");
        String suffix = TestFixtures.uniqueName("busv2-jsonata");
        try (EventBridgeV2Client events = TestFixtures.eventBridgeV2Client();
             SqsClient sqs = TestFixtures.sqsClient()) {
            String queueUrl = sqs.createQueue(request -> request.queueName(suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String bus = events.createEventBus(request -> request.name(suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("jsonata").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn)
                            .roleArn("arn:aws:iam::000000000000:role/EventBusDelivery"))
                    .transformer(transformer -> transformer.type(TransformerType.JSONATA).jsonataConfiguration(
                            jsonata -> jsonata.expression("{% 'order ' & $events.Data.detail.id %}")))).subscriberArn();
            try {
                events.putEvents(request -> request.eventBusArn(bus).entries(
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-1\"}")));

                List<Message> messages = sqs.receiveMessage(request -> request.queueUrl(queueUrl)
                        .maxNumberOfMessages(10).waitTimeSeconds(2)).messages();
                assertThat(messages).extracting(Message::body).containsExactly("order o-1");
            } finally {
                events.deleteSubscriber(request -> request.subscriberArn(subscriber));
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    @Test
    @DisplayName("A subscriber forwards its events to another event bus, whose subscriber delivers them to an SQS queue")
    void subscriberForwardsEventsToAnotherBus() {
        assumeFalse(TestFixtures.isRealAws(), "Needs delivery roles with events:PutRawEvents and sqs:SendMessage on real AWS");
        String suffix = TestFixtures.uniqueName("busv2-forward");
        try (EventBridgeV2Client events = TestFixtures.eventBridgeV2Client();
             SqsClient sqs = TestFixtures.sqsClient()) {
            String queueUrl = sqs.createQueue(request -> request.queueName(suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            String source = events.createEventBus(request -> request.name(suffix + "-source")).eventBusArn();
            String target = events.createEventBus(request -> request.name(suffix + "-target")).eventBusArn();
            String toQueue = events.createSubscriber(request -> request.name("to-queue").eventBusArn(target)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn)
                            .roleArn("arn:aws:iam::000000000000:role/EventBusDelivery"))
                    .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA))).subscriberArn();
            String toBus = events.createSubscriber(request -> request.name("to-bus").eventBusArn(source)
                    .invokeConfiguration(invoke -> invoke.targetArn(target)
                            .roleArn("arn:aws:iam::000000000000:role/EventBusDelivery")
                            .eventBusV2Parameters(parameters -> parameters
                                    .metadata(Map.of("order", "{% $events.Data.detail.id %}"))))).subscriberArn();
            try {
                events.putEvents(request -> request.eventBusArn(source).entries(
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-1\"}")));

                List<Message> messages = new ArrayList<>();
                for (int poll = 0; poll < 5 && messages.isEmpty(); poll++) {
                    messages.addAll(sqs.receiveMessage(request -> request.queueUrl(queueUrl)
                            .maxNumberOfMessages(10).waitTimeSeconds(2)).messages());
                }
                assertThat(messages).hasSize(1);
                assertThat(messages.get(0).body()).contains("\"detail\":{\"id\":\"o-1\"}")
                        .contains("\"Metadata\":{\"order\":\"o-1\"}");
            } finally {
                events.deleteSubscriber(request -> request.subscriberArn(toBus));
                events.deleteSubscriber(request -> request.subscriberArn(toQueue));
                events.deleteEventBus(request -> request.eventBusArn(source));
                events.deleteEventBus(request -> request.eventBusArn(target));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    private static void deleteBestEffort(EventBridgeV2Client client, String arn) {
        if (arn == null) {
            return;
        }
        try {
            client.deleteEventBus(request -> request.eventBusArn(arn));
        } catch (Exception cleanupError) {
            LOG.warnv(cleanupError, "Best-effort cleanup failed for eventBusArn={0}", arn);
        }
    }
}
