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

    /** What a by-method namespace's single entry carries: its method per path prefix, its tags resource, an also. */
    private static final String BY_METHOD = """
            {"namespaces": {"apigateway": {"*": {"tag": ["apigateway:PUT"], "untag": ["apigateway:DELETE"],
              "also": {"tag": ["apigateway:PATCH"], "untag": ["apigateway:PATCH"]}, "alsoOn": "arn",
              "on": "arn:${Partition}:apigateway:${Region}::/tags/${UrlEncodedResourceARN}",
              "byPath": {"/apis/": {"tag": ["apigateway:POST"]}, "/portals/": {"tag": ["apigateway:POST"]}},
              "requestKeys": {"apigateway:PUT": ["aws:RequestTag/${TagKey}", "aws:TagKeys"]}}}}}""";

    /** AWS's Smithy models give ECS's tagging operations: its {@code aws.api#tagEnabled} takes the default ones. */
    @Test
    void anEcsClusterNeedsEcsTagResourceOrUntagResource() {
        assertNeeds(CLUSTER, Side.TAG, List.of("ecs:TagResource"), List.of());
        assertNeeds(CLUSTER, Side.UNTAG, List.of("ecs:UntagResource"), List.of());
    }

    /** As the TagResources page's example says: "tag:TagResources, ec2:CreateTags". */
    @Test
    void anInstanceNeedsEc2CreateTagsOrDeleteTags() {
        assertNeeds(INSTANCE, Side.TAG, List.of("ec2:CreateTags"), List.of());
        assertNeeds(INSTANCE, Side.UNTAG, List.of("ec2:DeleteTags"), List.of());
    }

    /** Only a proxy is tagged with {@code elasticloadbalancing:TagResource}, so only it has an action. */
    @Test
    void eachLoadBalancingTypeIsReadOnItsOwn() {
        assertNeeds("arn:aws:elasticloadbalancing:us-east-1:000000000000:proxy/db:0123", Side.TAG,
                List.of("elasticloadbalancing:TagResource"), List.of());
        assertEquals(Optional.empty(), TaggingApiActions.needed(
                "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/web/50dc6c495c0c9188", Side.TAG));
    }

    /**
     * An entry takes any one of its candidates and also needs every action it lists for the side, as the TagResources
     * page's notes say of an action a tag needs beside the service's own ("you must also have the ... permission").
     */
    @Test
    void anEntryTakesAnyOneCandidateAndAlsoNeedsEveryActionListedForTheSide() throws IOException {
        TaggingApiActions.Table table = parse("""
                {"namespaces": {"memorydb": {"reservednode": {"tag": ["memorydb:TagResource", "memorydb:Tag"],
                  "untag": ["memorydb:UntagResource"], "also": {"tag": ["memorydb:ListTags", "memorydb:GetTags"]}}}}}""");
        String node = "arn:aws:memorydb:us-east-1:000000000000:reservednode/r1";
        Needed tag = table.needed(node, Side.TAG).orElseThrow();
        assertEquals(List.of("memorydb:TagResource", "memorydb:Tag"), tag.candidates());
        assertEquals(List.of("memorydb:ListTags", "memorydb:GetTags"), tag.also());
        assertEquals(node, tag.checkedOn());
        assertEquals(node, tag.alsoOn());
        Needed untag = table.needed(node, Side.UNTAG).orElseThrow();
        assertEquals(List.of("memorydb:UntagResource"), untag.candidates());
        assertEquals(List.of(), untag.also());
    }

    /**
     * The table gives nothing for a resource it has no action for, so the write needs its own {@code tag:} permission
     * alone: a type whose tagging actions no vendored source says tag or untag it ({@code undecided}: a queue, a
     * function, a hosted zone, a KMS key, a Cloud Map namespace, a Glue connection, an S3 bucket, a log group, a
     * Kinesis stream, an EFS file system and a Kinesis Video Streams stream), API Gateway's resources, whose models
     * name no tagging operation, a type of a namespace the table does not have, one the tagging API does not tag (an S3
     * object, a schedule), an ARN of the tagging API's own namespace, and what is no ARN.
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
                {"namespaces": {"memorydb": {"reservednode": {"tag": ["memorydb:TagResource"], "untag": []}}}}""");
        String node = "arn:aws:memorydb:us-east-1:000000000000:reservednode/r1";
        assertEquals(List.of("memorydb:TagResource"), table.needed(node, Side.TAG).orElseThrow().candidates());
        assertEquals(Optional.empty(), table.needed(node, Side.UNTAG));
    }

    /**
     * The events namespace carries KMS's alias format, but an alias ARN's service segment is KMS's, so an EventBridge
     * action is never checked for it.
     */
    @Test
    void aKmsAliasIsNotMatchedUnderEvents() throws IOException {
        TaggingApiActions.Table table = parse("""
                {"namespaces": {"events": {"alias": {"tag": ["events:TagResource"], "untag": []}}}}""");
        assertEquals(Optional.empty(), table.needed("arn:aws:kms:us-east-1:000000000000:alias/app", Side.TAG));
    }

    /**
     * An entry for a namespace authorized by method gives the candidates of the path prefix an ARN starts with, checked
     * on the tags resource (the ARN URL-encoded into the format), and an also checked on the resource itself.
     */
    @Test
    void anEntryByMethodTakesTheMethodOfThePathPrefixAndChecksItsAlsoOnTheResource() throws IOException {
        TaggingApiActions.Table table = parse(BY_METHOD);
        String restApi = "arn:aws:apigateway:us-east-1::/restapis/a1b2c3";
        String httpApi = "arn:aws:apigateway:us-east-1::/apis/d4e5f6";
        Needed rest = table.needed(restApi, Side.TAG).orElseThrow();
        assertEquals(List.of("apigateway:PUT"), rest.candidates());
        assertEquals("arn:aws:apigateway:us-east-1::/tags/arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Frestapis%2Fa1b2c3",
                rest.checkedOn());
        assertEquals(List.of("apigateway:POST"), table.needed(httpApi, Side.TAG).orElseThrow().candidates());
        assertEquals(List.of("apigateway:POST"),
                table.needed("arn:aws:apigateway:us-east-1::/portals/p1a2b3", Side.TAG).orElseThrow().candidates());
        assertEquals(List.of("apigateway:DELETE"), table.needed(httpApi, Side.UNTAG).orElseThrow().candidates());
        for (String api : List.of(restApi, httpApi)) {
            for (Side side : Side.values()) {
                Needed needed = table.needed(api, side).orElseThrow();
                assertEquals(List.of("apigateway:PATCH"), needed.also(), api + " " + side);
                assertEquals(api, needed.alsoOn(), api + " " + side);
            }
        }
    }

    /**
     * The tagging actions of a namespace whose own name no resource type, as Cloud Map's do, are checked on {@code *}
     * for any of its ARNs.
     */
    @Test
    void aNamespaceWhoseTaggingNamesNoTypeIsCheckedOnAnyResource() throws IOException {
        Needed needed = parse("""
                {"namespaces": {"servicediscovery": {"*": {"tag": ["servicediscovery:TagResource"], "untag": [],
                  "on": "*"}}}}""").needed("arn:aws:servicediscovery:us-east-1:000000000000:namespace/ns-1", Side.TAG)
                .orElseThrow();
        assertEquals(List.of("servicediscovery:TagResource"), needed.candidates());
        assertEquals("*", needed.checkedOn());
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
                need(CLUSTER, Side.TAG).conditions("ecs:TagResource", tags, null));
        assertEquals(Map.of("aws:TagKeys", List.of("team")),
                need(CLUSTER, Side.UNTAG).conditions("ecs:UntagResource", null, List.of("team")));
        assertEquals(Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team")),
                need(INSTANCE, Side.TAG).conditions("ec2:CreateTags", tags, null));
        TaggingApiActions.Table listsNone = parse("""
                {"namespaces": {"memorydb": {"reservednode": {"tag": ["memorydb:TagResource"], "untag": [],
                  "requestKeys": {"memorydb:TagResource": []}}}}}""");
        assertEquals(Map.of(), listsNone.needed("arn:aws:memorydb:us-east-1:000000000000:reservednode/r1", Side.TAG)
                .orElseThrow().conditions("memorydb:TagResource", tags, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}",
        "{\"namespaces\": {\"sqs\": {}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [], \"untag\": []}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"TagQueue\"], \"untag\": []}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [], \"extra\": 1}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [],"
                + " \"requestKeys\": {\"sqs:TagQueue\": [\"sqs:QueueName\"]}}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [], \"on\": \"queue\"}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [],"
                + " \"also\": {\"both\": [\"sqs:GetQueueUrl\"]}}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [], \"alsoOn\": \"arn\"}}}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [],"
                + " \"also\": {\"tag\": [\"sqs:GetQueueUrl\"]}, \"alsoOn\": \"tags\"}}}}",
    })
    void aMalformedTableFailsToLoad(String document) {
        assertThrows(IllegalStateException.class, () -> parse(document));
    }

    private static TaggingApiActions.Table parse(String document) throws IOException {
        return TaggingApiActions.parse(new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertNeeds(String arn, Side side, List<String> candidates, List<String> also) {
        Needed needed = need(arn, side);
        assertEquals(candidates, needed.candidates(), arn + " " + side);
        assertEquals(also, needed.also(), arn + " " + side);
    }

    private static Needed need(String arn, Side side) {
        return TaggingApiActions.needed(arn, side).orElseThrow(() -> new AssertionError(arn + " " + side));
    }
}
