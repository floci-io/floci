package io.floci.aws.services.bedrockruntime;

import io.floci.aws.testing.AwsTestClients;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlockDeltaEvent;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Collects the events of one ConverseStream call made through the AWS SDK's async client. */
final class ConverseStreamEvents {

    private ConverseStreamEvents() {
    }

    static String text(List<ConverseStreamOutput> events) {
        return events.stream().filter(ContentBlockDeltaEvent.class::isInstance)
                .map(event -> ((ContentBlockDeltaEvent) event).delta().text()).collect(Collectors.joining());
    }

    static List<ConverseStreamOutput> collect(String accessKey, Consumer<ConverseStreamRequest.Builder> request)
            throws Exception {
        List<ConverseStreamOutput> events = new CopyOnWriteArrayList<>();
        collect(accessKey, request, events);
        return events;
    }

    /** Adds each event to {@code events} as it arrives, so the events before a failure stay readable. */
    static void collect(String accessKey, Consumer<ConverseStreamRequest.Builder> request,
            List<ConverseStreamOutput> events) throws Exception {
        ConverseStreamResponseHandler handler = ConverseStreamResponseHandler.builder().subscriber(events::add).build();
        try (BedrockRuntimeAsyncClient client = AwsTestClients.createAsync(BedrockRuntimeAsyncClient.builder(),
                accessKey, Region.US_EAST_1)) {
            client.converseStream(request, handler).get(30, TimeUnit.SECONDS);
        }
    }
}
