package io.floci.aws.core.common;

import io.floci.aws.core.common.TaggingApiActions.Needed;
import io.floci.aws.core.common.TaggingApiActions.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The tagging permission of the service owning a resource, which the Resource Groups Tagging API's writes need on it
 * beside their own, as the generated table gives it for the resource's type.
 */
class TaggingApiActionsTest {

    private static final String INSTANCE = "arn:aws:ec2:us-east-1:000000000000:instance/i-0123456789abcdef0";

    /** As the TagResources page's example says: "tag:TagResources, ec2:CreateTags". */
    @Test
    void anInstanceNeedsEc2CreateTagsOrDeleteTags() {
        assertNeeds(INSTANCE, Side.TAG, "ec2:CreateTags");
        assertNeeds(INSTANCE, Side.UNTAG, "ec2:DeleteTags");
    }

    /**
     * As the FailureInfo page says of tagging an alarm ("you need permission to call both TagResources and TagResource
     * in the CloudWatch API"), the TagResources page of a bucket ("you must also have the s3:GetBucketTagging
     * permission") and the UntagResources page of a Glue connection ("glue:GetConnection"). No page says what the other
     * side of any of them needs, so it needs the write's own permission alone.
     */
    @ParameterizedTest
    @CsvSource({"arn:aws:cloudwatch:us-east-1:000000000000:alarm:a1, TAG, cloudwatch:TagResource",
            "arn:aws:s3:::my-bucket, TAG, s3:GetBucketTagging",
            "arn:aws:glue:us-east-1:000000000000:connection/c1, UNTAG, glue:GetConnection"})
    void aTypeAPageNamesOneSideOfNeedsItsActionThereAndNothingOnTheOther(String arn, Side side, String action) {
        assertNeeds(arn, side, action);
        assertEquals(List.of(), TaggingApiActions.needed(arn, side == Side.TAG ? Side.UNTAG : Side.TAG));
    }

    /** Every action of a side is needed, each with the request-tag keys listed for it. */
    @Test
    void aSideOfSeveralActionsNeedsEveryOne() throws IOException {
        TaggingApiActions.Table table = parse("""
                {"namespaces": {"s3": {"bucket": {"tag": ["s3:TagResource", "s3:GetBucketTagging"],
                 "requestKeys": {"s3:TagResource": ["aws:TagKeys"]}}}}}""");
        assertEquals(List.of(new Needed(Side.TAG, "s3:TagResource", List.of("aws:TagKeys")),
                new Needed(Side.TAG, "s3:GetBucketTagging", List.of())), table.needed("arn:aws:s3:::b1", Side.TAG));
    }

    /**
     * The table gives nothing for a resource it has no action for, so the write needs its own {@code tag:} permission
     * alone: a type whose tagging actions no example of the tagging API's pages gives a side ({@code undecided}: an ECS
     * cluster, a Transfer Family server, a queue, a function, a hosted zone, a KMS key, a Cloud Map namespace, a Glue
     * job, a log group and a Kinesis stream among them), API Gateway's resources, none of whose actions the Service
     * Reference marks as only tagging, a type of a namespace the table does not have, one the tagging API does not tag
     * (an S3 object, a schedule), an ARN of the tagging API's own namespace, and what is no ARN.
     */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:ecs:us-east-1:000000000000:cluster/c1",
            "arn:aws:transfer:us-east-1:000000000000:server/s-01234567890abcdef",
            "arn:aws:sqs:us-east-1:000000000000:q1",
            "arn:aws:lambda:us-east-1:000000000000:function:f1", "arn:aws:route53:::hostedzone/Z123",
            "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab",
            "arn:aws:servicediscovery:us-east-1:000000000000:namespace/ns-1",
            "arn:aws:glue:us-east-1:000000000000:job/j1",
            "arn:aws:logs:us-east-1:000000000000:log-group:g1",
            "arn:aws:kinesis:us-east-1:000000000000:stream/s1",
            "arn:aws:elasticfilesystem:us-east-1:000000000000:file-system/fs-1",
            "arn:aws:kinesisvideo:us-east-1:000000000000:stream/v1/1700000000000",
            "arn:aws:apigateway:us-east-1::/restapis/a1b2c3", "arn:aws:apigateway:us-east-1::/apis/d4e5f6",
            "arn:aws:nosuchservice:us-east-1:000000000000:x/y", "arn:aws:s3:::my-bucket/key.txt",
            "arn:aws:scheduler:us-east-1:000000000000:schedule/default/nightly",
            "arn:aws:tag:us-east-1:000000000000:anything", "not-an-arn"})
    void aResourceTheTableHasNoActionForNeedsNothingBesideTheWritesOwn(String arn) {
        for (Side side : Side.values()) {
            assertEquals(List.of(), TaggingApiActions.needed(arn, side), side.key());
        }
    }

    /** A type with an action for one side alone needs nothing on the other. */
    @Test
    void aOneSidedTypeNeedsNothingOnItsMissingSide() throws IOException {
        TaggingApiActions.Table table = parse("""
                {"namespaces": {"memorydb": {"reservednode": {"tag": ["memorydb:TagResource"]}}}}""");
        String node = "arn:aws:memorydb:us-east-1:000000000000:reservednode/r1";
        assertEquals("memorydb:TagResource", only(table.needed(node, Side.TAG)).action());
        assertEquals(List.of(), table.needed(node, Side.UNTAG));
    }

    /**
     * The events namespace carries KMS's alias format, but an alias ARN's service segment is KMS's, so an EventBridge
     * action is never checked for it.
     */
    @Test
    void aKmsAliasIsNotMatchedUnderEvents() throws IOException {
        TaggingApiActions.Table table = parse("""
                {"namespaces": {"events": {"alias": {"tag": ["events:TagResource"]}}}}""");
        assertEquals(List.of(), table.needed("arn:aws:kms:us-east-1:000000000000:alias/app", Side.TAG));
    }

    /**
     * Each action takes the request-tag keys the Service Reference lists for it: a tag gives
     * {@code aws:RequestTag/<key>} and {@code aws:TagKeys}, an untag {@code aws:TagKeys} alone, and an action that
     * lists neither none. Nothing a create has, such as {@code ec2:CreateAction}.
     */
    @Test
    void eachActionTakesTheRequestTagKeysListedForIt() throws IOException {
        Map<String, String> tags = Map.of("team", "a");
        assertEquals(Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team")),
                need(INSTANCE, Side.TAG).conditions(tags, null));
        assertEquals(Map.of("aws:TagKeys", List.of("team")),
                need(INSTANCE, Side.UNTAG).conditions(null, List.of("team")));
        assertEquals(Map.of(), need("arn:aws:s3:::my-bucket", Side.TAG).conditions(tags, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}",
        "{\"namespaces\": {\"sqs\": {}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"TagQueue\"]}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": []}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": \"sqs:TagQueue\"}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"extra\": 1}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"],"
                + " \"requestKeys\": {\"sqs:TagQueue\": [\"sqs:QueueName\"]}}}}}",
    })
    void aMalformedTableFailsToLoad(String document) {
        assertThrows(IllegalStateException.class, () -> parse(document));
    }

    private static TaggingApiActions.Table parse(String document) throws IOException {
        return TaggingApiActions.parse(new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertNeeds(String arn, Side side, String action) {
        assertEquals(action, need(arn, side).action(), arn + " " + side);
    }

    private static Needed need(String arn, Side side) {
        return only(TaggingApiActions.needed(arn, side));
    }

    private static Needed only(List<Needed> needed) {
        assertEquals(1, needed.size(), needed.toString());
        return needed.getFirst();
    }
}
