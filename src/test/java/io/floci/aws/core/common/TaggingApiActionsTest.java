package io.floci.aws.core.common;

import io.floci.aws.core.common.TaggingApiActions.Needed;
import io.floci.aws.core.common.TaggingApiActions.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The tagging permission of the service owning a resource, which the Resource Groups Tagging API's writes need on it
 * beside their own, as the generated table gives it for the resource's type.
 */
class TaggingApiActionsTest {

    private static final String CLUSTER = "arn:aws:ecs:us-east-1:000000000000:cluster/c1";
    private static final String INSTANCE = "arn:aws:ec2:us-east-1:000000000000:instance/i-0123456789abcdef0";

    /** AWS's Smithy models give ECS's tagging operations: its {@code aws.api#tagEnabled} takes the default ones. */
    @Test
    void anEcsClusterNeedsEcsTagResourceOrUntagResource() {
        assertNeeds(CLUSTER, Side.TAG, "ecs:TagResource");
        assertNeeds(CLUSTER, Side.UNTAG, "ecs:UntagResource");
    }

    /** As the TagResources page's example says: "tag:TagResources, ec2:CreateTags". */
    @Test
    void anInstanceNeedsEc2CreateTagsOrDeleteTags() {
        assertNeeds(INSTANCE, Side.TAG, "ec2:CreateTags");
        assertNeeds(INSTANCE, Side.UNTAG, "ec2:DeleteTags");
    }

    /** Only a proxy is tagged with {@code elasticloadbalancing:TagResource}, so only it has an action. */
    @Test
    void eachLoadBalancingTypeIsReadOnItsOwn() {
        assertNeeds("arn:aws:elasticloadbalancing:us-east-1:000000000000:proxy/db:0123", Side.TAG,
                "elasticloadbalancing:TagResource");
        assertEquals(Optional.empty(), TaggingApiActions.needed(
                "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/web/50dc6c495c0c9188", Side.TAG));
    }

    /**
     * The table gives nothing for a resource it has no action for, so the write needs its own {@code tag:} permission
     * alone: a type whose tagging actions no vendored source says tag or untag it ({@code undecided}: a queue, a
     * function, a hosted zone, a KMS key, a Cloud Map namespace, a Glue connection, an S3 bucket, a log group, a
     * Kinesis stream, an EFS file system and a Kinesis Video Streams stream), API Gateway's resources, none of whose
     * actions the Service Reference marks as only tagging, a type of a namespace the table does not have, one the
     * tagging API does not tag (an S3 object, a schedule), an ARN of the tagging API's own namespace, and what is no
     * ARN.
     */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:sqs:us-east-1:000000000000:q1",
            "arn:aws:lambda:us-east-1:000000000000:function:f1", "arn:aws:route53:::hostedzone/Z123",
            "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab",
            "arn:aws:servicediscovery:us-east-1:000000000000:namespace/ns-1",
            "arn:aws:glue:us-east-1:000000000000:connection/c1", "arn:aws:s3:::my-bucket",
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
            assertEquals(Optional.empty(), TaggingApiActions.needed(arn, side), side.key());
        }
    }

    /** A type with an action for one side alone needs nothing on the other. */
    @Test
    void aOneSidedTypeNeedsNothingOnItsMissingSide() throws IOException {
        TaggingApiActions.Table table = parse("""
                {"namespaces": {"memorydb": {"reservednode": {"tag": "memorydb:TagResource"}}}}""");
        String node = "arn:aws:memorydb:us-east-1:000000000000:reservednode/r1";
        assertEquals("memorydb:TagResource", table.needed(node, Side.TAG).orElseThrow().action());
        assertEquals(Optional.empty(), table.needed(node, Side.UNTAG));
    }

    /**
     * The events namespace carries KMS's alias format, but an alias ARN's service segment is KMS's, so an EventBridge
     * action is never checked for it.
     */
    @Test
    void aKmsAliasIsNotMatchedUnderEvents() throws IOException {
        TaggingApiActions.Table table = parse("""
                {"namespaces": {"events": {"alias": {"tag": "events:TagResource"}}}}""");
        assertEquals(Optional.empty(), table.needed("arn:aws:kms:us-east-1:000000000000:alias/app", Side.TAG));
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
                need(CLUSTER, Side.TAG).conditions(tags, null));
        assertEquals(Map.of("aws:TagKeys", List.of("team")),
                need(CLUSTER, Side.UNTAG).conditions(null, List.of("team")));
        assertEquals(Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team")),
                need(INSTANCE, Side.TAG).conditions(tags, null));
        TaggingApiActions.Table listsNone = parse("""
                {"namespaces": {"memorydb": {"reservednode": {"tag": "memorydb:TagResource"}}}}""");
        assertEquals(Map.of(), listsNone.needed("arn:aws:memorydb:us-east-1:000000000000:reservednode/r1", Side.TAG)
                .orElseThrow().conditions(tags, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}",
        "{\"namespaces\": {\"sqs\": {}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": \"TagQueue\"}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"]}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": \"sqs:TagQueue\", \"extra\": 1}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": \"sqs:TagQueue\","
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
        return TaggingApiActions.needed(arn, side).orElseThrow(() -> new AssertionError(arn + " " + side));
    }
}
