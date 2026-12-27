package io.floci.aws.core.common;

import io.floci.aws.core.common.TagOnCreate.TagSet;
import io.floci.aws.core.common.TagOnCreate.Tagging;
import io.floci.aws.testing.MockQueryRequests;
import io.floci.aws.testutil.UrlEncodedTagSets;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** How {@link TagOnCreate} reads the tags a request carries and the condition keys it checks them with. */
class TagOnCreateTest {

    @Test
    void cloudFrontDirectTagPayloadSuppliesRequestTagsAndKeys() {
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        String xml = "<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag></Items></Tags>";
        when(ctx.getEntityStream()).thenReturn(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        Tagging tagging = TagOnCreate.of("cloudfront:TagResource", ctx, true).orElseThrow();
        assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("blue"), "aws:TagKeys", List.of("team"))),
                TagOnCreate.requestTagContexts(tagging));
    }

    @Test
    void cloudFrontDirectUntagPayloadReadsTheKeysTheControllerRemoves() {
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        String xml = "<TagKeys xmlns:c='urn:test'><Items><c:Key>team</c:Key></Items>"
                + "<Key>outside&amp;wrapper</Key></TagKeys>";
        when(ctx.getEntityStream()).thenReturn(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        Tagging tagging = TagOnCreate.of("cloudfront:UntagResource", ctx, true).orElseThrow();
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("team"))),
                TagOnCreate.requestTagContexts(tagging));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "ISO-8859-1"})
    void cloudFrontReadsTagsAsUtf8LikeTheStringEntityReader(String charset) {
        String xml = "<CreateKeyValueStoreRequest><Tags><Items><Tag><Key>team</Key>"
                + "<Value>caf\u00e9</Value></Tag></Items></Tags></CreateKeyValueStoreRequest>";
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getMediaType()).thenReturn(MediaType.valueOf("application/xml;charset=" + charset));
        when(ctx.getEntityStream()).thenReturn(new ByteArrayInputStream(xml.getBytes(Charset.forName(charset))));
        Tagging tagging = TagOnCreate.of("cloudfront:CreateKeyValueStore", ctx, true).orElseThrow();
        String expected = "UTF-8".equals(charset) ? "caf\u00e9" : "caf\ufffd";
        assertEquals(List.of(set(Map.of("team", expected))), tagging.sets());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<Key/>"})
    void cloudFrontRejectsTagsWithoutANonemptyKey(String key) {
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        String xml = "<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag><Tag>"
                + key + "<Value>invalid</Value></Tag></Items></Tags>";
        when(ctx.getEntityStream()).thenReturn(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        AwsException error = assertThrows(AwsException.class, () -> TagOnCreate.of("cloudfront:TagResource", ctx, true));
        assertEquals("InvalidTagging", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void cloudFrontChecksTheFinalTagMapTheXmlControllerAttaches() {
        String xml = "<CreateKeyValueStoreRequest xmlns:c='urn:test'><Tags><Items>"
                + "<c:Tag><c:Key>team</c:Key><c:Value>old</c:Value></c:Tag></Items></Tags>"
                + "<Tag><Key>team</Key><Value>blue&amp;green</Value></Tag><Tag><Key>empty</Key></Tag>"
                + "</CreateKeyValueStoreRequest>";
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getEntityStream()).thenReturn(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        Tagging tagging = TagOnCreate.of("cloudfront:CreateKeyValueStore", ctx, true).orElseThrow();
        assertEquals(List.of("cloudfront:TagResource"), tagging.actions());
        assertTrue(tagging.requestTags());
        assertEquals(List.of(set(Map.of("team", "blue&green", "empty", ""))), tagging.sets());
        assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("blue&green"),
                "aws:RequestTag/empty", List.of(""), "aws:TagKeys", List.of("team", "empty"))),
                TagOnCreate.requestTagContexts(tagging));

    }

    @Test
    void requestProtocolSelectsTheReaderEvenForAnXmlServiceOperation() {
        Tagging tagging = TagOnCreate.of("cloudfront:TagResource",
                json("{\"Items\":[{\"Key\":\"team\",\"Value\":\"blue\"}]}"), false).orElseThrow();
        assertEquals(List.of(set(Map.of("team", "blue"))), tagging.sets());
    }

    @Test
    void controlTowerUsesModeledTagMapsAndChecksTheCreateActionWithTheirTags() {
        for (String operation : List.of("CreateLandingZone", "EnableControl", "EnableBaseline")) {
            Tagging tagging = TagOnCreate.of("controltower:" + operation, json(
                    "{\"tags\":{\"team\":\"blue\"}}")).orElseThrow();
            assertEquals(List.of("controltower:TagResource"), tagging.actions());
            assertEquals(List.of(set(Map.of("team", "blue"))), tagging.sets());
            assertTrue(tagging.requestTags());
            assertFalse(tagging.createAction());
            assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("blue"), "aws:TagKeys", List.of("team"))),
                    TagOnCreate.requestTagContexts(tagging));
            assertFalse(TagOnCreate.of("controltower:" + operation, json("{\"tags\":{}}")).isPresent());
        }
    }

    @Test
    void aFormsTagsAreReadFromOneToTheFirstNumberWithNoKey() {
        assertEquals(List.of(set(Map.of("a", "1", "b", "2"))), sets("sns:CreateTopic", form("Name=t"
                + "&Tags.member.2.Key=b&Tags.member.2.Value=2&Tags.member.1.Key=a&Tags.member.1.Value=1"
                + "&Tags.member.4.Key=d&Tags.member.4.Value=4")));
        assertEquals(List.of("a", "b"), sets("sns:CreateTopic", form("Name=t&Tags.member.1.Key=a&Tags.member.2.Key=b"))
                .getFirst().tags().keySet().stream().toList());
        // An SDK numbers from 1 with no gap, so a tag past one is not read as one the queue gets, though the
        // tagging action is still checked for it, as a handler reading every number applies it.
        assertEquals(List.of(), sets("sqs:CreateQueue", form("Action=CreateQueue&QueueName=q&Tag.2.Key=team&Tag.2.Value=blue")));
        assertEquals(List.of(set(Map.of("team", "blue"))), TagOnCreate.of("sqs:CreateQueue",
                form("Action=CreateQueue&QueueName=q&Tag.2.Key=team&Tag.2.Value=blue")).orElseThrow().otherSpellings());
        assertEquals(List.of(set(Map.of("team", ""))), TagOnCreate.of("sns:CreateTopic",
                form("Name=t&Tags.member.99999999999999999999.Key=team")).orElseThrow().checked());
    }

    /**
     * A tag past a gap, which a handler reading every number applies, is checked with every tag under its spelling,
     * apart from the tags an SDK's numbering gives.
     */
    @Test
    void aFormsTagsPastAGapAreCheckedWithTheirSpellingsOthers() {
        Tagging tagging = TagOnCreate.of("cloudwatch:PutMetricAlarm", form("Action=PutMetricAlarm&AlarmName=a"
                + "&Tags.member.4.Key=d&Tags.member.4.Value=4&Tags.member.1.Key=a&Tags.member.1.Value=1"))
                .orElseThrow();
        assertEquals(List.of(set(Map.of("a", "1"))), tagging.sets());
        assertEquals(List.of(set(Map.of("a", "1", "d", "4"))), tagging.otherSpellings());
    }

    /**
     * A handler reads the SDK's own spelling, so a tag under another is not one the resource gets; the tagging
     * action is still checked for it, as another handler might apply it.
     */
    @Test
    void aTagUnderASpellingTheHandlerDoesNotReadIsCheckedOnlyOnTheTaggingAction() {
        Tagging bare = TagOnCreate.of("sns:CreateTopic", form("Name=t&Tags.1.Key=team&Tags.1.Value=b")).orElseThrow();
        assertEquals(List.of(), bare.sets());
        assertEquals(List.of(set(Map.of("team", "b"))), bare.otherSpellings());
        // The own action is checked with no tags, as the handler applies none, and with the other spelling's.
        assertEquals(List.of(Map.of(), Map.of("aws:RequestTag/team", List.of("b"), "aws:TagKeys", List.of("team"))),
                TagOnCreate.requestTagContexts(bare));
        assertEquals(List.of(set(Map.of("team", "b"))), TagOnCreate.of("sns:CreateTopic",
                form("Name=t&TAGS.Tag.1.key=team&Tags.Tag.1.VALUE=b")).orElseThrow().otherSpellings());
        assertEquals(List.of(new TagSet("instance", Map.of("team", ""))), TagOnCreate.of("ec2:RunInstances",
                form("Action=RunInstances&TagSpecification.item.1.ResourceType=instance"
                        + "&TagSpecification.item.1.Tag.1.Key=team")).orElseThrow().otherSpellings());
    }

    /** CodeDeploy reads its modeled {@code Key}/{@code Value} tags; other spellings stay on the tagging check. */
    @Test
    void aBodysTagsAreReadInTheModeledCaseAndCheckedOnTheTaggingActionInAnyOther() {
        for (String operation : List.of("CreateApplication", "CreateDeploymentGroup")) {
            Tagging tagging = TagOnCreate.of("codedeploy:" + operation, json(
                    "{\"applicationName\":\"demo\",\"tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]}")).orElseThrow();
            assertEquals(List.of(set(Map.of("team", "red"))), tagging.sets(), operation);
            assertEquals(List.of(), tagging.otherSpellings(), operation);
        }
        Tagging lower = TagOnCreate.of("codedeploy:CreateApplication", json(
                "{\"applicationName\":\"demo\",\"tags\":[{\"key\":\"team\",\"value\":\"red\"}]}")).orElseThrow();
        assertEquals(List.of(), lower.sets());
        assertEquals(List.of(set(Map.of("team", "red"))), lower.otherSpellings());
        Tagging upper = TagOnCreate.of("codedeploy:CreateApplication", json(
                "{\"applicationName\":\"demo\",\"tags\":[{\"KEY\":\"team\",\"VALUE\":\"red\"}]}")).orElseThrow();
        assertEquals(List.of(), upper.sets());
        assertEquals(List.of(set(Map.of("team", "red"))), upper.otherSpellings());
        assertEquals(List.of(), sets("dynamodb:CreateTable", json(
                "{\"TableName\":\"t\",\"Tags\":[{\"key\":\"team\",\"value\":\"red\"}]}")));
    }

    /** A non-list CodeDeploy tags member is not applied, though its contents remain visible to the safety check. */
    @Test
    void anObjectsValuesAreOnlyOtherSpellingsForCodeDeploy() {
        Tagging object = TagOnCreate.of("codedeploy:CreateApplication", json("{\"applicationName\":\"demo\","
                + "\"tags\":{\"0\":{\"key\":\"team\",\"value\":\"red\"}}}")).orElseThrow();
        assertEquals(List.of(), object.sets());
        assertTrue(object.otherSpellings().contains(set(Map.of("team", "red"))));
        // Elsewhere it is checked on the tagging action and with the own action, beside no tags.
        Tagging elsewhere = TagOnCreate.of("dynamodb:CreateTable", json("{\"TableName\":\"t\","
                + "\"Tags\":{\"0\":{\"Key\":\"team\",\"Value\":\"red\"}}}")).orElseThrow();
        assertEquals(List.of(), elsewhere.sets());
        assertEquals("red", elsewhere.otherSpellings().getFirst().tags().get("team"));
        assertEquals(List.of(), TagOnCreate.requestTagContexts(elsewhere).getFirst().keySet().stream().toList());
        // A map's string values are its own, not elements.
        assertEquals(List.of(), TagOnCreate.of("sqs:CreateQueue", json("{\"QueueName\":\"q\",\"tags\":{\"team\":\"blue\"}}"))
                .orElseThrow().otherSpellings());
    }

    /**
     * An object read as a list of tags and as a map gives two sets, so a member named as its structure's key does not
     * replace the tag a handler iterating the object applies.
     */
    @Test
    void anObjectReadAsTagsAndAsAMapGivesASetForEach() {
        Tagging collision = TagOnCreate.of("kms:CreateKey", json(
                "{\"Tags\":{\"team\":{\"TagKey\":\"team\",\"TagValue\":\"red\"}}}")).orElseThrow();
        assertEquals(List.of(), collision.sets());
        assertEquals(List.of(set(Map.of("team", "red")), set(Map.of("team", ""))), collision.otherSpellings());
        assertEquals(List.of(List.of(), List.of("red"), List.of("")), TagOnCreate.requestTagContexts(collision).stream()
                .map(context -> context.getOrDefault("aws:RequestTag/team", List.of())).toList());
        // A map holding only strings is read as a map alone.
        assertEquals(List.of(set(Map.of("team", "red"))), TagOnCreate.of("kms:CreateKey", json(
                "{\"Tags\":{\"team\":\"red\"}}")).orElseThrow().otherSpellings());
    }

    /** Some handlers read non-string tag fields as text, and the check follows their current behavior. */
    @Test
    void aTagKeyThatIsNoStringIsReadAsText() {
        assertEquals(List.of(set(Map.of("true", "1"))), sets("dynamodb:CreateTable", json(
                "{\"TableName\":\"t\",\"Tags\":[{\"Key\":true,\"Value\":1}]}")));
        // Under any other spelling, every element of a tag list is checked on the tagging action.
        assertEquals(List.of(set(Map.of("", ""))), TagOnCreate.of("dynamodb:CreateTable", json(
                "{\"TableName\":\"t\",\"Tags\":[{\"Key\":{}}]}")).orElseThrow().checked());
    }

    /** A key given twice keeps its last value, as the services keep it, and the value it replaced is checked too. */
    @Test
    void aTagWithNoValueIsReadWithAnEmptyOneAndAKeyGivenTwiceKeepsItsLastValue() {
        assertEquals(List.of(set(Map.of("team", ""))), sets("sns:CreateTopic", form("Name=t&Tags.member.1.Key=team")));
        assertEquals(List.of(set(Map.of("team", "red", "env", "")), set(Map.of("team", "blue"))),
                sets("dynamodb:CreateTable", json(
                        "{\"TableName\":\"t\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"blue\"},{\"Key\":\"env\"},"
                                + "{\"Key\":\"team\",\"Value\":\"red\"}]}")));
        // A value with no key tags nothing.
        assertEquals(Optional.empty(), TagOnCreate.of("sns:CreateTopic", form("Name=t&Tags.member.1.Value=v")));
    }

    @Test
    void sqsTagsAreReadAsTheJsonProtocolsMapAndTheQueryProtocolsTagParameters() {
        Tagging json = TagOnCreate.of("sqs:CreateQueue", json("{\"QueueName\":\"q\",\"tags\":{\"team\":\"blue\"}}"))
                .orElseThrow();
        assertEquals(new Tagging(List.of("sqs:TagQueue"), List.of(set(Map.of("team", "blue"))), List.of(), false, true,
                List.of(), false, false, List.of(), List.of()), json);
        assertEquals(json, TagOnCreate.of("sqs:CreateQueue",
                form("Action=CreateQueue&QueueName=q&Tag.1.Key=team&Tag.1.Value=blue")).orElseThrow());
    }

    /**
     * Each resource type an EC2 request names gets its own specifications' tags, so one type's tags cannot stand in
     * for another's. Specifications under the member's name in the model, {@code TagSpecifications}, rather than its
     * Query name, are checked apart.
     */
    @Test
    void anEc2RequestsTagsAreReadByTheResourceTypeEachSpecificationNames() {
        Tagging tagging = TagOnCreate.of("ec2:RunInstances", form("Action=RunInstances&ImageId=ami-1"
                + "&TagSpecification.1.ResourceType=instance&TagSpecification.1.Tag.1.Key=team"
                + "&TagSpecification.1.Tag.1.Value=red&TagSpecification.2.ResourceType=volume"
                + "&TagSpecification.2.Tag.1.Key=team&TagSpecification.2.Tag.1.Value=blue"
                + "&TagSpecifications.1.ResourceType=instance&TagSpecifications.1.Tag.1.Key=env"
                + "&TagSpecifications.1.Tag.1.Value=dev")).orElseThrow();
        assertEquals(new Tagging(List.of("ec2:CreateTags"),
                List.of(new TagSet("instance", Map.of("team", "red")), new TagSet("volume", Map.of("team", "blue"))),
                List.of(new TagSet("instance", Map.of("env", "dev")),
                        new TagSet("instance", Map.of("team", "red", "env", "dev"))),
                true, true, List.of(), false, false, List.of(), List.of()),
                tagging);
        Map<String, List<String>> context = TagOnCreate.conditionContext(tagging, "ec2:CreateTags",
                tagging.sets().getFirst(), "ec2:RunInstances");
        assertEquals(List.of("RunInstances"), context.get("ec2:CreateAction"));
        assertEquals(List.of("red"), context.get("aws:RequestTag/team"));
        assertEquals(List.of("team"), context.get("aws:TagKeys"));
    }

    /** A request's tag specifications are read to the first that names no resource type. */
    @Test
    void anEc2RequestsSpecificationsAreReadToTheFirstWithNoResourceType() {
        assertEquals(List.of(new TagSet("instance", Map.of("a", "1"))), sets("ec2:RunInstances", form(
                "Action=RunInstances&TagSpecification.1.ResourceType=instance&TagSpecification.1.Tag.1.Key=a"
                        + "&TagSpecification.1.Tag.1.Value=1&TagSpecification.2.Tag.1.Key=b"
                        + "&TagSpecification.3.ResourceType=volume&TagSpecification.3.Tag.1.Key=c")));
    }

    /** A tag specification's tags are checked on the resource it names, its name not known yet. */
    @Test
    void aSpecificationsTagsGoToTheResourceOfItsTypeAndOtherTagsToTheOperationsResources() {
        List<String> checked = List.of("arn:aws:sns:us-east-1:000000000000:t");
        Tagging tagging = new Tagging(List.of("ec2:CreateTags"), List.of(), List.of(), true, true, List.of(), false,
                false, List.of(), List.of());
        assertEquals(List.of("arn:aws:ec2:us-east-1:000000000000:instance/*"), TagOnCreate.resources(tagging,
                "ec2:RunInstances", new TagSet("instance", Map.of()), "aws", "us-east-1", "000000000000", checked));
        assertEquals(List.of("arn:aws-cn:ec2:cn-north-1::image/*"), TagOnCreate.resources(tagging,
                "ec2:CreateImage", new TagSet("image", Map.of()), "aws-cn", "cn-north-1", "000000000000", checked));
        assertEquals(checked, TagOnCreate.resources(tagging, "ec2:RunInstances",
                new TagSet("no-such-type", Map.of()), "aws", "us-east-1", "000000000000", checked));
        assertEquals(checked, TagOnCreate.resources(tagging, "sns:CreateTopic", new TagSet(null, Map.of()),
                "aws", "us-east-1", "000000000000", checked));
    }

    /**
     * A create whose tagging actions AWS grants on any resource has its tags checked on {@code *}, not on what it is
     * created in: the Aurora User Guide grants a data group's two "on *".
     */
    @Test
    void tagsWhoseTaggingActionsAwsGrantsOnAnyResourceAreCheckedOnAny() {
        Tagging tagging = TagOnCreate.of("rds:CreateDataGroup", form("Action=CreateDataGroup&DBClusterIdentifier=c"
                + "&DataGroupName=g&Tags.Tag.1.Key=team&Tags.Tag.1.Value=blue")).orElseThrow();
        assertTrue(tagging.anyResource());
        assertEquals(List.of("*"), TagOnCreate.resources(tagging, "rds:CreateDataGroup", tagging.sets().getFirst(),
                "aws", "us-east-1", "000000000000", List.of("arn:aws:rds:us-east-1:000000000000:cluster:c")));
    }

    /**
     * RDS, DocumentDB and Neptune read three spellings, the first two in either order, so a key given under both
     * with two values may end up with either, and each is checked.
     */
    @Test
    void rdsTagsUnderEachSpellingAreCheckedAsSetsOfTheirOwn() {
        Tagging tagging = TagOnCreate.of("rds:CreateDBParameterGroup", form("Tags.member.1.Key=a&Tags.member.1.Value=1"
                + "&Tags.Tag.1.Key=b&Tags.Tag.1.Value=2&Tag.1.Key=c&Tag.1.Value=3")).orElseThrow();
        assertEquals(List.of(set(Map.of("b", "2"))), tagging.sets());
        assertEquals(List.of(set(Map.of("a", "1")), set(Map.of("c", "3")), set(Map.of("a", "1", "b", "2", "c", "3"))),
                tagging.otherSpellings());
        assertEquals(List.of(set(Map.of("team", "blue")), set(Map.of("team", "red"))), TagOnCreate.of(
                "rds:CreateDBParameterGroup", form("Tags.member.1.Key=team&Tags.member.1.Value=red"
                        + "&Tags.Tag.1.Key=team&Tags.Tag.1.Value=blue")).orElseThrow().checked());
    }

    /**
     * An SDK numbers ElastiCache's and Redshift's tags under the name their shape gives each tag, from 1; a tag under
     * another spelling or past a gap is checked apart, and with every tag together.
     */
    @Test
    void elastiCacheAndRedshiftTagsUnderAnotherSpellingOrPastAGapAreCheckedApart() {
        for (String operation : List.of("elasticache:CreateServerlessCache", "elasticache:CreateCacheCluster")) {
            Tagging tagging = TagOnCreate.of(operation, form("Tags.Tag.1.Key=a&Tags.Tag.1.Value=1"
                    + "&Tags.member.2.Key=b&Tags.member.2.Value=2")).orElseThrow();
            assertEquals(List.of(set(Map.of("a", "1"))), tagging.sets());
            assertEquals(List.of(set(Map.of("b", "2")), set(Map.of("a", "1", "b", "2"))), tagging.otherSpellings());
        }
        Tagging integration = TagOnCreate.of("redshift:CreateIntegration", form("TagList.Tag.3.Key=a"
                + "&TagList.Tag.3.Value=1&TagList.Tag.7.Key=b&TagList.Tag.7.Value=2")).orElseThrow();
        assertEquals(List.of(), integration.sets());
        assertEquals(List.of(set(Map.of("a", "1", "b", "2"))), integration.otherSpellings());
    }

    /**
     * A handler falling back from one spelling to another at each number applies a mix of the two, and one reading a
     * spelling to its first gap only the tags before it: both are checked, and a spelling's tags the SDK's give too, as
     * a condition on a tag's absence may hold for them alone.
     */
    @Test
    void aMixOfTwoSpellingsAndASpellingToItsFirstGapAreChecked() {
        List<TagSet> mixed = TagOnCreate.of("elasticache:CreateServerlessCache", form("Tags.Tag.1.Key=a"
                + "&Tags.Tag.1.Value=1&Tags.member.1.Key=c&Tags.member.1.Value=3&Tags.member.2.Key=b"
                + "&Tags.member.2.Value=2")).orElseThrow().checked();
        assertTrue(mixed.contains(set(Map.of("a", "1", "b", "2"))), mixed.toString());
        assertTrue(mixed.contains(set(Map.of("c", "3", "b", "2"))), mixed.toString());
        List<TagSet> gapped = TagOnCreate.of("elasticache:CreateServerlessCache", form("Tags.member.1.Key=c"
                + "&Tags.member.1.Value=3&Tags.member.3.Key=x&Tags.member.3.Value=9")).orElseThrow().checked();
        assertTrue(gapped.contains(set(Map.of("c", "3"))), gapped.toString());
        assertTrue(gapped.contains(set(Map.of("c", "3", "x", "9"))), gapped.toString());
        Tagging repeated = TagOnCreate.of("elasticache:CreateServerlessCache", form("Tags.Tag.1.Key=a"
                + "&Tags.Tag.1.Value=1&Tags.Tag.2.Key=b&Tags.Tag.2.Value=2&Tags.member.1.Key=a&Tags.member.1.Value=1"))
                .orElseThrow();
        assertEquals(List.of(set(Map.of("a", "1", "b", "2"))), repeated.sets());
        assertTrue(repeated.otherSpellings().contains(set(Map.of("a", "1"))), repeated.otherSpellings().toString());
    }

    /**
     * Spellings under words no model gives are read alone and together, not in pairs: a request sending a thousand of
     * them is checked with about as many sets, not with a set for each two.
     */
    @Test
    void spellingsUnderWordsNoModelGivesAreNotReadInPairs() {
        StringBuilder form = new StringBuilder("Action=CreateServerlessCache");
        for (int i = 0; i < 1000; i++) {
            String word = Integer.toString(i, 26).chars().mapToObj(c -> String.valueOf((char) ('a'
                    + Character.digit(c, 26)))).reduce("w", String::concat);
            form.append("&Tags.").append(word).append(".1.Key=k").append(i).append("&Tags.").append(word)
                    .append(".1.Value=v");
        }
        List<TagSet> checked = TagOnCreate.of("elasticache:CreateServerlessCache", form(form.toString()))
                .orElseThrow().checked();
        assertTrue(checked.size() <= 1003, String.valueOf(checked.size()));
        assertTrue(checked.contains(set(Map.of("k7", "v"))));
    }

    /**
     * A body's tags are read under the member's modeled name; under the name in another case they are checked apart,
     * and the own action with no tags as well, as the request carries none under the modeled name.
     */
    @Test
    void aBodysTagsUnderTheMembersNameInAnotherCaseAreCheckedApart() {
        Tagging tagged = TagOnCreate.of("cloudwatch:TagResource", json(
                "{\"ResourceARN\":\"arn\",\"tags\":[{\"Key\":\"team\",\"Value\":\"blue\"}]}")).orElseThrow();
        assertEquals(List.of(), tagged.sets());
        assertEquals(List.of(set(Map.of("team", "blue"))), tagged.otherSpellings());
        assertEquals(List.of(Map.of(), Map.of("aws:RequestTag/team", List.of("blue"), "aws:TagKeys", List.of("team"))),
                TagOnCreate.requestTagContexts(tagged));
        Tagging both = TagOnCreate.of("cloudwatch:PutCompositeAlarm", json(
                "{\"AlarmName\":\"a\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}],"
                        + "\"tags\":[{\"Key\":\"team\",\"Value\":\"blue\"}]}")).orElseThrow();
        assertEquals(List.of(set(Map.of("team", "red"))), both.sets());
        assertEquals(List.of(set(Map.of("team", "blue"))), both.otherSpellings());
        Tagging lower = TagOnCreate.of("dynamodb:CreateTable", json(
                "{\"TableName\":\"t\",\"tags\":[{\"Key\":\"team\",\"Value\":\"blue\"}]}")).orElseThrow();
        assertEquals(List.of(), lower.sets());
        assertEquals(List.of(set(Map.of("team", "blue"))), lower.otherSpellings());
    }

    /**
     * A key given two values is checked with each: Auto Scaling's CreateOrUpdateTags gives each group it names tags
     * of its own, so a deny on either value holds, whichever its handler keeps.
     */
    @Test
    void aKeyGivenTwoValuesIsCheckedWithEach() {
        String groups = "Action=CreateOrUpdateTags"
                + "&Tags.member.1.ResourceId=a&Tags.member.1.ResourceType=auto-scaling-group"
                + "&Tags.member.1.Key=env&Tags.member.1.Value=dev&Tags.member.1.PropagateAtLaunch=true"
                + "&Tags.member.2.ResourceId=b&Tags.member.2.ResourceType=auto-scaling-group"
                + "&Tags.member.2.Key=env&Tags.member.2.Value=prod&Tags.member.2.PropagateAtLaunch=true";
        Tagging tagging = TagOnCreate.of("autoscaling:CreateOrUpdateTags", form(groups)).orElseThrow();
        assertEquals(List.of(set(Map.of("env", "prod")), set(Map.of("env", "dev"))), tagging.sets());
        assertEquals(List.of(Map.of("aws:RequestTag/env", List.of("prod"), "aws:TagKeys", List.of("env")),
                Map.of("aws:RequestTag/env", List.of("dev"), "aws:TagKeys", List.of("env"))),
                TagOnCreate.requestTagContexts(tagging));
        // A value given again adds nothing; a map's key is given once.
        assertEquals(List.of(set(Map.of("env", "prod", "team", "a"))), sets("sqs:CreateQueue", json(
                "{\"QueueName\":\"q\",\"tags\":{\"env\":\"prod\",\"team\":\"a\"}}")));
        assertEquals(List.of(set(Map.of("env", "prod"))), sets("autoscaling:CreateOrUpdateTags", form(
                groups.replace("Value=dev", "Value=prod"))));
    }

    /** An Auto Scaling tag under the bare list's name, past a gap, is checked apart from the ones an SDK sends too. */
    @Test
    void autoScalingTagsUnderTheBareListPastAGapAreCheckedApart() {
        Tagging tagging = TagOnCreate.of("autoscaling:CreateOrUpdateTags", form("Action=CreateOrUpdateTags"
                + "&Tags.member.1.ResourceId=g&Tags.member.1.Key=a&Tags.member.1.Value=1"
                + "&Tags.3.ResourceId=g&Tags.3.Key=b&Tags.3.Value=2")).orElseThrow();
        assertEquals(List.of(set(Map.of("a", "1"))), tagging.sets());
        assertEquals(List.of(set(Map.of("b", "2")), set(Map.of("a", "1", "b", "2"))), tagging.otherSpellings());
    }

    /** Glue's TagResource adds the map its API reference calls "Tags to add to this resource". */
    @Test
    void glueTagsToAddAreTheTagsItsTagResourceAdds() {
        assertEquals(List.of(set(Map.of("team", "blue"))), sets("glue:TagResource", json(
                "{\"ResourceArn\":\"arn\",\"TagsToAdd\":{\"team\":\"blue\"}}")));
    }

    @Test
    void aCborBodysTagsAreRead() throws Exception {
        byte[] body = JacksonConfig.cborMapper().writeValueAsBytes(Map.of("AlarmName", "a",
                "Tags", List.of(Map.of("Key", "team", "Value", "blue"))));
        Tagging tagging = TagOnCreate.of("cloudwatch:PutMetricAlarm", request("application/cbor", body)).orElseThrow();
        assertEquals(new Tagging(List.of("cloudwatch:TagResource"), List.of(set(Map.of("team", "blue"))), List.of(),
                false, true, List.of(), false, false, List.of(), List.of()), tagging);
        assertFalse(TagOnCreate.conditionContext(tagging, "cloudwatch:TagResource", tagging.sets().getFirst(),
                "cloudwatch:PutMetricAlarm").keySet().stream().anyMatch(key -> key.endsWith(":CreateAction")));
    }

    @Test
    void theOperationsOwnActionTakesEachSetOfTagsOnlyWhereTheServiceReferenceSaysItDoes() {
        Tagging queue = TagOnCreate.of("sqs:CreateQueue", json("{\"QueueName\":\"q\",\"tags\":{\"team\":\"blue\"}}"))
                .orElseThrow();
        assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("blue"), "aws:TagKeys", List.of("team"))),
                TagOnCreate.requestTagContexts(queue));
        Tagging quote = TagOnCreate.of("ec2:CreateCapacityReservationDateChangeQuote",
                form("Action=CreateCapacityReservationDateChangeQuote"
                        + "&TagSpecification.1.ResourceType=capacity-reservation-modification-quote"
                        + "&TagSpecification.1.Tag.1.Key=team&TagSpecification.1.Tag.1.Value=blue")).orElseThrow();
        assertTrue(quote.requestTags());
        assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("blue"), "aws:TagKeys", List.of("team"))),
                TagOnCreate.requestTagContexts(quote));
        assertEquals(List.of("ec2:CreateTags"), quote.actions());
        // RDS lists aws:RequestTag for neither ModifyDBInstance nor its resources, only for the tagging action.
        assertFalse(TagOnCreate.of("rds:ModifyDBInstance", form("Action=ModifyDBInstance&DBInstanceIdentifier=d"
                + "&TagSpecifications.item.1.ResourceType=auto-backup&TagSpecifications.item.1.Tags.Tag.1.Key=team"
                + "&TagSpecifications.item.1.Tags.Tag.1.Value=blue")).orElseThrow().requestTags());
    }

    /**
     * A table bucket's create gives its tags as {@code s3tables:TableBucketTag} too, to its own action and to the
     * tagging action, as the S3 User Guide says the key acts on the tags in the request then; a table's create does
     * not, the key being its table bucket's tags.
     */
    @Test
    void aTableBucketsCreateGivesItsTagsAsTheTableBucketTagKeyToo() {
        Tagging bucket = TagOnCreate.of("s3tables:CreateTableBucket",
                json("{\"name\":\"b\",\"tags\":{\"team\":\"blue\"}}")).orElseThrow();
        assertEquals(List.of("s3tables:TableBucketTag/"), bucket.requestTagKeys());
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("blue"),
                "s3tables:TableBucketTag/team", List.of("blue"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(tagged), TagOnCreate.requestTagContexts(bucket));
        assertEquals(tagged, TagOnCreate.conditionContext(bucket, "s3tables:TagResource", bucket.sets().getFirst(),
                "s3tables:CreateTableBucket"));
        Tagging table = TagOnCreate.of("s3tables:CreateTable",
                json("{\"name\":\"t\",\"tags\":{\"team\":\"blue\"}}")).orElseThrow();
        assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("blue"), "aws:TagKeys", List.of("team"))),
                TagOnCreate.requestTagContexts(table));
    }

    /**
     * RDS names a key of its own for a request's tags, {@code rds:req-tag/<key>}, which the Service Reference lists on
     * AddTagsToResource and on a DB instance's create, not on CreateDBProxy.
     */
    @Test
    void anRdsRequestsTagsAreGivenAsItsOwnKeyOnTheActionsTakingIt() {
        String tags = "&Tags.Tag.1.Key=stage&Tags.Tag.1.Value=qa";
        Map<String, List<String>> plain = Map.of("aws:RequestTag/stage", List.of("qa"),
                "aws:TagKeys", List.of("stage"));
        Map<String, List<String>> keyed = Map.of("aws:RequestTag/stage", List.of("qa"),
                "rds:req-tag/stage", List.of("qa"), "aws:TagKeys", List.of("stage"));
        for (String operation : List.of("CreateDBInstance", "AddTagsToResource")) {
            assertEquals(List.of(keyed), TagOnCreate.requestTagContexts(TagOnCreate.of("rds:" + operation,
                    form("Action=" + operation + tags)).orElseThrow()), operation);
        }
        Tagging proxy = TagOnCreate.of("rds:CreateDBProxy", form("Action=CreateDBProxy" + tags)).orElseThrow();
        assertEquals(List.of(plain), TagOnCreate.requestTagContexts(proxy));
        assertEquals(keyed, TagOnCreate.conditionContext(proxy, "rds:AddTagsToResource", proxy.sets().getFirst(),
                "rds:CreateDBProxy"));
        // A removal lists the keys alone, with no value to give the key.
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("stage"))), TagOnCreate.requestTagContexts(TagOnCreate.of(
                "rds:RemoveTagsFromResource", form("Action=RemoveTagsFromResource&TagKeys.member.1=stage"))
                .orElseThrow()));
    }

    @Test
    void anOperationTheTableDoesNotReadOrARequestCarryingNoTagsNeedsNothingHere() {
        assertEquals(Optional.empty(), TagOnCreate.of("sqs:SendMessage", json("{\"tags\":{\"a\":\"b\"}}")));
        assertEquals(Optional.empty(), TagOnCreate.of("dynamodb:CreateTable", json("{\"Tags\":[]}")));
        // A tags member of the other shape is none the handler reads, though the tagging action is checked for it.
        assertEquals(List.of(), sets("dynamodb:CreateTable", json("{\"Tags\":{\"a\":\"b\"}}")));
    }

    /**
     * Batch checks {@code batch:SetCapacityTags} "whenever a CreateComputeEnvironment or UpdateComputeEnvironment
     * request includes capacityTags": capacity tags included empty are checked, with no tags, while the environment's
     * own tags given empty carry none, and a request leaving the capacity tags out needs nothing here.
     */
    @Test
    void aMemberCheckedForATaggingActionOfItsOwnIsCheckedWhenTheRequestIncludesItEmpty() {
        Tagging empty = TagOnCreate.of("batch:UpdateComputeEnvironment",
                json("{\"computeEnvironment\":\"ce\",\"computeResources\":{\"capacityTags\":{}}}")).orElseThrow();
        assertEquals(List.of(new TagOnCreate.Scoped("batch:SetCapacityTags", List.of(set(Map.of())))), empty.scoped());
        Tagging tagged = TagOnCreate.of("batch:CreateComputeEnvironment", json("{\"computeEnvironmentName\":\"ce\","
                + "\"computeResources\":{\"capacityTags\":{\"team\":\"red\"}},\"tags\":{}}")).orElseThrow();
        assertEquals(List.of(new TagOnCreate.Scoped("batch:SetCapacityTags", List.of(set(Map.of("team", "red"))))),
                tagged.scoped());
        assertEquals(List.of(), tagged.sets());
        assertEquals(Optional.empty(), TagOnCreate.of("batch:UpdateComputeEnvironment",
                json("{\"computeEnvironment\":\"ce\",\"computeResources\":{\"maxvCpus\":4}}")));
    }

    /**
     * A request removing tags is checked with the keys it lists as {@code aws:TagKeys}: SQS's UntagQueue lists them as
     * {@code TagKeys} in a JSON body and as {@code TagKey.N} in a Query form, read in number order, a key given twice
     * once, and each other spelling of the list a list of its own. A list with no keys carries none.
     */
    @Test
    void anUntagRequestIsCheckedWithTheKeysItLists() {
        Tagging json = TagOnCreate.of("sqs:UntagQueue",
                json("{\"QueueUrl\":\"u\",\"TagKeys\":[\"team\",\"env\",\"team\"]}")).orElseThrow();
        assertEquals(List.of(List.of("team", "env")), json.tagKeys());
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("team", "env"))), TagOnCreate.requestTagContexts(json));
        assertEquals(List.of(List.of("env", "team")), TagOnCreate.of("sqs:UntagQueue",
                form("Action=UntagQueue&QueueUrl=u&TagKey.10=team&TagKey.02=env")).orElseThrow().tagKeys());
        assertEquals(List.of(List.of("team"), List.of("env"), List.of("team", "env")), TagOnCreate.of("sqs:UntagQueue",
                json("{\"QueueUrl\":\"u\",\"TagKeys\":[\"team\"],\"tagKeys\":[\"env\"]}")).orElseThrow().tagKeys());
        assertEquals(Optional.empty(), TagOnCreate.of("sqs:UntagQueue", json("{\"QueueUrl\":\"u\",\"TagKeys\":[]}")));
    }

    /**
     * A Query request's keys are read as an SDK sends them, each other spelling of the list as a list of its own, and
     * every list together: a key under another spelling or past a gap an SDK never leaves never keeps a deny on the
     * keys an SDK sends from matching, and a deny naming keys listed under different spellings holds.
     */
    @Test
    void theKeysAHandlerRemovesAreAListApartFromTheOnesItIgnores() {
        assertEquals(List.of(List.of("owner"), List.of("junk"), List.of("owner", "junk")), TagOnCreate.of(
                "sqs:UntagQueue", form("Action=UntagQueue&QueueUrl=u&TagKey.1=owner&tagkey.1=junk")).orElseThrow()
                .tagKeys());
        assertEquals(List.of(List.of("env"), List.of("env", "owner")), TagOnCreate.of("sqs:UntagQueue",
                form("Action=UntagQueue&QueueUrl=u&TagKey.1=env&TagKey.3=owner")).orElseThrow().tagKeys());
        assertEquals(List.of(List.of("owner"), List.of("junk"), List.of("owner", "junk")), TagOnCreate.of(
                "sns:UntagResource", form("Action=UntagResource&ResourceArn=a&TagKeys.member.1=owner&TagKeys.1=junk"))
                .orElseThrow().tagKeys());
        // An SDK numbers RDS's keys TagKeys.member.N; a key under another spelling is a list of its own.
        assertEquals(List.of(List.of("owner")), TagOnCreate.of("rds:RemoveTagsFromResource",
                form("Action=RemoveTagsFromResource&ResourceName=a&TagKeys.TagKey.1=owner")).orElseThrow()
                .tagKeys());
        // An SDK numbers Redshift's keys under the name the list's shape gives its members; the generic list apart.
        assertEquals(List.of(List.of("owner"), List.of("env"), List.of("owner", "env")), TagOnCreate.of(
                "redshift:DeleteTags", form("Action=DeleteTags&ResourceName=a&TagKeys.TagKey.1=owner"
                        + "&TagKeys.member.2=env")).orElseThrow().tagKeys());
    }

    /**
     * Elastic Load Balancing's 2012-06-01 RemoveTags lists its keys as structures holding a key alone, {@code
     * Tags.member.N.Key}, which an SDK numbers from 1 with no gap; the 2015-12-01 API's {@code TagKeys.member.N} under
     * the same action is read as before. A key under another spelling is a list apart, and in one with every key too.
     */
    @Test
    void classicLoadBalancingRemoveTagsIsCheckedWithTheKeysItsStructuresHold() {
        assertEquals(List.of(List.of("owner", "env"), List.of("owner", "env", "past")),
                TagOnCreate.of("elasticloadbalancing:RemoveTags", form("Action=RemoveTags&LoadBalancerNames.member.1=lb"
                        + "&Tags.member.1.Key=owner&Tags.member.2.Key=env&Tags.member.4.Key=past")).orElseThrow()
                        .tagKeys());
        assertEquals(List.of(List.of("owner"), List.of("junk"), List.of("owner", "junk")), TagOnCreate.of(
                "elasticloadbalancing:RemoveTags", form("Action=RemoveTags&LoadBalancerNames.member.1=lb"
                        + "&Tags.member.1.Key=owner&tags.member.1.key=junk")).orElseThrow().tagKeys());
        assertEquals(List.of(List.of("team")), TagOnCreate.of("elasticloadbalancing:RemoveTags",
                form("Action=RemoveTags&ResourceArns.member.1=arn&TagKeys.member.1=team")).orElseThrow().tagKeys());
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("owner"))), contexts("elasticloadbalancing:RemoveTags",
                json("{\"LoadBalancerNames\":[\"lb\"],\"Tags\":[{\"Key\":\"owner\"}]}")));
    }

    /** A body's list of keys sent as an object is read by its values, as the Logs and KMS handlers iterate it. */
    @Test
    void aListOfKeysSentAsAnObjectIsReadByItsValues() {
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("team"))), contexts("logs:UntagResource",
                json("{\"resourceArn\":\"a\",\"tagKeys\":{\"first\":\"team\"}}")));
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("owner"))), contexts("kms:UntagResource",
                json("{\"KeyId\":\"k\",\"TagKeys\":{\"first\":\"owner\"}}")));
    }

    /**
     * Athena's model gives UntagResource's keys in the query string, and its JSON protocol sends them in the body: a
     * request with an empty query string is read for the keys in its body.
     */
    @Test
    void aListTheModelGivesInTheQueryStringIsReadInTheBodyToo() {
        ContainerRequestContext request = json("{\"ResourceARN\":\"a\",\"TagKeys\":[\"owner\"]}");
        UriInfo uri = mock(UriInfo.class);
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("owner"))), contexts("athena:UntagResource", request));
    }

    /**
     * The operation's own action is checked with each tag specification's tags on the resources of its type, or on
     * the ARN the table gives the type where none of them is of it, and on every other resource with each set.
     */
    @Test
    void theOwnActionIsCheckedWithEachResourceTypesTagsOnTheResourcesOfThatType() {
        Tagging tagging = TagOnCreate.of("ec2:RunInstances", form("Action=RunInstances&ImageId=ami-1"
                + "&TagSpecification.1.ResourceType=instance&TagSpecification.1.Tag.1.Key=team"
                + "&TagSpecification.1.Tag.1.Value=blue&TagSpecification.2.ResourceType=volume"
                + "&TagSpecification.2.Tag.1.Key=env&TagSpecification.2.Tag.1.Value=red")).orElseThrow();
        Map<String, List<String>> instanceTags = Map.of("aws:RequestTag/team", List.of("blue"),
                "aws:TagKeys", List.of("team"));
        Map<String, List<String>> volumeTags = Map.of("aws:RequestTag/env", List.of("red"),
                "aws:TagKeys", List.of("env"));
        String image = "arn:aws:ec2:us-east-1::image/ami-1";
        String instance = "arn:aws:ec2:us-east-1:123456789012:instance/*";
        assertEquals(List.of(new TagOnCreate.OwnCheck(List.of(instance), List.of(instanceTags)),
                        new TagOnCreate.OwnCheck(List.of("arn:aws:ec2:us-east-1:123456789012:volume/*"),
                                List.of(volumeTags)),
                        new TagOnCreate.OwnCheck(List.of(image), List.of(instanceTags, volumeTags))),
                TagOnCreate.ownChecks(tagging, "ec2:RunInstances", "aws", "us-east-1", "123456789012",
                        List.of(image, instance), List.of(instance)));
        // A request whose tags name no resource type is checked with each set on every resource.
        Tagging queue = TagOnCreate.of("sqs:TagQueue", form("Action=TagQueue&QueueUrl=u&Tag.1.Key=team"
                + "&Tag.1.Value=blue")).orElseThrow();
        assertEquals(List.of(new TagOnCreate.OwnCheck(List.of("q"), List.of(instanceTags))),
                TagOnCreate.ownChecks(queue, "sqs:TagQueue", "aws", "us-east-1", "123456789012", List.of("q"),
                        List.of()));
    }

    /**
     * A resource a create makes of a type none of its tag specifications names is made with none of their tags, and
     * so is checked with none: a fleet tagging only itself makes untagged instances, which the fleet's tags neither
     * satisfy nor refuse.
     */
    @Test
    void aMadeResourceNoTagSpecificationNamesIsCheckedWithNoneOfTheirTags() {
        Tagging tagging = TagOnCreate.of("ec2:CreateFleet", form("Action=CreateFleet&Type=instant"
                + "&TagSpecification.1.ResourceType=fleet&TagSpecification.1.Tag.1.Key=team"
                + "&TagSpecification.1.Tag.1.Value=blue")).orElseThrow();
        Map<String, List<String>> fleetTags = Map.of("aws:RequestTag/team", List.of("blue"),
                "aws:TagKeys", List.of("team"));
        String fleet = "arn:aws:ec2:us-east-1:123456789012:fleet/*";
        String instance = "arn:aws:ec2:us-east-1:123456789012:instance/*";
        String subnet = "arn:aws:ec2:us-east-1:123456789012:subnet/subnet-1";
        assertEquals(List.of(new TagOnCreate.OwnCheck(List.of(fleet), List.of(fleetTags)),
                        new TagOnCreate.OwnCheck(List.of(instance), List.of()),
                        new TagOnCreate.OwnCheck(List.of(subnet), List.of(fleetTags))),
                TagOnCreate.ownChecks(tagging, "ec2:CreateFleet", "aws", "us-east-1", "123456789012",
                        List.of(fleet, subnet, instance), List.of(fleet, instance)));
    }

    /** A Logs create or tag call carries the tags it asks to attach, and an untag call the keys it asks to remove. */
    @Test
    void aLogsTagCallCarriesTheTagsItAsksToAttachOrRemove() {
        String group = "\"resourceArn\":\"arn:aws:logs:us-east-1:123456789012:log-group:app\"";
        assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("blue"), "aws:TagKeys", List.of("team"))),
                contexts("logs:TagResource", json("{" + group + ",\"tags\":{\"team\":\"blue\"}}")));
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("team"))),
                contexts("logs:UntagResource", json("{" + group + ",\"tagKeys\":[\"team\"]}")));
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("team"))),
                contexts("logs:UntagLogGroup", json("{\"logGroupName\":\"app\",\"tags\":[\"team\"]}")));
        assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("red"), "aws:TagKeys", List.of("team"))),
                contexts("logs:CreateLogGroup", json("{\"logGroupName\":\"app\",\"tags\":{\"team\":\"red\"}}")));
        assertEquals(Optional.empty(), TagOnCreate.of("logs:CreateLogGroup",
                json("{\"logGroupName\":\"app\",\"logStreamName\":\"s\"}")));
    }

    /**
     * IAM's tagging operations carry the tags they add, a value missing read as empty; a tag numbered past a gap or
     * under the bare list is checked with its spelling's others and with every tag together, and the request with no
     * tags too, as an SDK's numbering gives none.
     */
    @ParameterizedTest
    @ValueSource(strings = {"iam:TagRole", "iam:TagUser", "iam:TagInstanceProfile", "iam:TagMFADevice",
            "iam:TagOpenIDConnectProvider", "iam:TagSAMLProvider", "iam:TagPolicy", "iam:TagServerCertificate"})
    void iamTaggingCarriesRequestedValuesAndEveryKey(String operation) {
        assertEquals(List.of(Map.of("aws:RequestTag/Owner", List.of("team-a"), "aws:RequestTag/Env", List.of(""),
                        "aws:TagKeys", List.of("Owner", "Env"))),
                contexts(operation, form("Tags.member.1.Key=Owner&Tags.member.1.Value=team-a"
                        + "&Tags.member.2.Key=Env&Tags.member.2.Value=")));
        assertEquals(List.of(Map.of(), Map.of("aws:RequestTag/Owner", List.of("team-a"), "aws:TagKeys",
                        List.of("Owner")), Map.of("aws:RequestTag/Env", List.of(""), "aws:TagKeys", List.of("Env")),
                        Map.of("aws:RequestTag/Owner", List.of("team-a"), "aws:RequestTag/Env", List.of(""),
                                "aws:TagKeys", List.of("Owner", "Env"))),
                contexts(operation, form("Tags.member.2.Key=Owner&Tags.member.2.Value=team-a"
                        + "&Tags.7.Key=Env&Tags.7.Value=")));
    }

    /**
     * IAM's untagging operations carry the keys they remove and no tag's value; keys past a gap or under the bare
     * list are each spelling's list of their own, and one with every key.
     */
    @ParameterizedTest
    @ValueSource(strings = {"iam:UntagRole", "iam:UntagUser", "iam:UntagInstanceProfile", "iam:UntagMFADevice",
            "iam:UntagOpenIDConnectProvider", "iam:UntagSAMLProvider", "iam:UntagPolicy", "iam:UntagServerCertificate"})
    void iamUntaggingReadsSparseKeysAndIgnoresTagValues(String operation) {
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("Owner")), Map.of("aws:TagKeys", List.of("Env")),
                        Map.of("aws:TagKeys", List.of("Owner", "Env"))),
                contexts(operation, form("TagKeys.member.2=Owner&TagKeys.7=Env&Tags.member.1.Key=Wrong"
                        + "&Tags.member.1.Value=x")));
        assertEquals(Optional.empty(), TagOnCreate.of(operation, form("RoleName=r")));
    }

    /** A repeated parameter keeps its first value, and a GET request carries its tags in its query string. */
    @Test
    void iamRequestTagValuesMatchTheQueryHandlerForGetAndDuplicateParameters() {
        assertEquals(List.of("first"), contexts("iam:TagUser",
                form("Tags.member.1.Key=Owner&Tags.member.1.Value=first&Tags.member.1.Value=second"))
                .getFirst().get("aws:RequestTag/Owner"));
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, "TagUser", null));
        UriInfo uri = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("Tags.member.1.Key", "Owner");
        query.putSingle("Tags.member.1.Value", "team-a");
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getQueryParameters()).thenReturn(query);
        assertEquals(List.of(Map.of("aws:RequestTag/Owner", List.of("team-a"), "aws:TagKeys", List.of("Owner"))),
                contexts("iam:TagUser", request));
    }

    /** Elastic Beanstalk's UpdateTagsForResource adds the tags it lists and removes others by key: each is checked. */
    @Test
    void aRequestAddingSomeTagsAndRemovingOthersIsCheckedWithBoth() {
        assertEquals(List.of(Map.of("aws:RequestTag/team", List.of("blue"), "aws:TagKeys", List.of("team")),
                        Map.of("aws:TagKeys", List.of("owner"))),
                contexts("elasticbeanstalk:UpdateTagsForResource", form("Action=UpdateTagsForResource&ResourceArn=a"
                        + "&TagsToAdd.member.1.Key=team&TagsToAdd.member.1.Value=blue&TagsToRemove.member.1=owner")));
    }

    /**
     * EC2's {@code RunInstances} is checked with each tag specification's tags apart, as AWS checks each resource it
     * launches with its own; {@code CreateTags} with the tags it adds, a GET request's repeated value read as its
     * handler reads it.
     */
    @Test
    void ec2sOwnActionsAreCheckedWithEachResourcesTagsApart() {
        assertEquals(List.of(Map.of("aws:RequestTag/Team", List.of("payments"), "aws:TagKeys", List.of("Team")),
                        Map.of("aws:RequestTag/Env", List.of("prod"), "aws:TagKeys", List.of("Env"))),
                contexts("ec2:RunInstances", form("Action=RunInstances"
                        + "&TagSpecification.1.ResourceType=instance"
                        + "&TagSpecification.1.Tag.1.Key=Team&TagSpecification.1.Tag.1.Value=payments"
                        + "&TagSpecification.2.ResourceType=volume"
                        + "&TagSpecification.2.Tag.1.Key=Env&TagSpecification.2.Tag.1.Value=prod")));
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, "CreateTags", null));
        UriInfo uri = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("ResourceId.1", "i-target");
        query.add("Tag.1.Key", "Team");
        query.add("Tag.1.Value", "A+B%2F");
        query.add("Tag.1.Value", "ignored");
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getQueryParameters()).thenReturn(query);
        assertEquals(List.of(Map.of("aws:RequestTag/Team", List.of("A+B%2F"), "aws:TagKeys", List.of("Team"))),
                contexts("ec2:CreateTags", request));
    }

    /** The condition keys the operation's own action is checked with, once for each reading of the request's tags. */
    private static List<Map<String, List<String>>> contexts(String operation, ContainerRequestContext request) {
        return TagOnCreate.requestTagContexts(TagOnCreate.of(operation, request).orElseThrow());
    }

    /**
     * A REST-XML request is read at its members' elements below the document element, a list's elements by the name its
     * model gives them, each text as its handler reads it: CloudFront's tags at {@code Tags/Items/Tag}, or, for its
     * TagResource, whose body is the {@code Tags} itself, at {@code Items/Tag}; the keys its UntagResource removes at
     * {@code Items/Key}; Route 53's at {@code AddTags/Tag} and {@code RemoveTagKeys/Key}.
     */
    @Test
    void anXmlBodyIsReadAtItsMembersElements() {
        String distribution = "<DistributionConfigWithTags xmlns=\"http://cloudfront.amazonaws.com/doc/2020-05-31/\">"
                + "<DistributionConfig><CallerReference>r</CallerReference></DistributionConfig><Tags><Items>"
                + "<Tag><Key>team</Key><Value> blue </Value></Tag><Tag><Key>env</Key></Tag></Items></Tags>"
                + "</DistributionConfigWithTags>";
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("team", " blue ");
        tags.put("env", "");
        assertEquals(List.of(set(tags)), xmlSets("cloudfront:CreateDistributionWithTags", xml(distribution)));
        assertEquals(List.of(), TagOnCreate.of("cloudfront:CreateDistributionWithTags", xml(distribution), true)
                .orElseThrow().otherSpellings());
        assertEquals(List.of(set(Map.of("team", "blue"))), xmlSets("cloudfront:TagResource",
                xml("<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag></Items></Tags>")));
        assertEquals(List.of(List.of("team", "env")), TagOnCreate.of("cloudfront:UntagResource",
                xml("<TagKeys><Items><Key>team</Key><Key>env</Key></Items></TagKeys>"), true).orElseThrow().tagKeys());

        Tagging changed = TagOnCreate.of("route53:ChangeTagsForResource", xml("<ChangeTagsForResourceRequest>"
                + "<AddTags><Tag><Key>team</Key><Value>blue</Value></Tag></AddTags>"
                + "<RemoveTagKeys><Key>env</Key></RemoveTagKeys></ChangeTagsForResourceRequest>"), true).orElseThrow();
        assertEquals(List.of(set(Map.of("team", "blue"))), changed.sets());
        assertEquals(List.of(List.of("env")), changed.tagKeys());
        // The keys of the tags it adds are not keys it removes: a request adding tags alone removes none.
        assertEquals(List.of(), TagOnCreate.of("route53:ChangeTagsForResource", xml("<ChangeTagsForResourceRequest>"
                + "<AddTags><Tag><Key>team</Key><Value>blue</Value></Tag></AddTags>"
                + "</ChangeTagsForResourceRequest>"), true).orElseThrow().tagKeys());
    }

    /**
     * S3's CreateBucket carries its tags at {@code Tags/Tag} of its {@code CreateBucketConfiguration}, S3 Control's
     * TagResource at {@code Tags/Tag}, and its UntagResource the keys it removes in its {@code tagKeys} query
     * parameters. A list whose model names no elements, as S3 Control's {@code CreateJob} {@code Tags}, holds
     * {@code member} ones, as REST-XML serializes it, read at the list's path alone.
     */
    @Test
    void s3AndS3ControlRequestsAreReadAtTheirModeledMembers() {
        assertEquals(List.of(set(Map.of("team", "blue"))), xmlSets("s3:CreateBucket",
                xml("<CreateBucketConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                        + "<Tags><Tag><Key>team</Key><Value>blue</Value></Tag></Tags></CreateBucketConfiguration>")));
        assertEquals(List.of(set(Map.of("team", "blue"))), xmlSets("s3:TagResource",
                xml("<TagResourceRequest><Tags><Tag><Key>team</Key><Value>blue</Value></Tag></Tags>"
                        + "</TagResourceRequest>")));
        assertEquals(List.of(set(Map.of("team", "blue"))), xmlSets("s3:CreateJob",
                xml("<CreateJobRequest><Tags><member><Key>team</Key><Value>blue</Value></member></Tags>"
                        + "</CreateJobRequest>")));
        // An unnamed list is read at its path alone: a manifest's Fields and an operation's TagSet hold members too.
        assertEquals(List.of(set(Map.of("team", "blue"))), xmlSets("s3:CreateJob",
                xml("<CreateJobRequest><Operation><S3PutObjectTagging><TagSet><member><Key>owner</Key>"
                        + "<Value>x</Value></member></TagSet></S3PutObjectTagging></Operation><Manifest><Spec>"
                        + "<Fields><member>Bucket</member><member>Key</member></Fields></Spec></Manifest>"
                        + "<Tags><member><Key>team</Key><Value>blue</Value></member></Tags></CreateJobRequest>")));
        assertEquals(Optional.empty(), TagOnCreate.of("s3:CreateJob", xml("<CreateJobRequest><Manifest><Spec>"
                + "<Fields><member>Bucket</member></Fields></Spec></Manifest></CreateJobRequest>"), true));

        ContainerRequestContext untag = xml("<UntagResourceRequest><tagKeys><member>owner</member></tagKeys>"
                + "</UntagResourceRequest>");
        UriInfo uri = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.addAll("tagKeys", "team", "env");
        when(untag.getUriInfo()).thenReturn(uri);
        when(uri.getQueryParameters()).thenReturn(query);
        // The keys are in the query string alone: S3 Control reads none from a body.
        assertEquals(List.of(Map.of("aws:TagKeys", List.of("team", "env"))),
                TagOnCreate.requestTagContexts(TagOnCreate.of("s3:UntagResource", untag, true).orElseThrow()));
    }

    /**
     * An S3 object's tags are its {@code x-amz-tagging} header, a query string, read as the handler parses it, and
     * checked under {@code s3:RequestObjectTag/<key>} and {@code s3:RequestObjectTagKeys}, the keys s3:PutObject and
     * s3:PutObjectTagging take in place of {@code aws:RequestTag} and {@code aws:TagKeys}. The object's content is not
     * read for them.
     */
    @Test
    void anObjectsTagsAreReadFromItsTaggingHeaderUnderS3sKeys() {
        ContainerRequestContext put = xml("the object's content");
        when(put.getHeaderString("x-amz-tagging")).thenReturn("%54eam=one&team=three&Cost%20Center=four");
        Tagging tagging = TagOnCreate.of("s3:PutObject", put, true).orElseThrow();
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("Team", "one");
        tags.put("team", "three");
        tags.put("Cost Center", "four");
        assertEquals(List.of(set(tags)), tagging.sets());
        assertEquals(List.of("s3:PutObjectTagging"), tagging.actions());
        Map<String, List<String>> own = TagOnCreate.requestTagContexts(tagging).getFirst();
        assertEquals(List.of("Team", "team", "Cost Center"), own.get("s3:RequestObjectTagKeys"));
        assertEquals(List.of("four"), own.get("s3:RequestObjectTag/Cost Center"));
        assertTrue(own.keySet().stream().noneMatch(key -> key.startsWith("aws:")), own.toString());
        assertEquals(own, TagOnCreate.conditionContext(tagging, "s3:PutObjectTagging", tagging.sets().getFirst(),
                "s3:PutObject"));
        verify(put, never()).getEntityStream();
    }

    /**
     * IoT's CreateTopicRule sends a rule's tags in the same header, "For URI Request parameters use format:
     * ...key1=value1&key2=value2...", read past the 10 an S3 object takes, as IoT takes up to 50, and checked under
     * {@code aws:RequestTag/<key>}; the rule's JSON body is no tag set.
     */
    @Test
    void aTopicRulesTagsAreReadFromItsTaggingHeader() {
        ContainerRequestContext create = request("application/json",
                "{\"topicRulePayload\":{\"sql\":\"SELECT * FROM 'a'\",\"actions\":[]}}"
                        .getBytes(StandardCharsets.UTF_8));
        Map<String, String> tags = UrlEncodedTagSets.numbered(Map.of("team", "web"), 10);
        when(create.getHeaderString("x-amz-tagging")).thenReturn(UrlEncodedTagSets.header(tags));
        Tagging tagging = TagOnCreate.of("iot:CreateTopicRule", create).orElseThrow();
        assertEquals(List.of(set(tags)), tagging.sets());
        assertEquals(List.of("iot:TagResource"), tagging.actions());
        assertEquals(List.of("web"), TagOnCreate.requestTagContexts(tagging).getFirst().get("aws:RequestTag/team"));
    }

    /** A presigned URL may carry the header in its query string; a request with the header, empty too, reads it. */
    @Test
    void anObjectsTagsComeFromThePresignedQueryOnlyWhereTheRequestHasNoHeader() {
        ContainerRequestContext put = xml("");
        UriInfo uri = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("x-amz-tagging", "%54eam=payments");
        when(put.getUriInfo()).thenReturn(uri);
        when(uri.getQueryParameters()).thenReturn(query);
        assertEquals(List.of(set(Map.of("Team", "payments"))), xmlSets("s3:CreateMultipartUpload", put));
        when(put.getHeaderString("x-amz-tagging")).thenReturn("Other=value");
        assertEquals(List.of(set(Map.of("Other", "value"))), xmlSets("s3:PutObject", put));
        when(put.getHeaderString("x-amz-tagging")).thenReturn("");
        assertEquals(Optional.empty(), TagOnCreate.of("s3:PutObject", put, true));
    }

    /**
     * A CopyObject applies its {@code x-amz-tagging} only under {@code x-amz-tagging-directive: REPLACE}, case aside;
     * under the default {@code COPY} the copy keeps the source's tags, which the handler checks.
     */
    @Test
    void aCopysTagsAreReadOnlyWhenItReplacesTheSourcesTags() {
        ContainerRequestContext copy = xml("");
        when(copy.getHeaderString("x-amz-tagging")).thenReturn("team=blue");
        assertEquals(Optional.empty(), TagOnCreate.of("s3:CopyObject", copy, true));
        when(copy.getHeaderString("x-amz-tagging-directive")).thenReturn("COPY");
        assertEquals(Optional.empty(), TagOnCreate.of("s3:CopyObject", copy, true));
        when(copy.getHeaderString("x-amz-tagging-directive")).thenReturn("replace");
        assertEquals(List.of(set(Map.of("team", "blue"))), xmlSets("s3:CopyObject", copy));
    }

    /** A header the handler refuses is refused by the check as the handler refuses it, not read in part. */
    @ParameterizedTest
    @ValueSource(strings = {"team=a&team=b", "team=%zz", "%zz=a", "team", "=a"})
    void anObjectsTaggingHeaderTheHandlerRefusesIsRefusedAsItIs(String header) {
        ContainerRequestContext put = xml("");
        when(put.getHeaderString("x-amz-tagging")).thenReturn(header);
        AwsException refused = assertThrows(AwsException.class, () -> TagOnCreate.of("s3:PutObject", put, true));
        assertEquals("InvalidArgument", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void putObjectTaggingsBodyTagsAreCheckedUnderS3sKeys() {
        Tagging tagging = TagOnCreate.of("s3:PutObjectTagging", xml("<Tagging><TagSet><Tag><Key>Team</Key>"
                + "<Value>payments</Value></Tag><Tag><Key>Cost&amp;Center</Key><Value>42</Value></Tag></TagSet>"
                + "</Tagging>"), true).orElseThrow();
        Map<String, List<String>> own = TagOnCreate.requestTagContexts(tagging).getFirst();
        assertEquals(List.of("42"), own.get("s3:RequestObjectTag/Cost&Center"));
        assertEquals(List.of("Team", "Cost&Center"), own.get("s3:RequestObjectTagKeys"));
        assertEquals(List.of(), tagging.actions());
        assertEquals(Optional.empty(), TagOnCreate.of("s3:PutObjectTagging", xml("<Tagging><TagSet/></Tagging>"),
                true));
    }

    /**
     * CloudFront's and Route 53's handlers apply each {@code Tag} anywhere in the body, so those are the tags read, the
     * ones at the modeled path another spelling: a deny on a tag holds wherever the request puts it. A body that does
     * not parse to its end is read as far as those handlers read it. The keys their untagging removes are read at the
     * modeled path alone, where those handlers read them.
     */
    @Test
    void anXmlBodysTagsAreReadWhereverItsHandlerFindsThem() {
        String misplaced = "<DistributionConfigWithTags><DistributionConfig><Tag><Key>owner</Key><Value>x</Value></Tag>"
                + "</DistributionConfig><Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag></Items></Tags>"
                + "</DistributionConfigWithTags>";
        Tagging tagging = TagOnCreate.of("cloudfront:CreateDistributionWithTags", xml(misplaced), true).orElseThrow();
        Map<String, String> found = new LinkedHashMap<>();
        found.put("owner", "x");
        found.put("team", "blue");
        assertEquals(List.of(set(found)), tagging.sets());
        assertEquals(List.of(), tagging.otherSpellings());

        Tagging unclosed = TagOnCreate.of("cloudfront:TagResource",
                xml("<Tags><Items><Tag><Key>owner</Key><Value>x</Value></Tag><Tag>"), true).orElseThrow();
        assertEquals(List.of(set(Map.of("owner", "x"))), unclosed.sets());
        assertEquals(List.of(), unclosed.otherSpellings());

        assertEquals(Optional.empty(), TagOnCreate.of("cloudfront:UntagResource",
                xml("<TagKeys><Other><Key>team</Key></Other></TagKeys>"), true));
        assertEquals(List.of(List.of("team", "env")), TagOnCreate.of("cloudfront:UntagResource",
                xml("<TagKeys><Items><Key>team</Key></Items><Items><Key>env</Key></Items></TagKeys>"), true)
                .orElseThrow().tagKeys());
    }

    private static TagSet set(Map<String, String> tags) {
        return new TagSet(null, tags);
    }

    /** The sets of tags the request carries as its handler reads them. */
    private static List<TagSet> sets(String operation, ContainerRequestContext request) {
        return TagOnCreate.of(operation, request).orElseThrow().sets();
    }

    /** The sets of tags a request to a REST-XML service carries as its handler reads them. */
    private static List<TagSet> xmlSets(String operation, ContainerRequestContext request) {
        return TagOnCreate.of(operation, request, true).orElseThrow().sets();
    }

    private static ContainerRequestContext json(String body) {
        return request("application/x-amz-json-1.1", body.getBytes(StandardCharsets.UTF_8));
    }

    private static ContainerRequestContext xml(String body) {
        return request("application/xml", body.getBytes(StandardCharsets.UTF_8));
    }

    private static ContainerRequestContext form(String body) {
        return MockQueryRequests.postedToRoot(request("application/x-www-form-urlencoded",
                body.getBytes(StandardCharsets.UTF_8)));
    }

    private static ContainerRequestContext request(String mediaType, byte[] bytes) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMediaType()).thenReturn(MediaType.valueOf(mediaType));
        when(request.getEntityStream()).thenAnswer(invocation -> new ByteArrayInputStream(bytes));
        return request;
    }
}
