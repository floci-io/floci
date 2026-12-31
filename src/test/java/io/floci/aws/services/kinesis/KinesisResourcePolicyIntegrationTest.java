package io.floci.aws.services.kinesis;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.InvalidArgumentException;
import software.amazon.awssdk.services.kinesis.model.ResourceNotFoundException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * PutResourcePolicy, GetResourcePolicy and DeleteResourcePolicy as Terraform's {@code aws_kinesis_resource_policy}
 * drives them: put on create and update, get on read, delete on destroy, for a stream or a consumer ARN.
 */
@QuarkusTest
class KinesisResourcePolicyIntegrationTest {

    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",\
            "Principal":{"AWS":"arn:aws:iam::111122223333:root"},\
            "Action":"kinesis:GetRecords","Resource":"*"}]}""";

    private KinesisClient kinesis;
    private String stream;
    private String streamArn;

    @BeforeEach
    void createStream() {
        kinesis = AwsTestClients.create(KinesisClient.builder(), "test", Region.EU_CENTRAL_2);
        stream = "policy-" + UUID.randomUUID();
        kinesis.createStream(request -> request.streamName(stream).shardCount(1));
        streamArn = kinesis.describeStreamSummary(request -> request.streamName(stream))
                .streamDescriptionSummary().streamARN();
    }

    @AfterEach
    void deleteStream() {
        kinesis.deleteStream(request -> request.streamName(stream).enforceConsumerDeletion(true));
        kinesis.close();
    }

    @Test
    void getReturnsThePolicyPutOnAStream() {
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));

        assertEquals(POLICY, kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void putReplacesTheStreamsPolicy() {
        String updated = POLICY.replace("kinesis:GetRecords", "kinesis:DescribeStream");
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(updated));

        assertEquals(updated, kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void aMalformedPolicyIsRejectedAndKeepsTheStoredOne() {
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));

        assertThrows(InvalidArgumentException.class,
                () -> kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy("not-json")));

        assertEquals(POLICY, kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void aPutWithoutPolicyIsRejectedAndKeepsTheStoredOne() {
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));

        assertThrows(InvalidArgumentException.class,
                () -> kinesis.putResourcePolicy(request -> request.resourceARN(streamArn)));

        assertEquals(POLICY, kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void getReturnsAnEmptyDocumentForAStreamWithoutAPolicy() {
        assertEquals("{}", kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void deleteRemovesTheStreamsPolicy() {
        kinesis.putResourcePolicy(request -> request.resourceARN(streamArn).policy(POLICY));

        kinesis.deleteResourcePolicy(request -> request.resourceARN(streamArn));

        assertEquals("{}", kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void deleteWithoutAPolicyIsResourceNotFound() {
        assertThrows(ResourceNotFoundException.class,
                () -> kinesis.deleteResourcePolicy(request -> request.resourceARN(streamArn)));
    }

    @Test
    void consumerKeepsItsOwnPolicy() {
        String consumerArn = kinesis.registerStreamConsumer(request -> request.streamARN(streamArn)
                .consumerName("policy-consumer")).consumer().consumerARN();

        kinesis.putResourcePolicy(request -> request.resourceARN(consumerArn).policy(POLICY));

        assertEquals(POLICY, kinesis.getResourcePolicy(request -> request.resourceARN(consumerArn)).policy());
        assertEquals("{}", kinesis.getResourcePolicy(request -> request.resourceARN(streamArn)).policy());
    }

    @Test
    void policyCallsOnAMissingStreamAreResourceNotFound() {
        String missingArn = streamArn.replace(stream, "missing-" + UUID.randomUUID());

        assertThrows(ResourceNotFoundException.class,
                () -> kinesis.putResourcePolicy(request -> request.resourceARN(missingArn).policy(POLICY)));
        assertThrows(ResourceNotFoundException.class,
                () -> kinesis.getResourcePolicy(request -> request.resourceARN(missingArn)));
        assertThrows(ResourceNotFoundException.class,
                () -> kinesis.deleteResourcePolicy(request -> request.resourceARN(missingArn)));
    }
}
