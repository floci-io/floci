package io.floci.aws.services.eventbridgev2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.AccessDeniedException;
import software.amazon.awssdk.services.eventbridgev2.model.EventSourceConfiguration;
import software.amazon.awssdk.services.eventbridgev2.model.InvalidStateException;
import software.amazon.awssdk.services.eventbridgev2.model.LimitExceededException;
import software.amazon.awssdk.services.eventbridgev2.model.ListTagsForResourceResponse;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceNotFoundException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TagResource, UntagResource and ListTagsForResource of EventBridge V2, through the SDK. */
@QuarkusTest
class EventBridgeV2TaggingIntegrationTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:tagged";

    @Test
    void aBusIsTaggedListedInAwsOrderAndUntagged() {
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-tag-" + suffix())).eventBusArn();

            events.tagResource(request -> request.resourceArn(bus)
                    .tags(Map.of("c", "1", "k", "2", "s", "3", "t", "4")));

            assertEquals(List.of("c", "s", "k", "t"), List.copyOf(events.listTagsForResource(
                    request -> request.resourceArn(bus)).tags().keySet()));

            events.untagResource(request -> request.resourceArn(bus).tagKeys("c", "t", "missing"));

            assertEquals(Map.of("k", "2", "s", "3"),
                    events.listTagsForResource(request -> request.resourceArn(bus)).tags());
        }
    }

    @Test
    void aBusWithoutTagsListsAnEmptyMap() {
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-tag-none-" + suffix())).eventBusArn();

            ListTagsForResourceResponse listed = events.listTagsForResource(request -> request.resourceArn(bus));

            assertTrue(listed.hasTags());
            assertTrue(listed.tags().isEmpty());
        }
    }

    @Test
    void aSubscriberIsTagged() {
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-tag-sub-" + suffix())).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("sub").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(QUEUE).roleArn(ROLE))).subscriberArn();

            events.tagResource(request -> request.resourceArn(subscriber).tags(Map.of("team", "orders")));

            assertEquals(Map.of("team", "orders"),
                    events.listTagsForResource(request -> request.resourceArn(subscriber)).tags());
        }
    }

    @Test
    void aResourceThatDoesNotExistIsNotFound() {
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-tag-gone-" + suffix())).eventBusArn();
            String other = bus.substring(0, bus.lastIndexOf('/') + 1) + "zzzzzzzzzzzzzzzzzzzzzzzzz";

            ResourceNotFoundException wrongId = assertThrows(ResourceNotFoundException.class,
                    () -> events.tagResource(request -> request.resourceArn(other).tags(Map.of("a", "b"))));
            assertEquals("Event bus not found: " + bus.split("/")[1], wrongId.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void aReservedKeyIsRefused() {
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-tag-aws-" + suffix())).eventBusArn();

            AccessDeniedException reserved = assertThrows(AccessDeniedException.class,
                    () -> events.tagResource(request -> request.resourceArn(bus).tags(Map.of("AWS:x", "v"))));
            assertEquals("Not authorized to set or remove tag keys with the reserved 'aws:' prefix",
                    reserved.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void fiftyOneTagsExceedTheLimit() {
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-tag-max-" + suffix())).eventBusArn();
            Map<String, String> tags = new LinkedHashMap<>();
            for (int i = 0; i < 51; i++) {
                tags.put("k" + i, "v");
            }

            LimitExceededException exceeded = assertThrows(LimitExceededException.class,
                    () -> events.tagResource(request -> request.resourceArn(bus).tags(tags)));
            assertEquals("The maximum number of tags for this resource was exceeded.",
                    exceeded.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void createCallsRefuseAReservedKeyAndMoreThanFiftyTags() {
        try (EventBridgeV2Client events = events()) {
            Map<String, String> tags = new LinkedHashMap<>();
            for (int i = 0; i < 51; i++) {
                tags.put("k" + i, "v");
            }
            AccessDeniedException reserved = assertThrows(AccessDeniedException.class, () -> events.createEventBus(
                    request -> request.name("v2-create-aws-" + suffix()).tags(Map.of("aws:x", "v"))));
            assertEquals("Not authorized to set or remove tag keys with the reserved 'aws:' prefix",
                    reserved.awsErrorDetails().errorMessage());
            LimitExceededException busLimit = assertThrows(LimitExceededException.class, () -> events.createEventBus(
                    request -> request.name("v2-create-max-" + suffix()).tags(tags)));
            assertEquals("The maximum number of tags for this resource was exceeded.",
                    busLimit.awsErrorDetails().errorMessage());

            String bus = events.createEventBus(request -> request.name("v2-create-bus-" + suffix())).eventBusArn();
            LimitExceededException subscriberLimit = assertThrows(LimitExceededException.class,
                    () -> events.createSubscriber(request -> request.name("sub").eventBusArn(bus)
                            .invokeConfiguration(invoke -> invoke.targetArn(QUEUE).roleArn(ROLE)).tags(tags)));
            assertEquals("The maximum number of tags for this resource was exceeded.",
                    subscriberLimit.awsErrorDetails().errorMessage());
            LimitExceededException sourceLimit = assertThrows(LimitExceededException.class,
                    () -> events.createEventSource(request -> request.name("src").eventBusArn(bus).tags(tags)
                            .configuration(EventSourceConfiguration.fromAwsServiceEventsConfiguration(
                                    service -> service.awsService("aws.ssm")))));
            assertEquals("The maximum number of tags for this resource was exceeded.",
                    sourceLimit.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void aRevokedSubscriberCannotBeTagged() {
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-tag-rev-" + suffix())).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("sub").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(QUEUE).roleArn(ROLE))
                    .tags(Map.of("team", "orders"))).subscriberArn();
            events.revokeResource(request -> request.arn(subscriber));

            InvalidStateException revoked = assertThrows(InvalidStateException.class,
                    () -> events.tagResource(request -> request.resourceArn(subscriber).tags(Map.of("a", "b"))));
            assertEquals("Resource is revoked and cannot be tagged", revoked.awsErrorDetails().errorMessage());
            assertEquals(Map.of("team", "orders"),
                    events.listTagsForResource(request -> request.resourceArn(subscriber)).tags());
        }
    }

    private static EventBridgeV2Client events() {
        return AwsTestClients.create(EventBridgeV2Client.builder(), "000000000000", Region.US_EAST_1);
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
