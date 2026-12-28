package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;

/** The {@code ResourceNotFoundException} of a missing stream, shard or consumer. AWS words it per operation. */
final class KinesisNotFound {

    private KinesisNotFound() {
    }

    static AwsException stream(String streamName, String accountId) {
        return notFound("Stream " + streamName + " under account " + accountId + " not found.");
    }

    static AwsException shard(String shardId, String streamName, String accountId) {
        return notFound("Could not find shard " + shardId + " in stream " + streamName + " under account " + accountId
                + ".");
    }

    /**
     * What GetShardIterator and SubscribeToShard answer for a missing shard. GetShardIterator answers it for a
     * missing stream too.
     */
    static AwsException iteratorShard(String shardId, String streamName, String accountId) {
        if (!KinesisShardId.isNumbered(shardId)) {
            return shard(shardId, streamName, accountId);
        }
        return notFound("Shard " + shardId + " in stream " + streamName + " under account " + accountId
                + " does not exist");
    }

    static AwsException consumerNamed(String streamArn, String consumerName) {
        AwsArnUtils.Arn stream = AwsArnUtils.parse(streamArn);
        return notFound("Consumer " + consumerName + " under stream: " + stream.resourceId() + ", account "
                + stream.accountId() + " not found.");
    }

    static AwsException consumer(KinesisConsumerArn arn) {
        AwsArnUtils.Arn stream = AwsArnUtils.parse(arn.streamArn());
        return notFound("Consumer " + arn.consumerName() + " with creation timestamp " + arn.creationTimestamp()
                + " under stream: " + stream.resourceId() + ", account " + stream.accountId() + " not found.");
    }

    static AwsException consumerOfAPolicy(KinesisConsumerArn arn) {
        AwsArnUtils.Arn stream = AwsArnUtils.parse(arn.streamArn());
        return notFound("Consumer " + arn.consumerName() + " with creation timestamp " + arn.creationTimestamp()
                + " under stream " + stream.resourceId() + " and account " + stream.accountId() + " not found.");
    }

    private static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 400);
    }
}
