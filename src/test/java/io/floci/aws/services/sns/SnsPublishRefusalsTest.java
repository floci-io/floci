package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsPublishRefusalsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BASE_URL = "http://localhost:4566";
    private static final String CODE = "ParameterValueInvalid";
    private static final String CHARACTERS =
            "#x9 | #xA | #xD | [#x20-#xD7FF] | [#xE000-#xFFFD] | [#x10000-#x10FFFF]";

    private SnsService snsService;
    private SqsService sqsService;
    private String topicArn;
    private String fifoArn;
    private String contentBasedArn;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        sqsService = SqsServiceFactory.createInMemory(BASE_URL, regionResolver);
        snsService = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                regionResolver, sqsService, null);
        topicArn = createTopic("standard", Map.of());
        fifoArn = createTopic("plain.fifo", Map.of("FifoTopic", "true"));
        contentBasedArn = createTopic("cbd.fifo", Map.of("FifoTopic", "true", "ContentBasedDeduplication", "true"));
    }

    private String createTopic(String name, Map<String, String> attributes) {
        String arn = snsService.createTopic(name, attributes, null, REGION).getTopicArn();
        String queueName = name.replace('.', '-') + "-queue" + (name.endsWith(".fifo") ? ".fifo" : "");
        sqsService.createQueue(queueName, name.endsWith(".fifo") ? Map.of("FifoQueue", "true") : Map.of(), REGION);
        snsService.subscribe(arn, "sqs", "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queueName, REGION,
                Map.of("RawMessageDelivery", "true"));
        return arn;
    }

    private List<Message> delivered(String queueName) {
        return sqsService.receiveMessage(BASE_URL + "/" + ACCOUNT + "/" + queueName, 10, 30, 0, REGION);
    }

    private String publish(String arn, String message, String subject, Map<String, MessageAttributeValue> attributes,
                           String group, String deduplication) {
        return snsService.publish(arn, null, null, message, subject, null, attributes, group, deduplication, REGION);
    }

    private AwsException publishRefused(String message, String subject,
                                        Map<String, MessageAttributeValue> attributes) {
        return assertThrows(AwsException.class, () -> publish(topicArn, message, subject, attributes, null, null));
    }

    private static Map<String, Object> entry(String id, String message) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("Id", id);
        entry.put("Message", message);
        return entry;
    }

    private static Map<String, Object> entry(String id, String message, Map<String, MessageAttributeValue> attrs) {
        Map<String, Object> entry = entry(id, message);
        entry.put("MessageAttributes", attrs);
        return entry;
    }

    private static Map<String, Object> entry(String id, String message, String key, Object value) {
        Map<String, Object> entry = entry(id, message);
        entry.put(key, value);
        return entry;
    }

    private AwsException batchRefused(String arn, List<Map<String, Object>> entries) {
        return assertThrows(AwsException.class, () -> snsService.publishBatch(arn, entries, REGION));
    }

    private static MessageAttributeValue text(String type, String value) {
        return new MessageAttributeValue(value, type);
    }

    private static MessageAttributeValue bytes(String type, byte[] value) {
        return new MessageAttributeValue(value, type);
    }

    private static Map<String, MessageAttributeValue> one(String name, MessageAttributeValue value) {
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        attributes.put(name, value);
        return attributes;
    }

    private static String digits(int count) {
        return "1".repeat(count);
    }

    static Stream<Arguments> refusedAttributes() {
        String lengthName = "Length of message attribute name must be less than 256 bytes.";
        String empty = "must contain non-empty message attribute value for message attribute type";
        return Stream.of(
                Arguments.of("a".repeat(257), text("String", "v"), lengthName),
                Arguments.of(".a", text("String", "v"),
                        "Invalid message attribute name starting with character '.' was found."),
                Arguments.of("a.", text("String", "v"),
                        "Invalid message attribute name ending with character '.' was found."),
                Arguments.of("a b", text("String", "v"),
                        "Invalid non-alphanumeric character '#x20' was found in the message attribute name."
                                + " Can only include alphanumeric characters, hyphens, underscores, or dots."),
                Arguments.of("a#b", text("String", "v"),
                        "Invalid non-alphanumeric character '#x23' was found in the message attribute name."
                                + " Can only include alphanumeric characters, hyphens, underscores, or dots."),
                Arguments.of("a..b", text("String", "v"),
                        "Message attribute name can not have successive '.' character."),
                Arguments.of("aws.foo", text("String", "v"),
                        "Message attribute names starting with 'AWS.' or 'Amazon.' are reserved for use by Amazon."),
                Arguments.of("Amazon.x", text("String", "v"),
                        "Message attribute names starting with 'AWS.' or 'Amazon.' are reserved for use by Amazon."),
                Arguments.of("aws.sns.sms.smstype", text("String", "v"),
                        "Message attribute names starting with 'AWS.' or 'Amazon.' are reserved for use by Amazon."),
                Arguments.of("k", text("", "v"), "The message attribute 'k' must contain non-empty message attribute type."),
                Arguments.of("k", text("S".repeat(257), "v"), "Length of message attribute type must be less than 256 bytes."),
                Arguments.of("k", text("String\u0001", "v"), "Invalid binary character '#x1' was found in the message"
                        + " attribute 'k' type, the set of allowed characters is " + CHARACTERS + "."),
                Arguments.of("k", text("string", "v"), invalidType("k")),
                Arguments.of("k", text("StringX", "v"), invalidType("k")),
                Arguments.of("k", text("String.", "v"), invalidType("k")),
                Arguments.of("k", text("Foo", "v"), invalidType("k")),
                Arguments.of("k", text("String", null), "The message attribute 'k' " + empty + " 'String'."),
                Arguments.of("k", text("String", ""), "The message attribute 'k' " + empty + " 'String'."),
                Arguments.of("k", bytes("Binary", new byte[0]), "The message attribute 'k' " + empty + " 'Binary'."),
                Arguments.of("k", both("String"), "Message attribute name 'k' has multiple values."),
                Arguments.of("k", text("Binary", "v"),
                        "The message attribute 'k' with type 'Binary' must use field 'Binary'."),
                Arguments.of("k", bytes("String", new byte[] {1}),
                        "The message attribute 'k' with type 'String' must use field 'String'."),
                Arguments.of("k", bytes("Number.x", new byte[] {1}),
                        "The message attribute 'k' with type 'Number' must use field 'String'."),
                Arguments.of("k", text("Number", "abc"), "Could not cast message attribute 'k' value to number."),
                Arguments.of("k", text("Number", "1e2147483649"),
                        "Could not cast message attribute 'k' value to number."),
                Arguments.of("k", text("Number", digits(39)), "Message attribute 'k' number value [" + digits(39)
                        + "] must have less than 38 precision digits."),
                Arguments.of("k", text("Number", "1e126"),
                        "Message attribute 'k' number value [1e126] scale must be 10^-128 and 10^126."),
                Arguments.of("k", text("Number", "1e-129"),
                        "Message attribute 'k' number value [1e-129] scale must be 10^-128 and 10^126."),
                Arguments.of("k", text("String", "a\u0001"), "Invalid binary character '#x1' was found in the message"
                        + " attribute 'k' value, the set of allowed characters is " + CHARACTERS + "."),
                Arguments.of("k", text("String", "a\uFFFF"), "Invalid binary character '#xFFFF' was found in the message"
                        + " attribute 'k' value, the set of allowed characters is " + CHARACTERS + "."));
    }

    private static String invalidType(String name) {
        return "The message attribute '" + name + "' has an invalid message attribute type,"
                + " the set of supported type prefixes is Binary, Number, and String.";
    }

    private static MessageAttributeValue both(String type) {
        MessageAttributeValue value = new MessageAttributeValue("v", type);
        value.setBinaryValue(new byte[] {1});
        return value;
    }

    @ParameterizedTest
    @MethodSource("refusedAttributes")
    void publish_refusesAttribute(String name, MessageAttributeValue value, String message) {
        AwsException e = publishRefused("m", null, one(name, value));

        assertEquals(CODE, e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    @ParameterizedTest
    @MethodSource("refusedAttributes")
    void publishBatch_refusesTheWholeRequestForAnAttribute(String name, MessageAttributeValue value, String message) {
        AwsException e = batchRefused(topicArn, List.of(entry("a", "ok"), entry("b", "m", one(name, value))));

        assertEquals(CODE, e.getErrorCode());
        assertEquals(message, e.getMessage());
        assertTrue(delivered("standard-queue").isEmpty());
    }

    static Stream<Arguments> acceptedAttributes() {
        return Stream.of(
                Arguments.of("a".repeat(256), text("String", "v")),
                Arguments.of("a.b-c_d", text("String", "v")),
                Arguments.of("é", text("String", "v")),
                Arguments.of("AWS.SNS.SMS.SMSType", text("String", "Promotional")),
                Arguments.of("AWS.SNS.MOBILE.APNS.PUSH_TYPE", text("String", "alert")),
                Arguments.of("AWS.SNS.MOBILE.WNS.Tag", text("String", "t")),
                Arguments.of("k", text("String..", "v")),
                Arguments.of("k", text("String.a b", "v")),
                Arguments.of("k", bytes("Binary.png", new byte[] {1})),
                Arguments.of("k", text("Number.int", "1e125")),
                Arguments.of("k", text("Number", "1e-128")),
                Arguments.of("k", text("Number", "15e-129")),
                Arguments.of("k", text("Number", digits(38))),
                Arguments.of("k", text("String", "tab\tnew\nline\r")));
    }

    @ParameterizedTest
    @MethodSource("acceptedAttributes")
    void publish_acceptsAttribute(String name, MessageAttributeValue value) {
        assertDoesNotThrow(() -> publish(topicArn, "m", null, one(name, value), null, null));
        assertDoesNotThrow(() -> snsService.publishBatch(topicArn, List.of(entry("a", "m", one(name, value))), REGION));
    }

    @Test
    void publish_surrogateInAnAttributeValue_isRefusedWhateverTheType() {
        for (String type : List.of("String", "Number", "Binary")) {
            AwsException e = publishRefused("m", null, one("k", text(type, "😀")));

            assertEquals("InvalidParameter", e.getErrorCode());
            assertEquals("Invalid parameter: Invalid attribute value was passed in for message attribute k",
                    e.getMessage());
        }
        AwsException batch = batchRefused(topicArn, List.of(entry("a", "m", one("k", text("String", "😀")))));
        assertEquals("Invalid parameter: Invalid attribute value was passed in for message attribute k",
                batch.getMessage());
    }

    @Test
    void publish_surrogateIsReportedBeforeTheTopicLookup() {
        AwsException e = assertThrows(AwsException.class, () -> publish(
                topicArn + "-missing", "m", null, one("k", text("String", "😀")), null, null));

        assertEquals("InvalidParameter", e.getErrorCode());
    }

    @Test
    void publish_emptyAttributeName_isMalformedInput() {
        AwsException e = publishRefused("m", null, one("", text("String", "v")));

        assertEquals("MalformedInput", e.getErrorCode());
        assertEquals("End of list found where not expected", e.getMessage());
    }

    @Test
    void publish_missingMembers_areListedWithAtMostTen() {
        Map<String, MessageAttributeValue> attributes = new LinkedHashMap<>();
        for (int i = 1; i <= 11; i++) {
            attributes.put("k" + i, new MessageAttributeValue("v", null));
        }

        AwsException e = publishRefused(null, null, attributes);

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().startsWith("10 validation errors detected: Value null at"
                + " 'messageAttributes.k1.member.dataType' failed to satisfy constraint: Member must not be null; "));
        assertTrue(e.getMessage().endsWith("'messageAttributes.k10.member.dataType' failed to satisfy constraint:"
                + " Member must not be null"));
    }

    @Test
    void publish_missingMessage_isAValidationError() {
        AwsException e = publishRefused(null, null, null);

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'message' failed to satisfy constraint:"
                + " Member must not be null", e.getMessage());
    }

    @Test
    void publish_missingDataTypeIsListedBeforeTheMessage() {
        AwsException e = publishRefused(null, null, one("k", new MessageAttributeValue("v", null)));

        assertEquals("2 validation errors detected: Value null at 'messageAttributes.k.member.dataType' failed to"
                + " satisfy constraint: Member must not be null; Value null at 'message' failed to satisfy"
                + " constraint: Member must not be null", e.getMessage());
    }

    @Test
    void publish_emptyMessageIsRefusedAndABlankOneIsNot() {
        AwsException e = publishRefused("", null, null);

        assertEquals("InvalidParameter", e.getErrorCode());
        assertEquals("Invalid parameter: Empty message", e.getMessage());
        assertDoesNotThrow(() -> publish(topicArn, "   ", null, null, null, null));
    }

    static Stream<Arguments> refusedSubjects() {
        return Stream.of(
                Arguments.of(""), Arguments.of("   "), Arguments.of("a".repeat(101)), Arguments.of("a\nb"),
                Arguments.of("a\u0001b"), Arguments.of("a\u007Fb"), Arguments.of("\n"));
    }

    @ParameterizedTest
    @MethodSource("refusedSubjects")
    void publish_refusesSubject(String subject) {
        AwsException e = publishRefused("m", subject, null);

        assertEquals("InvalidParameter", e.getErrorCode());
        assertEquals("Invalid parameter: Subject", e.getMessage());
        AwsException batch = batchRefusedEntry(entry("a", "m", "Subject", subject));
        assertEquals("Invalid parameter: Subject", batch.getMessage());
    }

    private AwsException batchRefusedEntry(Map<String, Object> entry) {
        return batchRefused(fifoArn, List.of(entry));
    }

    @ParameterizedTest
    @MethodSource("acceptedSubjects")
    void publish_acceptsSubject(String subject) {
        assertDoesNotThrow(() -> publish(topicArn, "m", subject, null, null, null));
    }

    static Stream<Arguments> acceptedSubjects() {
        return Stream.of(Arguments.of("a".repeat(100)), Arguments.of("a\tb"), Arguments.of("\u0085"),
                Arguments.of("\u3000"), Arguments.of((String) null));
    }

    static Stream<Arguments> refusedGroupsAndDeduplication() {
        String standardDedup = "Invalid parameter: MessageDeduplicationId Reason: The request includes"
                + " MessageDeduplicationId parameter that is not valid for this topic type";
        String group = pattern("MessageGroupId");
        String dedup = pattern("MessageDeduplicationId");
        String required = "Invalid parameter: The MessageGroupId parameter is required for FIFO topics";
        String neither = "Invalid parameter: The topic should either have ContentBasedDeduplication enabled or"
                + " MessageDeduplicationId provided explicitly";
        return Stream.of(
                Arguments.of("standard", null, "d", standardDedup),
                Arguments.of("standard", null, "", standardDedup),
                Arguments.of("standard", "", null, group),
                Arguments.of("standard", "g".repeat(129), null, group),
                Arguments.of("standard", "a b", null, group),
                Arguments.of("standard", "g", "d", standardDedup),
                Arguments.of("plain", null, "d", required),
                Arguments.of("plain", "", "d", required),
                Arguments.of("plain", "g", "", dedup),
                Arguments.of("plain", "g", "d".repeat(129), dedup),
                Arguments.of("plain", "g", "a b", dedup),
                Arguments.of("plain", "g".repeat(129), "d", group),
                Arguments.of("plain", "a b", "d", group),
                Arguments.of("plain", "a b", "a b", dedup),
                Arguments.of("plain", "g", null, neither),
                Arguments.of("cbd", "g".repeat(129), "", group),
                Arguments.of("cbd", "g", "a b", dedup));
    }

    private static String pattern(String name) {
        return "Invalid parameter: The " + name + " parameter can only include alphanumeric and punctuation"
                + " characters. 1 to 128 in length";
    }

    private String arnOf(String kind) {
        return switch (kind) {
            case "standard" -> topicArn;
            case "plain" -> fifoArn;
            default -> contentBasedArn;
        };
    }

    @ParameterizedTest
    @MethodSource("refusedGroupsAndDeduplication")
    void publish_refusesGroupAndDeduplication(String kind, String group, String deduplication, String message) {
        AwsException e = assertThrows(AwsException.class,
                () -> publish(arnOf(kind), "m", null, null, group, deduplication));

        assertEquals("InvalidParameter", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    static Stream<Arguments> refusedOnFifoTopics() {
        return refusedGroupsAndDeduplication().filter(arguments -> !"standard".equals(arguments.get()[0]));
    }

    @ParameterizedTest
    @MethodSource("refusedOnFifoTopics")
    void publishBatch_onAFifoTopicRefusesTheWholeRequest(String kind, String group, String deduplication,
                                                         String message) {
        Map<String, Object> bad = entry("b", "m");
        bad.put("MessageGroupId", group);
        bad.put("MessageDeduplicationId", deduplication);
        Map<String, Object> good = entry("a", "ok");
        good.put("MessageGroupId", "g");
        good.put("MessageDeduplicationId", "d");

        AwsException e = batchRefused(arnOf(kind), List.of(good, bad));

        assertEquals(message, e.getMessage());
        assertTrue(delivered(kind.equals("plain") ? "plain-fifo-queue.fifo" : "cbd-fifo-queue.fifo").isEmpty());
    }

    @Test
    void publishBatch_onAStandardTopicFailsOnlyTheRefusedEntry() {
        Map<String, Object> bad = entry("b", "m");
        bad.put("MessageDeduplicationId", "d");

        SnsService.BatchPublishResult result = snsService.publishBatch(topicArn,
                List.of(entry("a", "first"), bad, entry("c", ""), entry("d", "last")), REGION);

        assertEquals(2, result.successful().size());
        assertEquals(2, result.failed().size());
        assertEquals("b", result.failed().get(0)[0]);
        assertEquals("InvalidParameter", result.failed().get(0)[1]);
        assertEquals("true", result.failed().get(0)[3]);
        assertEquals("Invalid parameter: Empty message", result.failed().get(1)[2]);
        assertEquals(2, delivered("standard-queue").size());
    }

    @Test
    void publish_groupAndDeduplicationAtTheirLimitsAreAccepted() {
        assertDoesNotThrow(() -> publish(fifoArn, "m", null, null, "g".repeat(128), "d".repeat(128)));
        assertDoesNotThrow(() -> publish(topicArn, "m", null, null, "g".repeat(128), null));
    }

    @Test
    void publish_emptyDeduplicationIdOnAContentBasedTopicUsesTheContentHash() {
        publish(contentBasedArn, "same", null, null, "g", "");
        publish(contentBasedArn, "same", null, null, "g", null);

        assertEquals(1, delivered("cbd-fifo-queue.fifo").size());
    }

    @Test
    void publish_attributeErrorComesBeforeTheSubjectAndTheSizeIsLast() {
        AwsException e = publishRefused("m", "", one("k", text("String", "")));
        assertEquals(CODE, e.getErrorCode());

        AwsException tooLong = publishRefused("m".repeat(262_145), null, null);
        assertEquals("Invalid parameter: Message too long", tooLong.getMessage());

        AwsException subject = publishRefused("m".repeat(262_145), "", null);
        assertEquals("Invalid parameter: Subject", subject.getMessage());

        AwsException attribute = publishRefused("m".repeat(262_145), null, one("k", text("String", "")));
        assertEquals(CODE, attribute.getErrorCode());
    }

    @Test
    void publish_emptyMessageComesBeforeTheSubject() {
        AwsException e = publishRefused("", "", null);

        assertEquals("Invalid parameter: Empty message", e.getMessage());
    }

    @Test
    void publish_messageStructureComesBeforeGroupAndDeduplication() {
        AwsException e = assertThrows(AwsException.class, () -> snsService.publish(
                fifoArn, null, null, "{}", null, "json", null, null, null, REGION));

        assertEquals("Invalid parameter: Message Structure - No default entry in JSON message body", e.getMessage());
    }

    @Test
    void publish_toAPhoneNumber_appliesTheContentChecks() {
        AwsException e = assertThrows(AwsException.class, () -> snsService.publish(
                null, null, "+15555550100", "", null, null, null, null, null, REGION));

        assertEquals("Invalid parameter: Empty message", e.getMessage());
        AwsException subject = assertThrows(AwsException.class, () -> snsService.publish(
                null, null, "+15555550100", "m", "", null, null, null, null, REGION));
        assertEquals("Invalid parameter: Subject", subject.getMessage());
    }

    @Test
    void publish_withoutADestination_keepsItsError() {
        AwsException e = assertThrows(AwsException.class, () -> snsService.publish(
                null, null, null, null, null, null, null, null, null, REGION));

        assertEquals("TopicArn or TargetArn is required.", e.getMessage());
    }

    @Test
    void publishBatch_withoutEntries_isAMissingMember() {
        AwsException e = batchRefused(topicArn, null);

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("1 validation error detected: Value null at 'publishBatchRequestEntries' failed to satisfy"
                + " constraint: Member must not be null", e.getMessage());
    }

    @Test
    void publishBatch_missingMembersAreNumberedByPosition() {
        Map<String, Object> noId = new LinkedHashMap<>();
        noId.put("Message", "m");
        Map<String, Object> noMessage = new LinkedHashMap<>();
        noMessage.put("Id", "b");
        noMessage.put("MessageAttributes", one("k", new MessageAttributeValue("v", null)));

        AwsException e = batchRefused(topicArn, List.of(noId, noMessage));

        assertEquals("3 validation errors detected: Value null at 'publishBatchRequestEntries.1.member.id' failed"
                + " to satisfy constraint: Member must not be null; Value null at"
                + " 'publishBatchRequestEntries.2.member.messageAttributes.k.member.dataType' failed to satisfy"
                + " constraint: Member must not be null; Value null at 'publishBatchRequestEntries.2.member.message'"
                + " failed to satisfy constraint: Member must not be null", e.getMessage());
    }

    @Test
    void publishBatch_emptyAttributeName_isMalformedInput() {
        AwsException e = batchRefused(topicArn, List.of(entry("a", "m", one("", text("String", "v")))));

        assertEquals("MalformedInput", e.getErrorCode());
    }

    @Test
    void publishBatch_emptyList_isAnEmptyBatchRequest() {
        AwsException e = batchRefused(topicArn, List.of());

        assertEquals("EmptyBatchRequest", e.getErrorCode());
        assertEquals("The batch request doesn't contain any entries.", e.getMessage());
    }

    @Test
    void publishBatch_tenEntriesAreAcceptedAndElevenAreNot() {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            entries.add(entry("e" + i, "m"));
        }
        assertEquals(10, snsService.publishBatch(topicArn, entries, REGION).successful().size());

        entries.add(entry("e10", "m"));
        AwsException e = batchRefused(topicArn, entries);

        assertEquals("TooManyEntriesInBatchRequest", e.getErrorCode());
        assertEquals("The batch request contains more entries than permissible.", e.getMessage());
    }

    @Test
    void publishBatch_equalIdsComeBeforeTheIdFormat() {
        AwsException e = batchRefused(topicArn, List.of(entry("a b", "m"), entry("a b", "m")));

        assertEquals("BatchEntryIdsNotDistinct", e.getErrorCode());
        assertEquals("Two or more batch entries in the request have the same Id.", e.getMessage());
    }

    static Stream<Arguments> refusedIds() {
        String tooLong = "The Id of a batch entry in the batch request is too long: ";
        String impermissible = "The Id of a batch entry in the batch request contains an impermissible character: ";
        return Stream.of(
                Arguments.of("a".repeat(81), tooLong + "a".repeat(81)),
                Arguments.of("", impermissible),
                Arguments.of("a\n", impermissible + "a\n"),
                Arguments.of("a b", impermissible + "a b"),
                Arguments.of("a.b", impermissible + "a.b"),
                Arguments.of("é", impermissible + "é"));
    }

    @ParameterizedTest
    @MethodSource("refusedIds")
    void publishBatch_refusesId(String id, String message) {
        AwsException e = batchRefused(topicArn, List.of(entry(id, "m")));

        assertEquals("InvalidBatchEntryId", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    @Test
    void publishBatch_idOfEightyCharactersIsAccepted() {
        assertEquals(1, snsService.publishBatch(topicArn, List.of(entry("a".repeat(79) + "-", "m")), REGION)
                .successful().size());
        assertEquals(1, snsService.publishBatch(topicArn, List.of(entry("A_z-9", "m")), REGION)
                .successful().size());
    }

    @Test
    void publishBatch_sizeComesBeforeAttributesAndAttributesBeforeEntryChecks() {
        List<Map<String, Object>> oversize = List.of(entry("a", "m".repeat(262_145), one("k", text("String", ""))));
        assertEquals("BatchRequestTooLong", batchRefused(topicArn, oversize).getErrorCode());

        Map<String, Object> badSubject = entry("a", "m", "Subject", "");
        Map<String, Object> badAttribute = entry("b", "m", one("k", text("String", "")));
        assertEquals(CODE, batchRefused(topicArn, List.of(badSubject, badAttribute)).getErrorCode());
    }

    @Test
    void publishBatch_idFormatComesBeforeTheSize() {
        AwsException e = batchRefused(topicArn, List.of(entry("a b", "m".repeat(262_145))));

        assertEquals("InvalidBatchEntryId", e.getErrorCode());
    }

    @Test
    void publishBatch_aRefusedEntryOnAFifoTopicDeliversNothing() {
        Map<String, Object> good = entry("a", "ok");
        good.put("MessageGroupId", "g");
        good.put("MessageDeduplicationId", "d");
        Map<String, Object> bad = entry("b", "");
        bad.put("MessageGroupId", "g");
        bad.put("MessageDeduplicationId", "e");

        AwsException e = batchRefused(fifoArn, List.of(good, bad));

        assertEquals("Invalid parameter: Empty message", e.getMessage());
        assertTrue(delivered("plain-fifo-queue.fifo").isEmpty());
    }
}
