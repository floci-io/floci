package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.ses.SesContactService.ContactFilter;
import io.floci.aws.services.ses.SesContactService.TopicFilter;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TopicPreference;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.ses.SesAssertions.assertBadRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The ListContacts {@code AttributeFilter} and {@code AttributesToGet}. The contacts are those real SES
 * was probed with in us-west-2 on 2026-12-25, and every expected answer is what it returned for the same
 * request, unless a comment says otherwise.
 */
class SesContactAttributeFilterServiceTest {

    private static final String REGION = "us-east-1";
    private static final String LIST = "news";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final long JANUARY_2 = 1767312000L;
    private static final String CONDITION = "Condition 1 in filter group 1: ";
    private static final String GROUP_PATH = "Value at 'filter.attributeFilter.filterGroups.1.member.";
    private static final String STRING_PATH = GROUP_PATH + "expressions.1.member.stringExpression.";
    private static final String FAILED = "' failed to satisfy constraint: ";

    private SesContactService service;

    @BeforeEach
    void setUp() {
        service = new SesContactService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                mock(SesConfigurationSetService.class), Clock.systemUTC());
        service.createContactList(LIST, null, List.of(new Topic("t1", "t1", "OPT_IN", null),
                new Topic("t2", "t2", "OPT_OUT", null)), List.of(),
                Map.of("s", "STRING", "n", "NUMBER", "b", "BOOLEAN", "d", "DATE", "address.city", "STRING"), REGION);
        contact("f01", "{\"s\":\"Alpha Beta\",\"n\":10,\"b\":true,\"d\":\"2026-01-02\",\"address\":{\"city\":\"Tokyo\"}}");
        contact("f02", "{\"s\":\"alpha beta\",\"n\":10.5,\"b\":false,\"d\":\"2026-01-02T00:00:00Z\"}");
        contact("f03", "{\"s\":\" Alpha Beta \",\"n\":9007199254740993,\"d\":\"2026-01-02T00:00:00.500Z\"}");
        contact("f04", "{\"s\":null,\"n\":null,\"b\":null,\"d\":null}");
        contact("f05", "{\"s\":\"\",\"n\":9007199254740992,\"d\":\"2026-01-02T00:00:00+09:00\"}");
        contact("f06", "{\"s\":\"日本語テスト\",\"n\":-1,\"d\":\"2026-01-02T00:00:00\"}");
        service.createContact(LIST, "f07@example.com", List.of(new TopicPreference("t1", "OPT_OUT"),
                new TopicPreference("t2", "OPT_IN")), false, null, null, REGION);
        service.createContact(LIST, "f08@example.com", null, true, null, null, REGION);
        service.createContact(LIST, "f09@example.com", null, false, null, "OPT_OUT", REGION);
    }

    @ParameterizedTest
    @MethodSource("conditions")
    void condition_matchesWhatSesMatches(String condition, String expected) {
        assertEquals(expected, names(filter(condition)));
    }

    static Stream<Arguments> conditions() {
        return Stream.of(
                Arguments.of(string("s", "EQUALS", "Alpha Beta"), "f01 f02"),
                Arguments.of(string("s", "NOT_EQUALS", "Alpha Beta"), "f03 f05 f06"),
                Arguments.of(string("s", "CONTAINS", "ALPHA"), "f01 f02 f03"),
                Arguments.of(string("s", "NOT_CONTAINS", "alp"), "f05 f06"),
                Arguments.of(string("s", "CONTAINS", "語テス"), "f06"),
                Arguments.of(string("address.city", "EQUALS", "Tokyo"), "f01"),
                Arguments.of(existence("s", "EXISTS"), "f01 f02 f03 f05 f06"),
                Arguments.of(existence("s", "NOT_EXISTS"), "f04 f07 f08 f09"),
                Arguments.of(number("EQUALS", "\"Values\":[10,-1]"), "f01 f06"),
                Arguments.of(number("NOT_EQUALS", "\"Values\":[10]"), "f02 f03 f05 f06"),
                Arguments.of(number("EQUALS", "\"Values\":[9007199254740993]"), "f03 f05"),
                Arguments.of(number("GREATER_THAN_OR_EQUAL", "\"Value\":10.5"), "f02 f03 f05"),
                Arguments.of(number("LESS_THAN", "\"Value\":10"), "f06"),
                Arguments.of(bool("b", "IS_TRUE"), "f01"),
                Arguments.of(bool("b", "IS_FALSE"), "f02"),
                Arguments.of(date("BEFORE", JANUARY_2 + ""), "f05"),
                Arguments.of(date("BEFORE", JANUARY_2 + ".6"), "f01 f02 f03 f05 f06"),
                Arguments.of(date("AFTER", JANUARY_2 - 1 + ""), "f01 f02 f03 f06"),
                Arguments.of(date("AFTER", JANUARY_2 + ""), ""),
                Arguments.of(date("AFTER", JANUARY_2 + ".4"), "f03"),
                Arguments.of(string("ses:email", "EQUALS", "F01@EXAMPLE.com"), "f01"),
                Arguments.of(string("ses:email", "CONTAINS", "f07", "F08"), "f07 f08"),
                Arguments.of(bool("ses:unsubscribeAll", "IS_TRUE"), "f08"),
                Arguments.of(bool("ses:unsubscribeAll", "IS_FALSE"), "f01 f02 f03 f04 f05 f06 f07 f09"),
                Arguments.of(existence("ses:contactExpiryTime", "EXISTS"), ""),
                Arguments.of(existence("ses:contactExpiryTime", "NOT_EXISTS"),
                        "f01 f02 f03 f04 f05 f06 f07 f08 f09"),
                Arguments.of(string("ses:optedInTopics", "EQUALS", "t1"), "f01 f02 f03 f04 f05 f06"),
                Arguments.of(string("ses:optedInTopics", "EQUALS", "t2"), "f07"),
                Arguments.of(string("ses:optedOutTopics", "EQUALS", "t1"), "f07 f08 f09"),
                Arguments.of(string("ses:optedOutTopics", "EQUALS", "t2"), "f01 f02 f03 f04 f05 f06 f08 f09"),
                // f08 and f09 opted in to nothing, so they do not have the attribute.
                Arguments.of(string("ses:optedInTopics", "NOT_EQUALS", "t1"), "f07"));
    }

    // Not probed one by one: these follow from the rules above.
    @Test
    void valuesOutsideTheRangeOfADoubleAndExtremeDates_doNotFail() {
        contact("z", "{\"d\":\"+999999999-12-31\"}");
        assertEquals("f01 f02 f03 f05 f06", names(filter(number("LESS_THAN", "\"Value\":1e999"))));
        assertEquals("z", names(filter(date("AFTER", "1e15"))));
        assertEquals("", names(filter(date("AFTER", "1e999999"))));
    }

    // Not probed: SES was seen ignoring case, not with these letters.
    @Test
    void sigma_isOneLetterInEveryForm() {
        contact("g1", "{\"s\":\"ΟΔΟΣΑ\"}");
        contact("g2", "{\"s\":\"οδος\"}");

        assertEquals("g1 g2", names(filter(string("s", "CONTAINS", "ΟΔΟΣ"))));
        assertEquals("g1 g2", names(filter(string("s", "CONTAINS", "οδος"))));
        assertEquals("g2", names(filter(string("s", "EQUALS", "ΟΔΟΣ"))));
    }

    @Test
    void logicalOperators_combineExpressionsAndGroups() {
        String alpha = string("s", "EQUALS", "alpha beta");
        String tokyo = string("address.city", "EQUALS", "Tokyo");
        String hasBoolean = existence("b", "EXISTS");
        String osaka = string("address.city", "EQUALS", "no");

        assertEquals("f01", names(filter("AND", group("AND", alpha, tokyo), group("OR", hasBoolean, osaka))));
        assertEquals("f01 f02", names(filter("OR", group("AND", alpha, osaka), group("OR", hasBoolean, osaka))));
    }

    @ParameterizedTest
    @MethodSource("violations")
    void violations_areReportedTogether(String filter, String message) {
        assertBadRequest(message, () -> list(LIST, null, null, parse(filter), null));
    }

    static Stream<Arguments> violations() {
        String x = string("s", "EQUALS", "x");
        return Stream.of(
                Arguments.of("{}", "2 validation errors detected: Value at 'filter.attributeFilter.logicalOperator"
                        + FAILED + "Member must not be null; Value at 'filter.attributeFilter.filterGroups" + FAILED
                        + "Member must not be null"),
                Arguments.of(json("AND"), one("Value at 'filter.attributeFilter.filterGroups" + FAILED
                        + "Member must have length greater than or equal to 1")),
                Arguments.of(json("AND", Collections.nCopies(6, group("AND", x)).toArray(String[]::new)),
                        one("Value at 'filter.attributeFilter.filterGroups" + FAILED
                                + "Member must have length less than or equal to 5")),
                Arguments.of(json("AND", group("AND")), one(GROUP_PATH + "expressions" + FAILED
                        + "Member must have length greater than or equal to 1")),
                Arguments.of(json("AND", group("AND", Collections.nCopies(31, x).toArray(String[]::new))),
                        one(GROUP_PATH + "expressions" + FAILED + "Member must have length less than or equal to 30")),
                Arguments.of(json("and", group("XOR", string("s", "LIKE", "x"))),
                        "3 validation errors detected: Value at 'filter.attributeFilter.logicalOperator" + FAILED
                                + "Member must satisfy enum value set: [OR, AND]; " + GROUP_PATH + "logicalOperator"
                                + FAILED + "Member must satisfy enum value set: [OR, AND]; " + STRING_PATH
                                + "operator" + FAILED + "Member must satisfy enum value set: "
                                + "[NOT_CONTAINS, NOT_EQUALS, CONTAINS, EQUALS]"),
                Arguments.of(json("AND", group("AND", string("s", "EQUALS"))), one(STRING_PATH + "values" + FAILED
                        + "Member must have length greater than or equal to 1")),
                Arguments.of(json("AND", group("AND", string("s", "EQUALS", "", "y".repeat(257)))),
                        one(STRING_PATH + "values" + FAILED + "Member must satisfy constraint: [Member must have "
                                + "length less than or equal to 256, Member must have length greater than or equal "
                                + "to 1]")),
                Arguments.of(json("AND", group("AND", "{\"StringExpression\":{\"AttributeName\":\"s\"}}")),
                        "2 validation errors detected: " + STRING_PATH + "values" + FAILED
                                + "Member must not be null; " + STRING_PATH + "operator" + FAILED
                                + "Member must not be null"),
                Arguments.of(json("AND", group("AND", number("EQUALS", "\"Values\":[1,1,1,1,1,1,1,1,1,1,1]"))),
                        one(GROUP_PATH + "expressions.1.member.numberExpression.values" + FAILED
                                + "Member must have length less than or equal to 10")));
    }

    // SES's answer to a null element was not probed. None of these may fail as an internal error.
    @ParameterizedTest
    @MethodSource("nullElements")
    void nullElements_areBadRequests(String filter) {
        AwsException e = assertThrows(AwsException.class, () -> list(LIST, null, null, parse(filter), null));
        assertEquals("BadRequestException", e.getErrorCode());
    }

    static Stream<String> nullElements() {
        return Stream.of(json("AND", "null"), json("AND", group("AND", "null")),
                json("AND", group("AND", "{\"StringExpression\":{\"AttributeName\":\"s\",\"Operator\":\"EQUALS\","
                        + "\"Values\":[null]}}")),
                json("AND", group("AND", number("EQUALS", "\"Values\":[null]"))),
                json("AND", group("AND", date("AFTER", "null"))),
                json("AND", group("AND", "{\"BooleanExpression\":{\"Operator\":\"IS_TRUE\"}}")));
    }

    @ParameterizedTest
    @MethodSource("refusedConditions")
    void condition_isRefusedWithTheMessageOfSes(String condition, String problem) {
        assertBadRequest(problem, () -> list(LIST, null, null, filter(condition), null));
    }

    static Stream<Arguments> refusedConditions() {
        String oneType = "Each expression must set exactly one expression type.";
        return Stream.of(
                Arguments.of("{}", oneType),
                Arguments.of("{\"StringExpression\":{\"AttributeName\":\"s\",\"Operator\":\"EQUALS\",\"Values\":[\"x\"]},"
                        + "\"ExistenceExpression\":{\"AttributeName\":\"s\",\"Operator\":\"EXISTS\"}}", oneType),
                Arguments.of(number("EQUALS", "\"Value\":1"), CONDITION + "EQUALS requires Values."),
                Arguments.of(number("GREATER_THAN", "\"Values\":[1]"), CONDITION + "GREATER_THAN requires Value."),
                Arguments.of(number("EQUALS", "\"Value\":1,\"Values\":[1]"),
                        CONDITION + "EQUALS does not accept Value."),
                Arguments.of(string("ses:email", "CONTAINS", "F0"),
                        CONDITION + "CONTAINS values must be at least 3 characters."),
                Arguments.of(string("zzz", "EQUALS", "x"),
                        CONDITION + "The attribute is not in the list's attribute schema."),
                Arguments.of(string("n", "EQUALS", "x"),
                        CONDITION + "The attribute has type NUMBER, so it can't be used in a STRING condition."),
                Arguments.of(string("ses:x", "EQUALS", "x"),
                        CONDITION + "The attribute is not a supported SES attribute."),
                Arguments.of(string("ses:unsubscribeAll", "EQUALS", "x"),
                        CONDITION + "The attribute has type BOOLEAN, so it can't be used in a STRING condition."),
                Arguments.of(string("ses:optedInTopics", "CONTAINS", "abc"),
                        CONDITION + "The attribute does not support this operator."),
                Arguments.of(string("ses:optedInTopics", "EQUALS", "nope"),
                        CONDITION + "Values must be names of topics in the list."));
    }

    @Test
    void limitsAcrossGroups_areChecked() {
        String x = string("s", "EQUALS", "x");
        String tenValues = string("s", "CONTAINS", Collections.nCopies(10, "abc").toArray(String[]::new));

        assertBadRequest("The filter can't contain more than 30 conditions across all filter groups.",
                () -> names(filter("AND", group("AND", Collections.nCopies(16, x).toArray(String[]::new)),
                        group("AND", Collections.nCopies(15, x).toArray(String[]::new)))));
        assertBadRequest("The filter can't contain more than 30 CONTAINS and NOT_CONTAINS values on custom "
                        + "attributes across all filter groups.",
                () -> names(filter("AND", group("AND", tenValues, tenValues, tenValues, string("s", "CONTAINS", "abc")))));
    }

    @Test
    void attributeFilter_excludesTheOtherFilters() {
        SesContactAttributeFilter attributes = attributeFilter(json("AND", group("AND", string("s", "EQUALS", "x"))));
        String message = "AttributeFilter can't be combined with FilteredStatus or TopicFilter.";

        assertBadRequest(message, () -> list(LIST, null, null, new ContactFilter("OPT_IN", null, attributes), null));
        assertBadRequest(message, () -> list(LIST, null, null,
                new ContactFilter(null, new TopicFilter("t1", false), attributes), null));
    }

    @Test
    void errors_followTheProbedPrecedence() {
        ContactFilter unknown = filter(string("zzz", "EQUALS", "x"));

        assertBadRequest("The page size must be between 1 and 1000", () -> list(LIST, 0, null, unknown, null));
        assertBadRequest("The page size must be between 1 and 1000",
                () -> list(LIST, 0, null, null, List.of("zzz")));
        assertBadRequest(CONDITION + "The attribute is not in the list's attribute schema.",
                () -> list(LIST, null, "x", unknown, null));
        assertBadRequest("AttributesToGet names attributes that are not in the attribute schema of list news: zzz",
                () -> list(LIST, null, "x", null, List.of("s", "zzz")));
        AwsException missing = assertThrows(AwsException.class, () -> list("ghost", null, null, unknown, null));
        assertEquals("NotFoundException", missing.getErrorCode());
    }

    @Test
    void pages_areBoundToTheAttributeFilterAlone() {
        ContactFilter hasText = filter(existence("s", "EXISTS"));
        PaginatedResult<Contact> first = list(LIST, 2, null, hasText, null).contacts();

        assertEquals("f01 f02", names(first));
        assertEquals("f03 f05 f06", names(list(LIST, 3, first.nextToken(), hasText, List.of("n")).contacts()));
        assertBadRequest("Provided NextToken is invalid",
                () -> list(LIST, 2, first.nextToken(), filter(existence("n", "EXISTS")), null));
        assertBadRequest("Invalid nextToken parameter.", () -> list(LIST, 2, first.nextToken(), null, null));
        String unfiltered = list(LIST, 2, null, null, null).contacts().nextToken();
        assertBadRequest("Provided NextToken is invalid", () -> list(LIST, 2, unfiltered, hasText, null));
    }

    // Not probed: whether SES compares the filter or its JSON.
    @Test
    void pageToken_continuesTheSameFilterWrittenDifferently() {
        ContactFilter filter = filter(number("NOT_EQUALS", "\"Values\":[10]"));
        String token = list(LIST, 2, null, filter, null).contacts().nextToken();
        ContactFilter rewritten = parse("{\"FilterGroups\":[{\"Expressions\":[{\"StringExpression\":null,"
                + "\"NumberExpression\":{\"Values\":[10.0],\"Value\":null,\"Operator\":\"NOT_EQUALS\","
                + "\"AttributeName\":\"n\"}}],\"LogicalOperator\":\"AND\"}],\"LogicalOperator\":\"AND\"}");

        assertEquals("f05 f06", names(list(LIST, 2, token, rewritten, null).contacts()));
        assertBadRequest("Provided NextToken is invalid", () -> list(LIST, 2, token,
                filter(number("NOT_EQUALS", "\"Values\":[11]")), null));
    }

    @Test
    void pageToken_tellsValuesApartFromTheirJoinedText() {
        String token = list(LIST, 1, null, filter(string("s", "NOT_EQUALS", "a, b")), null).contacts().nextToken();

        assertBadRequest("Provided NextToken is invalid", () -> list(LIST, 1, token,
                filter(string("s", "NOT_EQUALS", "a", "b")), null));
    }

    @Test
    void attributesToGet_returnsTheNamedAttributes() {
        assertNull(selected("f01"));
        assertEquals("{\"address\":{\"city\":\"Tokyo\"},\"b\":true,\"d\":\"2026-01-02\",\"n\":10,\"s\":\"Alpha Beta\"}",
                selected("f01", "*"));
        assertEquals("{\"address\":{\"city\":\"Tokyo\"},\"n\":10}", selected("f01", "n", "address.city", "n"));
        assertEquals("{\"n\":9007199254740993}", selected("f03", "n"));
        assertNull(selected("f04", "s"));
        assertNull(selected("f07", "*"));
    }

    @Test
    void attributesToGet_refusesBadNames() {
        assertBadRequest("AttributesToGet can't combine \"*\" with other attribute names.",
                () -> list(LIST, null, null, null, List.of("*", "s")));
        assertBadRequest("AttributesToGet names attributes that are not in the attribute schema of list news: address",
                () -> list(LIST, null, null, null, List.of("address")));
        assertBadRequest(one("Value at 'attributesToGet" + FAILED + "Member must have length less than or equal to 20"),
                () -> list(LIST, null, null, null, Collections.nCopies(21, "s")));
        String name = one("Value at 'attributesToGet" + FAILED + "Member must satisfy constraint: [Member must have "
                + "length less than or equal to 64, Member must have length greater than or equal to 1, Member must "
                + "satisfy regular expression pattern: \\A[^\\p{C}\\p{Z}$]+\\z]");
        assertBadRequest(name, () -> list(LIST, null, null, null, List.of("")));
        // A null name was not probed.
        assertBadRequest(name, () -> list(LIST, null, null, null, Arrays.asList("s", null)));
    }

    @Test
    void withoutASchema_attributesToGetReadsWhateverIsStored() {
        service.updateContactList(LIST, null, null, Map.of(), REGION);
        contact("m0", "abc");
        contact("m1", "[1]");
        contact("m2", "");
        contact("m3", "{\"s\":\"a\",\"s\":\"b\"}");
        contact("m5", "{\"address.city\":\"X\",\"address\":{\"city\":\"Y\",\"k\":1}}");
        contact("m6", "{\"s\":{\"x\":1},\"n\":5}");

        assertNull(selected("m0", "*"));
        assertNull(selected("m1", "*"));
        assertNull(selected("m2", "*"));
        assertEquals("{\"s\":\"b\"}", selected("m3", "*"));
        assertEquals("{\"address.city\":\"X\",\"address\":{\"city\":\"Y\",\"k\":1}}", selected("m5", "*"));
        assertEquals("{\"s\":{\"x\":1},\"n\":5}", selected("m6", "*"));
        assertEquals("{\"address\":{\"city\":\"Y\"}}", selected("m5", "address.city", "s", "nope"));
        assertEquals("{\"address\":{\"city\":\"Y\",\"k\":1}}", selected("m5", "address", "address.city"));
        assertBadRequest("Attribute name \"a..b\" is invalid: EMPTY_SEGMENT. A valid name has no empty segment, so no "
                + "leading, trailing or double '.'.", () -> list(LIST, null, null, null, List.of("a..b")));
        assertBadRequest(CONDITION + "The attribute is not in the list's attribute schema.",
                () -> list(LIST, null, null, filter(string("s", "EQUALS", "x")), null));
    }

    // Probed on 2026-12-28.
    @ParameterizedTest
    @MethodSource("lenientData")
    void lenientData_isReadAsLenientlyAsItWasAccepted(String data, String listed) {
        service.updateContactList(LIST, null, null, Map.of(), REGION);
        contact("m", data);
        assertEquals(listed, selected("m", "*"));
    }

    static Stream<Arguments> lenientData() {
        return Stream.of(
                Arguments.of("{name:'x'}", "{\"name\":\"x\"}"),
                Arguments.of("{name:x}", "{\"name\":\"x\"}"),
                Arguments.of("{a=1;b=2}", "{\"a\":1,\"b\":2}"),
                Arguments.of("[1,]", null),
                Arguments.of("{\"name\":\"x\",b:NaN}", "{\"name\":\"x\",\"b\":\"NaN\"}"),
                Arguments.of("{name:'x',name:'y'}", "{\"name\":\"y\"}"),
                Arguments.of("{name: 1.50, b:TRUE, c:null}", "{\"name\":1.50,\"b\":true,\"c\":null}"),
                Arguments.of("{address:{city:'Y'}}", "{\"address\":{\"city\":\"Y\"}}"),
                Arguments.of("{\"name\":\"x\";\"b\":[1,2,]}", "{\"name\":\"x\",\"b\":[1,2,null]}"),
                Arguments.of("// c\n{\"name\":\"x\"}", "{\"name\":\"x\"}"),
                Arguments.of("{name:01}", "{\"name\":\"01\"}"),
                // Not probed: a number beyond what BigDecimal holds.
                Arguments.of("{name:'x',n:1e99999999999,b:[1e99999999999]}",
                        "{\"name\":\"x\",\"n\":1e99999999999,\"b\":[1e99999999999]}"));
    }

    @Test
    void oversizedNumber_isAbsentToTheFilterAndLeavesTheOtherAttributes() {
        service.updateContactList(LIST, null, null, Map.of(), REGION);
        contact("o1", "{\"name\":\"x\",\"big\":1e99999999999}");
        service.updateContactList(LIST, null, null, Map.of("name", "STRING", "big", "NUMBER"), REGION);

        assertEquals("o1", names(filter(existence("name", "EXISTS"))));
        assertEquals("", names(filter(existence("big", "EXISTS"))));
        assertEquals("", names(filter(condition("Number", "big", "GREATER_THAN", ",\"Value\":1"))));
        assertEquals("{\"name\":\"x\"}", selected("o1", "name"));
        assertEquals("{\"big\":1e99999999999}", selected("o1", "big"));
    }

    @Test
    void lenientData_isMatchedOnceTheSchemaNamesIt() {
        service.updateContactList(LIST, null, null, Map.of(), REGION);
        contact("l1", "{name:'x'}");
        contact("l4", "{name=1;b=2}");
        contact("l9", "{name:'x',name:'y'}");
        contact("le", "{name:01}");
        service.updateContactList(LIST, null, null, Map.of("name", "STRING"), REGION);

        assertEquals("l1 l9 le", names(filter(existence("name", "EXISTS"))));
        assertEquals("l1", names(filter(string("name", "EQUALS", "x"))));
        assertEquals("le", names(filter(string("name", "EQUALS", "1", "01"))));
        assertEquals("{\"name\":1}", selected("l4", "*"));
    }

    @Test
    void dataOlderThanTheSchema_isAbsentWhereItDoesNotFit() {
        service.updateContactList(LIST, null, null, Map.of(), REGION);
        contact("m0", "abc");
        contact("m3", "{\"s\":\"a\",\"s\":\"b\"}");
        contact("m5", "{\"address.city\":\"X\",\"address\":{\"city\":\"Y\",\"k\":1}}");
        contact("m6", "{\"s\":{\"x\":1},\"n\":5}");
        service.updateContactList(LIST, null, null, Map.of("s", "STRING", "n", "NUMBER", "address.city", "STRING"),
                REGION);
        String stale = string("ses:email", "CONTAINS", "m0@", "m3@", "m5@", "m6@");

        assertEquals("m3", names(filter("AND", group("AND", stale, existence("s", "EXISTS")))));
        assertEquals("m0 m5 m6", names(filter("AND", group("AND", stale, existence("s", "NOT_EXISTS")))));
        assertEquals("m6", names(filter("AND", group("AND", stale, existence("n", "EXISTS")))));
        assertEquals("m5", names(filter("AND", group("AND", stale, existence("address.city", "EXISTS")))));
        assertEquals("{\"n\":5,\"s\":{\"x\":1}}", selected("m6", "*"));
        assertEquals("{\"address\":{\"city\":\"Y\"}}", selected("m5", "*"));
    }

    // Not probed: a topic that does not manage subscriptions is left out, as GetContact leaves it out.
    @Test
    void topicWithoutSubscriptionManagement_isNeitherOptedInNorOut() {
        Topic disabled = new Topic("t3", "t3", "OPT_IN", null);
        disabled.setSubscriptionManagement("DISABLED");
        service.updateContactList(LIST, null, List.of(new Topic("t1", "t1", "OPT_IN", null),
                new Topic("t2", "t2", "OPT_OUT", null), disabled), null, REGION);

        assertEquals("", names(filter(string("ses:optedInTopics", "EQUALS", "t3"))));
        assertEquals("", names(filter(string("ses:optedOutTopics", "EQUALS", "t3"))));
    }

    private void contact(String name, String attributesData) {
        service.createContact(LIST, name + "@example.com", null, false, attributesData, null, REGION);
    }

    private SesContactService.ContactPage list(String listName, Integer pageSize, String token, ContactFilter filter,
                                               List<String> attributesToGet) {
        return service.listContacts(listName, REGION, SesListPaging.V2_LIST_CONTACTS, pageSize, token, filter,
                attributesToGet);
    }

    private String names(ContactFilter filter) {
        return names(list(LIST, null, null, filter, null).contacts());
    }

    private static String names(PaginatedResult<Contact> page) {
        return String.join(" ", page.items().stream()
                .map(contact -> contact.getEmailAddress().substring(0, contact.getEmailAddress().indexOf('@')))
                .toList());
    }

    private String selected(String name, String... attributesToGet) {
        List<String> names = List.of(attributesToGet);
        list(LIST, null, null, null, names);
        return SesContactAttributes.select(
                service.getContact(LIST, name + "@example.com", REGION).contact().getAttributesData(), names,
                service.getContactList(LIST, REGION).getAttributesSchema());
    }

    private static String one(String violation) {
        return "1 validation error detected: " + violation;
    }

    private static ContactFilter filter(String condition) {
        return filter("AND", group("AND", condition));
    }

    private static ContactFilter filter(String logicalOperator, String... groups) {
        return parse(json(logicalOperator, groups));
    }

    private static ContactFilter parse(String attributeFilter) {
        return new ContactFilter(null, null, attributeFilter(attributeFilter));
    }

    private static SesContactAttributeFilter attributeFilter(String json) {
        return SesContactAttributeFilter.parse(JSON.readTree(json));
    }

    private static String json(String logicalOperator, String... groups) {
        return "{\"LogicalOperator\":\"" + logicalOperator + "\",\"FilterGroups\":[" + String.join(",", groups) + "]}";
    }

    private static String group(String logicalOperator, String... conditions) {
        return "{\"LogicalOperator\":\"" + logicalOperator + "\",\"Expressions\":[" + String.join(",", conditions)
                + "]}";
    }

    private static String string(String name, String operator, String... values) {
        return condition("String", name, operator, ",\"Values\":" + JSON.writeValueAsString(values));
    }

    private static String number(String operator, String operands) {
        return condition("Number", "n", operator, "," + operands);
    }

    private static String date(String operator, String value) {
        return condition("Date", "d", operator, ",\"Value\":" + value);
    }

    private static String bool(String name, String operator) {
        return condition("Boolean", name, operator, "");
    }

    private static String existence(String name, String operator) {
        return condition("Existence", name, operator, "");
    }

    private static String condition(String type, String name, String operator, String operands) {
        return "{\"" + type + "Expression\":{\"AttributeName\":\"" + name + "\",\"Operator\":\"" + operator + "\""
                + operands + "}}";
    }
}
