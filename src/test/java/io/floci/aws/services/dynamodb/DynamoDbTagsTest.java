package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DynamoDbTagsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ARN = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/Users";
    private static final String ABSENT_ARN = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/Absent";
    private static final String COUNT = "Number of Tags exceed the current limit for the provided ResourceArn";
    private static final String NO_TAGS = "Atleast one Tag needs to be provided as Input.";
    private static final String NO_KEYS = "Atleast one Tag Key needs to be provided as Input.";
    private static final String NOT_FOUND = "Requested resource not found: ResourceArn: " + ABSENT_ARN + " not found";
    private static final String SUPPLEMENTARY_LETTER = new String(Character.toChars(0x1D400));
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, TableDefinition> tableStore = new InMemoryStorage<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(MAPPER, tableStore,
                DynamoDbStreamService.Settings.DEFAULTS, new MutableClock());
        DynamoDbService service = new DynamoDbService(tableStore, null, new RegionResolver(REGION, ACCOUNT),
                streams, null);
        handler = new NativeDynamoDbJsonHandler(service, streams, null, MAPPER);
        service.createTable("Users", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), 5L, 5L, REGION);
    }

    private static String quote(String text) {
        return MAPPER.writeValueAsString(text);
    }

    private static String tag(String key, String value) {
        return "{\"Key\":" + quote(key) + ",\"Value\":" + quote(value) + "}";
    }

    private static String tag(String key) {
        return tag(key, "v");
    }

    private static String list(String... members) {
        return "[" + String.join(",", members) + "]";
    }

    private static String plus(String listJson, String... members) {
        return listJson.substring(0, listJson.length() - 1) + "," + String.join(",", members) + "]";
    }

    private static String tags(int count) {
        return list(IntStream.range(0, count).mapToObj(i -> tag("k" + i)).toArray(String[]::new));
    }

    private static String sizedKey(int index, int length) {
        return String.format("%03d", index) + "a".repeat(length - 3);
    }

    private static String sized(int count, int keyLength, String value) {
        return list(IntStream.range(0, count).mapToObj(i -> tag(sizedKey(i, keyLength), value))
                .toArray(String[]::new));
    }

    private static String bulky(int count) {
        return sized(count, 128, "v".repeat(256));
    }

    private static String tooLarge(long size) {
        return "Tag set size " + size + " bytes is above max size limit of 10240 bytes";
    }

    private static String keys(String... keys) {
        return list(Stream.of(keys).map(DynamoDbTagsTest::quote).toArray(String[]::new));
    }

    private static String keys(int count) {
        return keys(IntStream.range(0, count).mapToObj(i -> "k" + i).toArray(String[]::new));
    }

    private static ObjectNode request(String arn, String member, String json) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        if (json != null) {
            request.set(member, MAPPER.readTree(json));
        }
        return request;
    }

    private JsonNode call(String operation, ObjectNode request) throws Exception {
        Response response = handler.handle(operation, request, REGION);
        assertEquals(200, response.getStatus());
        return MAPPER.convertValue(response.getEntity(), JsonNode.class);
    }

    private AwsException failure(String operation, ObjectNode request) {
        return assertThrows(AwsException.class, () -> handler.handle(operation, request, REGION));
    }

    private void tagResource(String tagsJson) throws Exception {
        call("TagResource", request(ARN, "Tags", tagsJson));
    }

    private Map<String, String> held(String arn) throws Exception {
        Map<String, String> held = new LinkedHashMap<>();
        call("ListTagsOfResource", MAPPER.createObjectNode().put("ResourceArn", arn)).path("Tags")
                .forEach(tag -> held.put(tag.path("Key").asString(), tag.path("Value").asString()));
        return held;
    }

    private Map<String, String> held() throws Exception {
        return held(ARN);
    }

    private void assertRefused(String operation, ObjectNode request, String message) {
        AwsException e = failure(operation, request);
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    private void assertTagRefused(String arn, String tagsJson, String message) {
        assertRefused("TagResource", request(arn, "Tags", tagsJson), message);
    }

    private void assertUntagRefused(String arn, String keysJson, String message) {
        assertRefused("UntagResource", request(arn, "TagKeys", keysJson), message);
    }

    private static String invalidKey(String key) {
        return "The Tag Key provided is invalid, Key: " + key;
    }

    private static String invalidValue(String value) {
        return "The Tag Value provided is invalid, Value: " + value;
    }

    private static String reserved(String key) {
        return "Tag Key cannot be prefixed with aws:, Key: " + key;
    }

    private static String duplicate(String key) {
        return "Duplicate Tag Keys provided as input: Duplicate Tag Key found " + key;
    }

    private static String untagDuplicate(String key) {
        return "Duplicate Tag Keys provided as input: Duplicate Tag Key found, Key: " + key;
    }

    @ParameterizedTest
    @MethodSource("refusedTags")
    void tagResource_refusedTags_applyNothing(String tagsJson, String message) throws Exception {
        assertTagRefused(ARN, tagsJson, message);
        assertEquals(Map.of(), held());
    }

    static Stream<Arguments> refusedTags() {
        String longValue = "a".repeat(257);
        return Stream.of(
                Arguments.of(list(tag("dup", "first"), tag("dup", "second")), duplicate("dup")),
                Arguments.of(plus(tags(50), tag("k0")), duplicate("k0")),
                Arguments.of(tags(51), COUNT),
                Arguments.of(plus(tags(50), tag("aws:r")), reserved("aws:r")),
                Arguments.of(list(tag("aws:r", longValue)), reserved("aws:r")),
                Arguments.of(list(tag("aws:#")), invalidKey("aws:#")),
                Arguments.of(list(tag("d", "1"), tag("d", longValue)), invalidValue(longValue)),
                Arguments.of(list(tag(""), tag("aws:r")), invalidKey("")),
                Arguments.of(list(tag("aws:r"), tag("")), reserved("aws:r")),
                Arguments.of(list(tag("d"), tag("d"), tag("")), duplicate("d")),
                Arguments.of(list("null", tag("aws:r")), "Tag cannot be null"),
                Arguments.of(list(tag("aws:r"), "null"), reserved("aws:r")),
                Arguments.of("[{\"Value\":\"v\"}]", invalidKey("null")),
                Arguments.of("[{\"Key\":null,\"Value\":\"v\"}]", invalidKey("null")),
                Arguments.of("[{\"Key\":\"k\"}]", invalidValue("null")));
    }

    @ParameterizedTest
    @MethodSource("reservedKeys")
    void tagResource_reservedKey_isRefused(String key) {
        assertTagRefused(ARN, list(tag(key)), reserved(key));
    }

    static Stream<String> reservedKeys() {
        return Stream.of("aws:r", "AWS:upper", "Aws:mixed", "aws:");
    }

    @ParameterizedTest
    @MethodSource("invalidKeys")
    void tagResource_invalidKey_isRefused(String key) {
        assertTagRefused(ARN, list(tag(key)), invalidKey(key));
    }

    static Stream<String> invalidKeys() {
        return Stream.of("", "a".repeat(129), "a#b", "a\tb", SUPPLEMENTARY_LETTER.repeat(65));
    }

    @ParameterizedTest
    @MethodSource("invalidValues")
    void tagResource_invalidValue_isRefused(String value) {
        assertTagRefused(ARN, list(tag("k", value)), invalidValue(value));
    }

    static Stream<String> invalidValues() {
        return Stream.of("a".repeat(257), "x#y");
    }

    @ParameterizedTest
    @MethodSource("acceptedTags")
    void tagResource_acceptedTag_isStored(String key, String value) throws Exception {
        tagResource(list(tag(key, value)));
        assertEquals(Map.of(key, value), held());
    }

    static Stream<Arguments> acceptedTags() {
        return Stream.of(
                Arguments.of(" aws:space", "v"),
                Arguments.of("a".repeat(128), "v"),
                Arguments.of(SUPPLEMENTARY_LETTER.repeat(64), "v"),
                Arguments.of("letters\u00e9\u65e5\u672c\u01c5\u02b0", "v"),
                Arguments.of("digits\u0663\u216b\u00b2", "v"),
                Arguments.of("sp ace nb\u00a0sp ide\u3000sp ls\u2028sep", "v"),
                Arguments.of("_.:/=+-@", "_.:/=+-@"),
                Arguments.of("k", ""),
                Arguments.of("k", "a".repeat(256)));
    }

    @Test
    void tagResource_withoutTags_isRefused() {
        assertTagRefused(ARN, null, NO_TAGS);
        assertTagRefused(ARN, "null", NO_TAGS);
        assertTagRefused(ARN, "[]", NO_TAGS);
    }

    @Test
    void tagResource_overTheTableLimit_isRefused() throws Exception {
        tagResource(tags(49));
        assertTagRefused(ARN, list(tag("n1"), tag("n2")), COUNT);
        assertEquals(49, held().size());

        tagResource(list(tag("n1"), tag("k0", "changed")));
        assertEquals(50, held().size());
        assertEquals("changed", held().get("k0"));

        tagResource(list(tag("k1", "changed")));
        assertEquals("changed", held().get("k1"));

        assertTagRefused(ARN, list(tag("n2")), COUNT);
        assertEquals(50, held().size());
    }

    @Test
    void tagResource_absentTable_checksTagsBeforeTheTable() {
        AwsException e = failure("TagResource", request(ABSENT_ARN, "Tags", list(tag("k"))));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(NOT_FOUND, e.getMessage());

        assertTagRefused(ABSENT_ARN, list(tag("d"), tag("d")), duplicate("d"));
        assertTagRefused(ABSENT_ARN, tags(51), COUNT);
        assertTagRefused(ABSENT_ARN, list(tag("aws:r")), reserved("aws:r"));
        assertTagRefused(ABSENT_ARN, list(tag("")), invalidKey(""));
        assertTagRefused(ABSENT_ARN, "[]", NO_TAGS);
    }

    @Test
    void tagResource_tagSetSize_isCheckedAtTenKilobytes() throws Exception {
        assertTagRefused(ARN, bulky(27), tooLarge(10368));
        assertEquals(Map.of(), held());

        assertTagRefused(ARN, plus(bulky(26), tag("z".repeat(128), "v".repeat(129))), tooLarge(10241));
        assertEquals(Map.of(), held());

        tagResource(plus(bulky(26), tag("z".repeat(128), "v".repeat(128))));
        assertEquals(27, held().size());
    }

    @Test
    void tagResource_tagSetSize_countsUtf8Bytes() throws Exception {
        assertTagRefused(ARN, sized(26, 128, "\u00e9".repeat(256)), tooLarge(16640));
        assertTagRefused(ARN, sized(20, 128, SUPPLEMENTARY_LETTER.repeat(128)), tooLarge(12800));
        assertEquals(Map.of(), held());
    }

    @Test
    void tagResource_tagSetSize_isCheckedAfterTheOtherTagChecks() throws Exception {
        assertTagRefused(ARN, bulky(51), COUNT);
        assertTagRefused(ARN, plus(bulky(50), tag(sizedKey(0, 128), "v")), duplicate(sizedKey(0, 128)));
        assertTagRefused(ARN, plus(bulky(50), tag("aws:r")), reserved("aws:r"));
        assertEquals(Map.of(), held());
    }

    @Test
    void tagResource_tagSetSize_isCheckedBeforeTheTable() {
        assertTagRefused(ABSENT_ARN, bulky(27), tooLarge(10368));
    }

    @Test
    void tagResource_tagSetSize_countsTheMergedTagsOnTheTable() throws Exception {
        tagResource(bulky(26));
        tagResource(list(tag(sizedKey(0, 128), "")));
        Map<String, String> before = held();
        assertEquals(26, before.size());

        String added = tag("z".repeat(128), "v".repeat(256));
        assertTagRefused(ARN, list(added, tag("m2", "v".repeat(127))), tooLarge(10241));
        assertEquals(before, held());

        tagResource(list(added, tag("m2", "v".repeat(126))));
        assertEquals(28, held().size());

        String[] tiny = IntStream.range(0, 23).mapToObj(i -> tag(String.format("n%02d", i), ""))
                .toArray(String[]::new);
        assertTagRefused(ARN, list(tiny), COUNT);
        assertTagRefused(ARN, list(tiny[0]), tooLarge(10243));
        assertEquals(28, held().size());
    }

    @Test
    void untagResource_tagSetSize_isNotChecked() throws Exception {
        tagResource(plus(bulky(26), tag("z".repeat(128), "v".repeat(128))));
        call("UntagResource", request(ARN, "TagKeys", keys(sizedKey(0, 128), "never")));
        assertEquals(26, held().size());
    }

    @ParameterizedTest
    @MethodSource("refusedKeys")
    void untagResource_refusedKeys_removeNothing(String keysJson, String message) throws Exception {
        tagResource(list(tag("x")));
        assertUntagRefused(ARN, keysJson, message);
        assertEquals(Map.of("x", "v"), held());
    }

    static Stream<Arguments> refusedKeys() {
        return Stream.of(
                Arguments.of(null, NO_KEYS),
                Arguments.of("null", NO_KEYS),
                Arguments.of("[]", NO_KEYS),
                Arguments.of(keys("x", "x"), untagDuplicate("x")),
                Arguments.of(keys("aws:r"), reserved("aws:r")),
                Arguments.of(keys("AWS:x"), reserved("AWS:x")),
                Arguments.of("[null]", invalidKey("null")),
                Arguments.of(keys("", "aws:r"), invalidKey("")),
                Arguments.of(keys("aws:r", ""), reserved("aws:r")),
                Arguments.of(keys("x", "x", ""), untagDuplicate("x")),
                Arguments.of(keys("", "x", "x"), invalidKey("")),
                Arguments.of(plus(keys(50), quote("k0")), COUNT),
                Arguments.of(plus(keys(50), quote("")), COUNT),
                Arguments.of(plus(keys(50), quote("aws:r")), reserved("aws:r")),
                Arguments.of(plus(keys(50), quote("aws:r"), quote("")), COUNT),
                Arguments.of(keys(52), COUNT));
    }

    @ParameterizedTest
    @MethodSource("invalidKeys")
    void untagResource_invalidKey_isRefused(String key) {
        assertUntagRefused(ARN, keys(key), invalidKey(key));
    }

    @Test
    void untagResource_absentTable_checksKeysBeforeTheTable() {
        AwsException e = failure("UntagResource", request(ABSENT_ARN, "TagKeys", keys(50)));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(NOT_FOUND, e.getMessage());

        assertUntagRefused(ABSENT_ARN, keys("aws:r"), reserved("aws:r"));
    }

    @Test
    void untagResource_removesHeldKeysAndAcceptsOthers() throws Exception {
        tagResource(list(tag("a"), tag("b")));
        call("UntagResource", request(ARN, "TagKeys", keys("a", "never")));
        assertEquals(Map.of("b", "v"), held());
    }

    private static ObjectNode createRequest(String tableName, String tagsJson) {
        ObjectNode request = MAPPER.createObjectNode()
                .put("TableName", tableName)
                .put("BillingMode", "PAY_PER_REQUEST");
        request.set("KeySchema", MAPPER.readTree("[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}]"));
        request.set("AttributeDefinitions", MAPPER.readTree("[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"}]"));
        if (tagsJson != null) {
            request.set("Tags", MAPPER.readTree(tagsJson));
        }
        return request;
    }

    private List<String> tableNames() throws Exception {
        List<String> names = new ArrayList<>();
        call("ListTables", MAPPER.createObjectNode()).path("TableNames").forEach(name -> names.add(name.asString()));
        return names;
    }

    @ParameterizedTest
    @MethodSource("refusedCreateTags")
    void createTable_refusedTags_makeNoTable(String tagsJson, String message) throws Exception {
        assertRefused("CreateTable", createRequest("Fresh", tagsJson), message);
        assertEquals(List.of("Users"), tableNames());
    }

    static Stream<Arguments> refusedCreateTags() {
        return Stream.of(
                Arguments.of(list(tag("dup"), tag("dup")), duplicate("dup")),
                Arguments.of(tags(51), COUNT),
                Arguments.of(list(tag("env"), tag("aws:reserved")), reserved("aws:reserved")),
                Arguments.of(list(tag("")), invalidKey("")));
    }

    @Test
    void createTable_tags_areCheckedAfterTheNameAndPolicy() {
        assertRefused("CreateTable", createRequest("ab", tags(51)), "1 validation error detected: Value 'ab' at "
                + "'tableName' failed to satisfy constraint: Member must have length greater than or equal to 3");

        ObjectNode badPolicy = createRequest("Fresh", tags(51)).put("ResourcePolicy", "{");
        assertRefused("CreateTable", badPolicy,
                "One or more parameter values were invalid: Invalid policy document: This policy contains invalid Json");
    }

    @Test
    void createTable_tags_areCheckedBeforeTheOtherMembers() {
        assertRefused("CreateTable", createRequest("Fresh", tags(51)).put("BillingMode", "X"), COUNT);
        assertRefused("CreateTable", createRequest("Users", tags(51)), COUNT);
    }

    @Test
    void createTable_tagSetSize_isCheckedWithTheCount() throws Exception {
        assertRefused("CreateTable", createRequest("Fresh", bulky(27)), tooLarge(10368));
        assertRefused("CreateTable", createRequest("Fresh", bulky(27)).put("BillingMode", "X"), tooLarge(10368));
        assertRefused("CreateTable", createRequest("Fresh", bulky(51)), COUNT);
        assertRefused("CreateTable", createRequest("Fresh", bulky(27)).put("ResourcePolicy", "{"),
                "One or more parameter values were invalid: Invalid policy document: This policy contains invalid Json");
        assertEquals(List.of("Users"), tableNames());
    }

    @Test
    void createTable_acceptedTags_areStored() throws Exception {
        call("CreateTable", createRequest("Empty", "[]"));
        call("CreateTable", createRequest("Untagged", null));
        call("CreateTable", createRequest("Fifty", tags(50)));

        assertEquals(Map.of(), held(ARN.replace("Users", "Empty")));
        assertEquals(Map.of(), held(ARN.replace("Users", "Untagged")));
        assertEquals(50, held(ARN.replace("Users", "Fifty")).size());
    }
}
