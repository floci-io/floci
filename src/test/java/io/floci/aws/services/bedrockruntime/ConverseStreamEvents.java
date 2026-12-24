package io.floci.aws.services.bedrockruntime;

import io.floci.aws.testing.AwsTestClients;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamOutput;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Collects the events of one ConverseStream call made through the AWS SDK's async client. */
final class ConverseStreamEvents {

    private ConverseStreamEvents() {
    }

    static List<ConverseStreamOutput> collect(String accessKey, Consumer<ConverseStreamRequest.Builder> request)
            throws Exception {
        List<ConverseStreamOutput> events = new CopyOnWriteArrayList<>();
        ConverseStreamResponseHandler handler = ConverseStreamResponseHandler.builder().subscriber(events::add).build();
        try (BedrockRuntimeAsyncClient client = AwsTestClients.createAsync(BedrockRuntimeAsyncClient.builder(),
                accessKey, Region.US_EAST_1)) {
            client.converseStream(request, handler).get(30, TimeUnit.SECONDS);
        }
        return events;
    }
}
