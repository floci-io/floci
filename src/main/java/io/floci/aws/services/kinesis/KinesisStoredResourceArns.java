package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * IAM's lookup of what Kinesis Data Streams holds, for the {@code kinesis} namespace: the tags of a stream or a
 * consumer, the KMS key a stream is encrypted under, and the stream a shard iterator reads.
 */
@ApplicationScoped
public class KinesisStoredResourceArns implements StoredResourceArns {

    private static final String NAMESPACE = "kinesis";
    private static final String STREAM = "stream/";
    private static final String CONSUMER = "/consumer/";
    private static final String KEY_ID = "KeyId";
    private static final String SHARD_ITERATOR = "ShardIterator";

    private final KinesisService kinesis;

    @Inject
    public KinesisStoredResourceArns(KinesisService kinesis) {
        this.kinesis = kinesis;
    }

    @Override
    public String namespace() {
        return NAMESPACE;
    }

    /** A request names a stream by its name or ARN and a consumer by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The stream a {@code ShardIterator} reads, in the account the iterator was taken in (the request's, for one taken
     * before iterators named their account); none for an iterator GetRecords refuses.
     */
    @Override
    public List<String> through(String member, String value, String region) {
        return SHARD_ITERATOR.equals(member) ? kinesis.streamArnOfIterator(value, region).stream().toList() : List.of();
    }

    /** The KMS key a stream is encrypted under, as DescribeStream gives its {@code KeyId}, in the ARN's own account. */
    @Override
    public Optional<String> recorded(String arn, String member) {
        if (!KEY_ID.equals(member) || !AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Optional.empty();
        }
        String resource = AwsArnUtils.parse(arn).resource();
        return resource.startsWith(STREAM) && !resource.contains(CONSUMER)
                ? kinesis.streamKeyInAccount(arn, resource.substring(STREAM.length()))
                : Optional.empty();
    }

    /**
     * The tags of the stream or the consumer whose ARN is {@code arn}, in the account the ARN names, as its policy is
     * read: an action the Kinesis Data Streams guide lists as one a policy can share acts on another account's stream
     * or consumer, whose tags its conditions then read. A consumer's ARN, a stream's with {@code /consumer/} and the
     * consumer after it, reads the consumer held under that ARN; a stream's reads the stream of its name, matched on the
     * whole ARN it records. A tag without a value reads as an empty one. Tag calls give the resource a new map, so the
     * read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, NAMESPACE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String resource = parsed.resource();
        if (account.isEmpty() || !resource.startsWith(STREAM)) {
            return Map.of();
        }
        Map<String, String> tags = resource.contains(CONSUMER)
                ? kinesis.consumerTagsInAccount(account, arn)
                : kinesis.streamTagsInAccount(account, arn, resource.substring(STREAM.length()));
        return StoredResourceArns.withEmptyValues(tags);
    }
}
