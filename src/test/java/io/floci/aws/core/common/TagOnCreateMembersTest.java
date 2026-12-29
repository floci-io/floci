package io.floci.aws.core.common;

import io.floci.aws.core.common.PassedRoleMembers.Into;
import io.floci.aws.core.common.PassedRoleMembers.Step;
import io.floci.aws.core.common.TagOnCreateMembers.Entry;
import io.floci.aws.core.common.TagOnCreateMembers.Member;
import io.floci.aws.testing.MockQueryRequests;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The vendored table of the tagging action each operation that tags what it creates needs, and that
 * {@link TagOnCreate} reads every member it gives, from its JSON or CloudFront XML body and from Query form parameters.
 */
class TagOnCreateMembersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void theTableReadsTheOperationsOfEveryNamespaceItCoversOnce() {
        TagOnCreateMembers.Table table = TagOnCreateMembers.table();
        assertFalse(table.entries().isEmpty());
        for (String operation : table.entries().keySet()) {
            assertFalse(table.notRead().contains(operation), operation);
            assertTrue(table.namespaces().contains(operation.substring(0, operation.indexOf(':'))), operation);
        }
        assertTrue(table.otherNamespaces().stream().noneMatch(table.namespaces()::contains));
        assertTrue(table.notCovered().stream().noneMatch(table.namespaces()::contains));
    }

    @Test
    void onlyAMeasuredCreateHasItsRequestTagsReadAsResourceTags() {
        assertTrue(TagOnCreateMembers.table().entries().get("iam:CreateRole").resourceTagsOnCreate());
        assertTrue(TagOnCreateMembers.table().entries().get("secretsmanager:CreateSecret").resourceTagsOnCreate());
        assertFalse(TagOnCreateMembers.table().entries().get("iam:CreateUser").resourceTagsOnCreate());
    }

    /**
     * CreateLogGroup's API reference says "To assign tags when you create a log group, you must have either the
     * logs:TagResource or logs:TagLogGroup permission", so the table lets its tags through on either.
     */
    @Test
    void anOperationWhoseTagsNeedEitherOfTwoTaggingActionsIsReadAsTakingAnyOne() {
        Entry entry = TagOnCreateMembers.of("logs:CreateLogGroup");
        // In the order its API reference names them, so a refusal names logs:TagResource.
        assertEquals(List.of("logs:TagResource", "logs:TagLogGroup"), entry.tagging());
        assertTrue(entry.anyTagging());
        assertFalse(TagOnCreateMembers.of("sqs:CreateQueue").anyTagging());
        TagOnCreate.Tagging tagging = TagOnCreate.of("logs:CreateLogGroup",
                json("{\"logGroupName\":\"g\",\"tags\":{\"team\":\"blue\"}}")).orElseThrow();
        assertTrue(tagging.anyTagging());
        assertEquals(entry.tagging(), tagging.actions());
    }

    @Test
    void aTagListIsReadAsItsStepsAndATagSpecificationListByItsResourceType() {
        Member list = member("{\"member\":\"TagSpecification[item].Tag[item]\",\"key\":\"Key\",\"value\":\"Value\","
                + "\"resourceType\":\"ResourceType\"}");
        assertEquals(List.of(new Step("TagSpecification", Into.LIST, "item"), new Step("Tag", Into.LIST, "item")),
                list.steps());
        assertEquals("ResourceType", list.resourceType());
        assertTrue(list.inForm());

        Member named = member("{\"member\":\"Tags[Tag]\",\"key\":\"Key\",\"value\":\"Value\"}");
        assertEquals(List.of(new Step("Tags", Into.LIST, "Tag")), named.querySteps());
        assertNull(named.resourceType());
        assertFalse(member("{\"member\":\"Settings{Tags}.Tags[]\",\"key\":\"Key\",\"value\":\"Value\"}").inForm());
    }

    @Test
    void aTagMapIsReadFromAFormUnderItsQueryName() {
        Member map = member("{\"member\":\"tags{}\",\"query\":\"Tag{}\"}");
        assertEquals(List.of(new Step("tags", Into.MAP, null)), map.steps());
        assertEquals(List.of(new Step("Tag", Into.MAP, null)), map.querySteps());
        assertNull(map.key());
    }

    /** A tag specification's tags are checked on the resource of its type, an ARN the table gives each type. */
    @Test
    void theTableGivesAnArnForEachResourceTypeATagSpecificationCanName() {
        Map<String, String> ec2 = TagOnCreateMembers.table().resourceArns().get("ec2");
        assertEquals("arn:${Partition}:ec2:${Region}:${Account}:instance/*", ec2.get("instance"));
        assertEquals("arn:${Partition}:ec2:${Region}::image/*", ec2.get("image"));
        for (Map.Entry<String, Entry> operation : TagOnCreateMembers.table().entries().entrySet()) {
            for (Member member : operation.getValue().members()) {
                assertTrue(member.resourceType() == null || TagOnCreateMembers.table().resourceArns()
                        .containsKey(operation.getKey().substring(0, operation.getKey().indexOf(':'))), operation.getKey());
            }
        }
    }

    /**
     * An operation whose tags need several tagging actions names each, as the Aurora User Guide has for a data group:
     * "To add tags when you create a data group, grant rds:AddTagsToResource and rds:AddTagsToDataGroup on *".
     */
    @Test
    void anOperationWhoseTagsNeedSeveralTaggingActionsNamesEach() {
        assertEquals(List.of("rds:AddTagsToDataGroup", "rds:AddTagsToResource"),
                TagOnCreateMembers.of("rds:CreateDataGroup").tagging());
        assertEquals(List.of("sqs:TagQueue"), TagOnCreateMembers.of("sqs:CreateQueue").tagging());
    }

    /**
     * An operation whose own action takes the request's tags while the Service Reference lists no tagging action beside
     * it needs none, and its tags are read for its own action: a create such as Elastic Beanstalk's CreateApplication,
     * and a tagging operation such as SQS's TagQueue, whose Query form names its tags {@code Tag}.
     */
    @Test
    void anOperationNeedingNoTaggingActionIsReadForItsOwnAction() throws Exception {
        for (String operation : List.of("elasticbeanstalk:CreateApplication", "sqs:TagQueue")) {
            Entry entry = TagOnCreateMembers.of(operation);
            assertEquals(List.of(), entry.tagging(), operation);
            assertTrue(entry.requestTags(), operation);
        }
        assertEquals(List.of(new Step("Tag", Into.MAP, null)),
                TagOnCreateMembers.of("sqs:TagQueue").members().getFirst().querySteps());
        Entry parsed = parse("{\"operations\":{\"a:B\":{\"tagging\":[],\"requestTags\":true,"
                + "\"tags\":[{\"member\":\"Tags{}\"}]}}}").entries().get("a:B");
        assertEquals(List.of(), parsed.tagging());
        assertTrue(parsed.requestTags());
    }

    /**
     * A member AWS checks a tagging action of its own for names it, in place of the entry's: Batch checks
     * {@code batch:SetCapacityTags} for a compute environment's {@code computeResources.capacityTags} alone, and
     * {@code batch:TagResource} for the compute environment's own {@code tags}. An update carrying no other tags needs
     * no tagging action of its own, and a member naming none, or one by resource type, fails to load.
     */
    @Test
    void aMemberCheckedForATaggingActionOfItsOwnNamesIt() throws Exception {
        Entry create = TagOnCreateMembers.of("batch:CreateComputeEnvironment");
        assertEquals(List.of("batch:TagResource"), create.tagging());
        assertEquals(Map.of("computeResources.capacityTags{}", List.of("batch:SetCapacityTags"), "tags{}", List.of()),
                create.members().stream().collect(Collectors.toMap(Member::path, Member::tagging)));
        Entry update = TagOnCreateMembers.of("batch:UpdateComputeEnvironment");
        assertEquals(List.of(), update.tagging());
        assertFalse(update.requestTags());
        assertEquals(List.of(List.of("batch:SetCapacityTags")), update.members().stream().map(Member::tagging).toList());
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags{}\",\"tagging\":[]}"));
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Specs[].Tags[]\",\"key\":\"K\","
                + "\"value\":\"V\",\"resourceType\":\"Type\",\"tagging\":[\"a:T\"]}"));
    }

    /**
     * An operation whose request carries no tags while its own action takes them is read for the keys of the tags it
     * removes: SQS's UntagQueue lists them as {@code TagKeys}, which its Query form names {@code TagKey}, and Lambda's
     * UntagResource in its query string.
     */
    @Test
    void anOperationRemovingTagsIsReadForTheKeysItLists() throws Exception {
        Entry queue = TagOnCreateMembers.of("sqs:UntagQueue");
        assertEquals(List.of(), queue.tagging());
        assertTrue(queue.requestTags());
        assertEquals(List.of(), queue.members());
        assertEquals(new Step("TagKeys", Into.LIST, ""), queue.tagKeys().getFirst().step());
        assertEquals(new Step("TagKey", Into.LIST, ""), queue.tagKeys().getFirst().queryStep());
        assertFalse(queue.tagKeys().getFirst().inQueryString());
        TagOnCreateMembers.KeyList lambda = TagOnCreateMembers.of("lambda:UntagResource").tagKeys().getFirst();
        assertEquals(new Step("tagKeys", Into.LIST, ""), lambda.step());
        assertTrue(lambda.inQueryString());
        assertEquals(List.of(), TagOnCreateMembers.of("sqs:TagQueue").tagKeys());
    }

    /**
     * The table gives how the Query serializer numbers a member where an SDK does not number it under {@code member}
     * or {@code entry}: SQS's flattened tag map under {@code Tag.N.Key}, its flattened key list under {@code TagKey.N},
     * and EC2's every list right under its name.
     */
    @Test
    void howTheQuerySerializerNumbersAMemberIsRead() throws Exception {
        Member queue = TagOnCreateMembers.of("sqs:CreateQueue").members().getFirst();
        assertEquals(new TagOnCreateMembers.QueryNumbering(true, "Key", "Value"), queue.queryNumbering());
        assertTrue(queue.flattened());
        assertEquals("Key", queue.queryKey());
        assertEquals("Value", queue.queryValue());
        assertTrue(TagOnCreateMembers.of("sqs:UntagQueue").tagKeys().getFirst().flattened());
        Member instances = TagOnCreateMembers.of("ec2:RunInstances").members().getFirst();
        assertEquals(new TagOnCreateMembers.QueryNumbering(true, null, null), instances.queryNumbering());
        Member topic = TagOnCreateMembers.of("sns:CreateTopic").members().getFirst();
        assertNull(topic.queryNumbering());
        assertFalse(topic.flattened());
        assertEquals("key", member("{\"member\":\"Tags{}\"}").queryKey());
        for (String numbering : List.of("{}", "{\"flattened\":true}", "{\"flattened\":\"yes\",\"key\":\"K\","
                + "\"value\":\"V\"}", "{\"flattened\":true,\"key\":\"K\"}")) {
            assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags{}\",\"queryNumbering\":"
                    + numbering + "}"), numbering);
        }
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags[]\",\"key\":\"K\","
                + "\"value\":\"V\",\"queryNumbering\":{\"flattened\":true,\"key\":\"K\",\"value\":\"V\"}}"));
    }

    @Test
    void aMemberInAHeaderAndTheKeysTheTagsAreCheckedUnderAreRead() throws Exception {
        Member header = member("{\"member\":\"Tagging\",\"header\":\"x-amz-tagging\",\"encoding\":\"query\","
                + "\"when\":{\"header\":\"x-amz-tagging-directive\",\"is\":\"REPLACE\"}}");
        assertEquals("x-amz-tagging", header.header());
        assertEquals(new TagOnCreateMembers.AppliedWhen("x-amz-tagging-directive", "REPLACE"), header.when());
        assertEquals(List.of(), header.steps());
        assertNull(member("{\"member\":\"Tagging\",\"header\":\"x-amz-tagging\",\"encoding\":\"query\"}").when());
        Entry entry = parse("{\"operations\":{\"a:B\":{\"tagging\":[],\"requestTags\":true,\"requestTagNames\":"
                + "{\"tag\":\"a:RequestThingTag/\",\"keys\":\"a:RequestThingTagKeys\"},"
                + "\"tags\":[{\"member\":\"Tags{}\"}]}}}").entries().get("a:B");
        assertEquals(new TagOnCreateMembers.RequestTagNames("a:RequestThingTag/", "a:RequestThingTagKeys"),
                entry.requestTagNames());
        assertEquals(TagOnCreateMembers.RequestTagNames.AWS, parse("{\"operations\":{\"a:B\":{\"tagging\":[],"
                + "\"requestTags\":true,\"tags\":[{\"member\":\"Tags{}\"}]}}}").entries().get("a:B").requestTagNames());
    }

    @Test
    void aMalformedHeaderMemberOrKeyNamesFailToLoad() {
        for (String header : List.of("{\"member\":\"Tagging\",\"header\":\"x-amz-tagging\"}",
                "{\"member\":\"Tagging\",\"header\":\"x-amz-tagging\",\"encoding\":\"json\"}",
                "{\"member\":\"Tags[]\",\"header\":\"x-amz-tagging\",\"encoding\":\"query\"}",
                "{\"member\":\"Tagging\",\"header\":\"X Amz\",\"encoding\":\"query\"}",
                "{\"member\":\"Tagging\",\"header\":\"x-amz-tagging\",\"encoding\":\"query\","
                        + "\"when\":{\"is\":\"R\"}}")) {
            assertThrows(IllegalStateException.class, () -> member(header), header);
        }
        // The keys the tags are checked under are a prefix and a key, for an operation whose own action takes them.
        for (String names : List.of("\"requestTags\":true,\"requestTagNames\":{\"tag\":\"a:RequestThingTag\","
                        + "\"keys\":\"a:RequestThingTagKeys\"}",
                "\"requestTags\":true,\"requestTagNames\":{\"tag\":\"a:RequestThingTag/\"}",
                "\"requestTagNames\":{\"tag\":\"a:RequestThingTag/\",\"keys\":\"a:RequestThingTagKeys\"}")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{\"a:B\":{\"tagging\":[\"a:T\"],"
                    + names + ",\"tags\":[{\"member\":\"Tags{}\"}]}}}"), names);
        }
    }

    /**
     * The Service Reference gives {@code sts:TagSession} an AssumeRole's {@code sts:TransitiveTagKeys}, so the table
     * names that key of the request for it, and a malformed list fails to load.
     */
    @Test
    void theKeysOfTheRequestATaggingActionTakesAreRead() throws Exception {
        assertEquals(Map.of("sts:TagSession", List.of("sts:RequestContextProviders", "sts:TransitiveTagKeys")),
                TagOnCreateMembers.of("sts:AssumeRole").sharedKeys());
        assertEquals(Map.of(), TagOnCreateMembers.of("sqs:CreateQueue").sharedKeys());
        Entry parsed = parse("{\"operations\":{\"a:B\":{\"tagging\":[\"a:T\"],\"sharedKeys\":{\"a:T\":[\"a:K\"]},"
                + "\"tags\":[{\"member\":\"Tags{}\"}]}}}").entries().get("a:B");
        assertEquals(Map.of("a:T", List.of("a:K")), parsed.sharedKeys());
        for (String shared : List.of("{}", "[\"a:K\"]", "{\"a:T\":[]}", "{\"a:T\":\"a:K\"}", "{\"a:T\":[\"K\"]}",
                "{\"a:T\":[\"a:K/${TagKey}\"]}", "{\"a:T\":[\"a:K/<key>\"]}")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{\"a:B\":{\"tagging\":[\"a:T\"],"
                    + "\"sharedKeys\":" + shared + ",\"tags\":[{\"member\":\"Tags{}\"}]}}}"), shared);
        }
    }

    @Test
    void aMalformedListOfTagKeysFailsToLoad() {
        // The keys of the tags removed are read for an operation whose own action takes them.
        assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{\"a:B\":{\"tagging\":[],"
                + "\"tagKeys\":[{\"member\":\"TagKeys[]\"}]}}}"));
        for (String list : List.of("{\"member\":\"TagKeys\"}", "{\"member\":\"Tags{}\"}",
                "{\"member\":\"Specs[].TagKeys[]\"}", "{\"member\":\"TagKeys[]\",\"location\":\"header\"}",
                "{\"member\":\"TagKeys[]\",\"query\":\"TagKey{}\"}")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{\"a:B\":{\"tagging\":[],"
                    + "\"requestTags\":true,\"tagKeys\":[" + list + "]}}}"), list);
        }
    }

    @Test
    void aMalformedTableFailsToLoad() {
        assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{}}"));
        assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{\"a:B\":{\"tagging\":[\"a:Tag\"]}}}"));
        // An operation whose tags the table reads names the tagging actions they need, or its own action takes them.
        assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{\"a:B\":{\"tagging\":[],"
                + "\"tags\":[{\"member\":\"Tags{}\"}]}}}"));
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags\"}"));
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags[]\"}"));
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags{}\",\"key\":\"K\",\"value\":\"V\"}"));
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags{}\",\"query\":\"Tag[]\"}"));
        // Tags are one list or map, never a list or map of them.
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags{}[]\",\"key\":\"K\",\"value\":\"V\"}"));
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags[]\",\"key\":\"K\",\"value\":\"V\","
                + "\"query\":\"Tag{}[]\"}"));
        // Request tag keys are key prefixes, for an operation whose own action takes the request's tags.
        for (String keys : List.of("\"requestTagKeys\":[\"a:ThingTag/\"]",
                "\"requestTags\":true,\"requestTagKeys\":[\"a:ThingTag\"]",
                "\"requestTags\":true,\"requestTagKeys\":[]",
                "\"requestTags\":true,\"requestTagKeys\":\"a:ThingTag/\"")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{\"a:B\":{\"tagging\":[\"a:T\"],"
                    + keys + ",\"tags\":[{\"member\":\"Tags{}\"}]}}}"), keys);
        }
        // A key of a namespace for a request's tags is a prefix with the actions of that namespace taking it.
        for (String keyed : List.of("{\"a:req-tag\":[\"a:B\"]}", "{\"a:req-tag/\":[]}", "{\"a:req-tag/\":\"a:B\"}",
                "{\"a:req-tag/\":[\"b:B\"]}", "{\"a:req-tag/\":[1]}")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"requestTagActions\":" + keyed
                    + ",\"operations\":{\"a:B\":{\"tagging\":[\"a:T\"],\"tags\":[{\"member\":\"Tags{}\"}]}}}"), keyed);
        }
        // A resource type belongs to a list of tag specifications, and its namespace's types need ARNs.
        assertThrows(IllegalStateException.class, () -> member("{\"member\":\"Tags[]\",\"key\":\"K\",\"value\":\"V\","
                + "\"resourceType\":\"ResourceType\"}"));
        assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{\"a:B\":{\"tagging\":[\"a:T\"],"
                + "\"tags\":[{\"member\":\"Specs[].Tags[]\",\"key\":\"K\",\"value\":\"V\",\"resourceType\":\"Type\"}]}}}"));
        assertThrows(IllegalStateException.class, () -> parse("{\"resourceArns\":{\"a\":{\"thing\":\"*\"}},"
                + "\"operations\":{\"a:B\":{\"tagging\":[\"a:T\"],\"tags\":[{\"member\":\"Tags{}\"}]}}}"));
    }

    @TestFactory
    Stream<DynamicTest> everyMemberOfTheTableIsReadFromItsBody() {
        return TagOnCreateMembers.table().entries().entrySet().stream()
                .flatMap(operation -> operation.getValue().members().stream()
                        .filter(member -> member.header() == null)
                        .map(member -> DynamicTest.dynamicTest(operation.getKey() + " " + member.path(),
                                () -> assertEquals(expected(operation.getValue(), member),
                                        TagOnCreate.of(operation.getKey(), requestBody(operation.getKey(), member),
                                                operation.getKey().startsWith("cloudfront:"))))));
    }

    /**
     * Each member in a header, as the SDK sends it, and not under another value of the header it is applied under
     * ({@code x-amz-tagging-directive: COPY} for a CopyObject's).
     */
    @TestFactory
    Stream<DynamicTest> everyMemberOfTheTableInAHeaderIsReadFromIt() {
        return TagOnCreateMembers.table().entries().entrySet().stream()
                .flatMap(operation -> operation.getValue().members().stream()
                        .filter(member -> member.header() != null)
                        .map(member -> DynamicTest.dynamicTest(operation.getKey() + " " + member.header(), () -> {
                            ContainerRequestContext ctx = json("");
                            when(ctx.getHeaderString(member.header())).thenReturn("team=blue");
                            if (member.when() != null) {
                                when(ctx.getHeaderString(member.when().header())).thenReturn("other");
                                assertEquals(Optional.empty(), TagOnCreate.of(operation.getKey(), ctx, true));
                                when(ctx.getHeaderString(member.when().header())).thenReturn(member.when().value());
                            }
                            assertEquals(expected(operation.getValue(), member),
                                    TagOnCreate.of(operation.getKey(), ctx, true));
                        })));
    }

    /** Each member a form can carry, as the SDK sends it. */
    @TestFactory
    Stream<DynamicTest> everyMemberOfTheTableAQueryRequestCanCarryIsReadFromItsForm() {
        return TagOnCreateMembers.table().entries().entrySet().stream()
                .flatMap(operation -> operation.getValue().members().stream()
                        .filter(Member::inForm)
                        .map(member -> DynamicTest.dynamicTest(operation.getKey() + " " + member.path(),
                                () -> assertEquals(expected(operation.getValue(), member),
                                        TagOnCreate.of(operation.getKey(), form(formBody(operation.getKey(), member)))))));
    }

    /** Each list of tag keys, as the SDK sends it: in a body or the query string, and in a Query form. */
    @TestFactory
    Stream<DynamicTest> everyListOfTagKeysOfTheTableIsRead() {
        return TagOnCreateMembers.table().entries().entrySet().stream()
                .flatMap(operation -> operation.getValue().tagKeys().stream().map(list -> DynamicTest.dynamicTest(
                        operation.getKey() + " " + list.path(), () -> {
                            Entry entry = operation.getValue();
                            Optional<TagOnCreate.Tagging> expected = Optional.of(new TagOnCreate.Tagging(
                                    actions(entry), List.of(), List.of(), entry.createAction(), entry.requestTags(),
                                    entry.requestTagKeys(), entry.ownTagKeys(), entry.anyResource(), entry.anyTagging(),
                                    List.of(List.of("team", "env")), List.of(), entry.requestTagNames(),
                                    entry.onOperation(), entry.resourceTagsOnCreate(), through(entry)));
                            if (operation.getKey().startsWith("cloudfront:")) {
                                XmlBuilder xml = new XmlBuilder().start("Request");
                                List<Step> steps = PassedRoleMembers.steps(list.path());
                                for (Step step : steps) {
                                    xml.start(step.name());
                                }
                                xml.elem(list.step().key(), "team").elem(list.step().key(), "env");
                                for (Step step : steps.reversed()) {
                                    xml.end(step.name());
                                }
                                ContainerRequestContext ctx = mock(ContainerRequestContext.class);
                                when(ctx.getEntityStream()).thenReturn(new ByteArrayInputStream(
                                        xml.end("Request").build().getBytes(StandardCharsets.UTF_8)));
                                assertEquals(expected, TagOnCreate.of(operation.getKey(), ctx, true));
                                return;
                            }
                            String name = list.step().name();
                            // Each key alone in a structure under the list's key, or the key itself.
                            String team = list.key() == null ? "\"team\"" : "{\"" + list.key() + "\":\"team\"}";
                            String env = list.key() == null ? "\"env\"" : "{\"" + list.key() + "\":\"env\"}";
                            assertEquals(expected, TagOnCreate.of(operation.getKey(), list.inQueryString()
                                    ? query(name, "team", "env") : json("{\"" + name + "\":[" + team + "," + env
                                    + "]}")));
                            String prefix = list.queryStep().name() + "."
                                    + (list.queryStep().key().isEmpty() ? "member" : list.queryStep().key());
                            String field = list.key() == null ? "" : "." + list.key();
                            assertEquals(expected, TagOnCreate.of(operation.getKey(),
                                    form(prefix + ".1" + field + "=team&" + prefix + ".2" + field + "=env")));
                        })));
    }

    @TestFactory
    Stream<DynamicTest> aRequestCarryingNoTagsNeedsNoTaggingAction() {
        return TagOnCreateMembers.table().entries().keySet().stream().map(operation -> DynamicTest.dynamicTest(
                operation, () -> assertEquals(Optional.empty(), TagOnCreate.of(operation, json("{\"Name\":\"n\"}")))));
    }

    private static ContainerRequestContext requestBody(String operation, Member member) {
        if (!operation.startsWith("cloudfront:")) {
            return json(body(member).toString());
        }
        XmlBuilder xml = new XmlBuilder().start("Request");
        for (Step step : member.steps()) {
            xml.start(step.name());
            if (step.into() == Into.LIST) {
                xml.start(step.key());
            }
        }
        xml.elem(member.key(), "team").elem(member.value(), "blue");
        for (Step step : member.steps().reversed()) {
            if (step.into() == Into.LIST) {
                xml.end(step.key());
            }
            xml.end(step.name());
        }
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getMediaType()).thenReturn(MediaType.APPLICATION_XML_TYPE);
        when(ctx.getEntityStream()).thenReturn(new ByteArrayInputStream(
                xml.end("Request").build().getBytes(StandardCharsets.UTF_8)));
        return ctx;
    }

    /**
     * The tag {@code team=blue} at the member, among the sets every tagging action of the entry is checked for, or,
     * for a member AWS checks a tagging action of its own for, apart, for that action alone.
     */
    private static Optional<TagOnCreate.Tagging> expected(Entry entry, Member member) {
        List<TagOnCreate.TagSet> set = List.of(new TagOnCreate.TagSet(member.resourceType() == null ? null : "thing",
                Map.of("team", "blue")));
        List<TagOnCreate.Scoped> scoped = member.tagging().stream().map(action -> new TagOnCreate.Scoped(action, set))
                .toList();
        return Optional.of(new TagOnCreate.Tagging(actions(entry), scoped.isEmpty() ? set : List.of(), List.of(),
                entry.createAction(), entry.requestTags(), entry.requestTagKeys(), entry.ownTagKeys(),
                entry.anyResource(), entry.anyTagging(), List.of(), scoped, entry.requestTagNames(),
                entry.onOperation(), entry.resourceTagsOnCreate(), through(entry)));
    }

    /**
     * The entry's tagging actions, then each it needs as its namespace's tagging operation does, for every API: these
     * requests reach no route, so their API is not known.
     */
    private static List<String> actions(Entry entry) {
        List<String> actions = new ArrayList<>(entry.tagging());
        through(entry).keySet().stream().filter(action -> !actions.contains(action)).forEach(actions::add);
        return actions;
    }

    /** Each action the entry needs as its namespace's tagging operation does, with that operation, for every API. */
    private static Map<String, String> through(Entry entry) {
        Map<String, String> through = new LinkedHashMap<>();
        entry.through().forEach(needed -> through.putIfAbsent(needed.action(), needed.operation()));
        return through;
    }

    /**
     * A body carrying the tag {@code team=blue} at the member, as one element of each list on the way, a tag
     * specification naming the resource type {@code thing}.
     */
    private static JsonNode body(Member member) {
        List<Step> steps = member.steps();
        Step last = steps.getLast();
        JsonNode node = last.into() == Into.MAP
                ? MAPPER.createObjectNode().put("team", "blue")
                : MAPPER.createArrayNode().add(MAPPER.createObjectNode().put(member.key(), "team")
                        .put(member.value(), "blue"));
        for (int i = steps.size() - 1; i >= 0; i--) {
            Step step = steps.get(i);
            if (i < steps.size() - 1 && step.into() == Into.LIST && member.resourceType() != null) {
                ((ObjectNode) node).put(member.resourceType(), "thing");
            }
            JsonNode inner = i == steps.size() - 1 || step.into() == Into.NONE ? node
                    : step.into() == Into.LIST ? MAPPER.createArrayNode().add(node)
                    : MAPPER.createObjectNode().set("any", node);
            ObjectNode outer = MAPPER.createObjectNode();
            outer.set(step.name(), inner);
            node = outer;
        }
        return node;
    }

    /**
     * The form parameters of the tag {@code team=blue} at the member as the SDK sends them: EC2 numbers a list
     * under its name, the Query protocol under the name its shape gives elements, or {@code member}, and a map's
     * entries under {@code entry}, but SQS, whose tags go by {@code Tag.N.Key} and {@code Tag.N.Value}. A tag
     * specification names the resource type {@code thing}.
     */
    private static String formBody(String operation, Member member) {
        boolean ec2 = operation.startsWith("ec2:");
        boolean sqs = operation.startsWith("sqs:");
        List<String> parts = new ArrayList<>();
        String specification = null;
        for (Step step : member.querySteps()) {
            parts.add(step.name());
            if (step.into() == Into.LIST && !ec2) {
                parts.add(step.key().isEmpty() ? "member" : step.key());
            } else if (step.into() == Into.MAP && !sqs) {
                parts.add("entry");
            }
            parts.add("1");
            if (specification == null && member.resourceType() != null) {
                specification = String.join(".", parts) + "." + member.resourceType() + "=thing&";
            }
        }
        String prefix = String.join(".", parts);
        String key = member.key() != null ? member.key() : sqs ? "Key" : "key";
        String value = member.value() != null ? member.value() : sqs ? "Value" : "value";
        return (specification == null ? "" : specification) + prefix + "." + key + "=team&" + prefix + "." + value + "=blue";
    }

    private static Member member(String member) {
        try {
            return parse("{\"resourceArns\":{\"a\":{\"thing\":\"arn:${Partition}:a:${Region}:${Account}:thing/*\"}},"
                    + "\"operations\":{\"a:B\":{\"tagging\":[\"a:TagResource\"],\"tags\":[" + member + "]}}}")
                    .entries().get("a:B").members().get(0);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void aV1CreateNeedsTheActionItsTaggingOperationIsAuthorizedAsForItsApiAlone() {
        assertEquals(List.of(new TagOnCreateMembers.Through("apigateway:PUT", "apigateway:TagResource",
                        List.of("rest-json/2015-07-09"), List.of("apigateway"))),
                TagOnCreateMembers.of("apigateway:CreateStage").through());
        assertEquals(List.of(), TagOnCreateMembers.of("apigateway:CreateApi").through());
    }

    @Test
    void anActionNeededAsTheTaggingOperationNeedsItIsOfTheNamespaceAndNamesItsApisAndClients() throws Exception {
        String base = "{\"operations\":{\"a:B\":{\"tagging\":[],\"requestTags\":true,"
                + "\"tags\":[{\"member\":\"tags{}\"}],\"taggedThrough\":";
        String action = "\"action\":\"a:PUT\",\"operation\":\"a:TagResource\",";
        String needed = "[{" + action + "\"apis\":[\"rest-json/2015-07-09\"],\"endpoints\":[\"a\"]}]";
        assertEquals(List.of(new TagOnCreateMembers.Through("a:PUT", "a:TagResource", List.of("rest-json/2015-07-09"),
                List.of("a"))), parse(base + needed + "}}}").entries().get("a:B").through());
        for (String through : List.of("[]", "{}",
                "[{\"action\":\"b:PUT\",\"operation\":\"a:TagResource\",\"apis\":[\"rest-json/2015-07-09\"],"
                        + "\"endpoints\":[\"a\"]}]",
                "[{\"action\":\"a:PUT\",\"operation\":\"b:TagResource\",\"apis\":[\"rest-json/2015-07-09\"],"
                        + "\"endpoints\":[\"a\"]}]",
                "[{" + action + "\"apis\":[],\"endpoints\":[\"a\"]}]",
                "[{" + action + "\"apis\":[\"2015-07-09\"],\"endpoints\":[\"a\"]}]",
                "[{" + action + "\"apis\":[\"rest-json/2015-07-09\"],\"endpoints\":[]}]",
                "[{" + action + "\"apis\":[\"rest-json/2015-07-09\"],\"endpoints\":[\" \"]}]",
                "[{" + action + "\"apis\":[\"rest-json/2015-07-09\"]}]",
                "[{\"action\":\"a:PUT\",\"operation\":\"a:TagResource\"}]")) {
            assertThrows(IllegalStateException.class, () -> parse(base + through + "}}}"), through);
        }
        assertThrows(IllegalStateException.class, () -> parse(base + needed + ",\"anyTagging\":true}}}"));
    }

    private static TagOnCreateMembers.Table parse(String document) throws Exception {
        return TagOnCreateMembers.parse(new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8)));
    }

    private static ContainerRequestContext json(String body) {
        return request("application/x-amz-json-1.1", body);
    }

    private static ContainerRequestContext form(String body) {
        return MockQueryRequests.postedToRoot(request("application/x-www-form-urlencoded", body));
    }

    /** A request with no body naming {@code values} under {@code parameter} in its query string. */
    private static ContainerRequestContext query(String parameter, String... values) {
        ContainerRequestContext request = request("application/json", "");
        UriInfo uri = mock(UriInfo.class);
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.put(parameter, List.of(values));
        when(uri.getQueryParameters()).thenReturn(parameters);
        when(request.getUriInfo()).thenReturn(uri);
        return request;
    }

    private static ContainerRequestContext request(String mediaType, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMediaType()).thenReturn(MediaType.valueOf(mediaType));
        when(request.getEntityStream()).thenAnswer(invocation -> new ByteArrayInputStream(bytes));
        return request;
    }
}
