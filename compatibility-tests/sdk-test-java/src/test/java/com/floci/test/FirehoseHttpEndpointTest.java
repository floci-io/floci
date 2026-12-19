package com.floci.test;

import org.junit.jupiter.api.*;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.firehose.model.*;

import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@DisplayName("Firehose HTTP endpoint destination")
class FirehoseHttpEndpointTest {

    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/firehose-role";

    @Test
    @DisplayName("Create, describe and update an HTTP endpoint destination")
    void describeAndUpdateHttpEndpointDestination() {
        String name = "sdk-http-stream-" + UUID.randomUUID().toString().substring(0, 8);
        try (FirehoseClient firehose = TestFixtures.firehoseClient()) {
            firehose.createDeliveryStream(request -> request
                    .deliveryStreamName(name)
                    .httpEndpointDestinationConfiguration(destination -> destination
                            .endpointConfiguration(endpoint -> endpoint
                                    .url("https://example.com/ingest").name("example").accessKey("key"))
                            .roleARN(ROLE_ARN)
                            .s3Configuration(s3 -> s3
                                    .bucketARN("arn:aws:s3:::floci-firehose-sdk-test")
                                    .roleARN(ROLE_ARN))));
            try {
                HttpEndpointDestinationDescription created = describe(firehose, name)
                        .destinations().get(0).httpEndpointDestinationDescription();
                assertThat(created.endpointConfiguration().url()).isEqualTo("https://example.com/ingest");
                assertThat(created.endpointConfiguration().name()).isEqualTo("example");
                assertThat(created.s3DestinationDescription().bucketARN())
                        .isEqualTo("arn:aws:s3:::floci-firehose-sdk-test");

                firehose.updateDestination(request -> request
                        .deliveryStreamName(name)
                        .currentDeliveryStreamVersionId("1")
                        .destinationId("destinationId-000000000001")
                        .httpEndpointDestinationUpdate(update -> update
                                .endpointConfiguration(endpoint -> endpoint.url("https://example.com/ingest2"))));

                DeliveryStreamDescription updated = describe(firehose, name);
                assertThat(updated.versionId()).isEqualTo("2");
                assertThat(updated.destinations().get(0).httpEndpointDestinationDescription()
                        .endpointConfiguration().url()).isEqualTo("https://example.com/ingest2");
            } finally {
                firehose.deleteDeliveryStream(request -> request.deliveryStreamName(name));
            }
        }
    }

    private static DeliveryStreamDescription describe(FirehoseClient firehose, String name) {
        return firehose.describeDeliveryStream(request -> request.deliveryStreamName(name))
                .deliveryStreamDescription();
    }
}
