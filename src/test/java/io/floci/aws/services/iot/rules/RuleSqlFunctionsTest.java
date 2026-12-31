package io.floci.aws.services.iot.rules;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The message functions, {@code parse_time}, {@code isNull}, {@code isUndefined}, the {@code IN}
 * operator and array literals, against the tables in the AWS IoT SQL reference.
 */
class RuleSqlFunctionsTest {

    private static final long NOW = 1481825251155L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
    private static final RuleSqlContext MQTT = new RuleSqlContext("a/b", "sensor-7", "123456789012");
    private static final RuleSqlContext HTTP = new RuleSqlContext("a/b", null, "123456789012");

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final RuleSqlEvaluator evaluator = new RuleSqlEvaluator(objectMapper, CLOCK);

    @Test
    void timestampIsTheClockInMillisecondsSinceTheEpoch() {
        assertEquals("{\"ts\":" + NOW + "}", text(evaluate("SELECT timestamp() AS ts FROM 'a/b'", MQTT, "{}")));
    }

    @Test
    void timestampComparesAsANumber() {
        assertTrue(evaluate("SELECT * FROM 'a/b' WHERE timestamp() > 1481825251154", MQTT, "{}").isPresent());
        assertFalse(evaluate("SELECT * FROM 'a/b' WHERE timestamp() > 1481825251155", MQTT, "{}").isPresent());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "yyyy-MM-dd HH:mm:ss   | 2009-02-03 14:05:06",
            "d/M/yy h:mm           | 3/2/09 2:05",
            "HH'h'mm 'o''clock'    | 14h05 o'clock",
            "ss.SSS                | 06.007",
            "ss.SSSSSS             | 06.007000",
            "MMM EEE a             | Feb Tue PM",
            "ddd                   | 003"
    })
    void parseTimePrintsAPayloadTimestampInUtcWithThePattern(String pattern, String expected) throws Exception {
        assertEquals(expected, json(evaluate("SELECT parse_time(\"" + pattern + "\", ts) AS t FROM 'a/b'",
                MQTT, "{\"ts\":1233669906007}")).get("t").stringValue());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "'yyyy-MM-dd HH:mm ZZ', ts, 'America/New_York' | 2016-12-15 13:07 -05:00",
            "f, ts, z                                       | 2016 13:07",
            "'yyyy-MM-dd', 253402300800000                  | 10000-01-01"
    })
    void parseTimePrintsWithThePatternInTheZone(String arguments, String expected) throws Exception {
        assertEquals(expected, json(evaluate("SELECT parse_time(" + arguments + ") AS t FROM 'a/b'", MQTT,
                "{\"f\":\"yyyy HH:mm\",\"ts\":1481825251155,\"z\":\"America/New_York\"}")).get("t").stringValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"'b', ts", "'', ts", "quote, ts", "missing, ts", "'yyyy', ts, 'Nope/Zone'", "'yyyy', missing",
            "'yyyy', 'soon'", "'yyyy', TRUE", "'yyyy', NULL"})
    void parseTimeIsUndefinedForAnInvalidArgument(String arguments) {
        assertEquals("{}", text(evaluate("SELECT parse_time(" + arguments + ") AS t FROM 'a/b'", MQTT,
                "{\"ts\":1481825251155,\"quote\":\"'\"}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1233669906007.0", "1233669906007.7", "1.233669906007e12", "\"1233669906007\""})
    void parseTimeConvertsTheTimestampToWholeMilliseconds(String timestamp) throws Exception {
        assertEquals("05:06.007", json(evaluate("SELECT parse_time('mm:ss.SSS', ts) AS t FROM 'a/b'",
                MQTT, "{\"ts\":" + timestamp + "}")).get("t").stringValue());
    }

    @ParameterizedTest
    @CsvSource({"9223372036854775808, 16:47:04.192", "1e30, 11:01:03.616", "-1e30, 12:58:56.384"})
    void parseTimeWrapsATimestampBeyondALongAsAwsDoes(String timestamp, String expected) throws Exception {
        assertEquals(expected, json(evaluate("SELECT parse_time('HH:mm:ss.SSS', ts) AS t FROM 'a/b'",
                MQTT, "{\"ts\":" + timestamp + "}")).get("t").stringValue());
    }

    @Test
    void newuuidIsAFreshUuidEachTime() throws Exception {
        String first = json(evaluate("SELECT newuuid() AS id FROM 'a/b'", MQTT, "{}")).get("id").stringValue();
        String second = json(evaluate("SELECT newuuid() AS id FROM 'a/b'", MQTT, "{}")).get("id").stringValue();

        assertDoesNotThrow(() -> UUID.fromString(first));
        assertDoesNotThrow(() -> UUID.fromString(second));
        assertNotEquals(first, second);
    }

    @Test
    void accountidIsTheAccountThatOwnsTheRule() {
        assertEquals("{\"account\":\"123456789012\"}",
                text(evaluate("SELECT accountid() AS account FROM 'a/b'", MQTT, "{}")));
        assertTrue(evaluate("SELECT * FROM 'a/b' WHERE accountid() = '123456789012'", HTTP, "{}").isPresent());
    }

    @Test
    void clientidIsTheMqttClientOrNaWhenTheMessageDidNotComeOverMqtt() {
        assertEquals("{\"client\":\"sensor-7\"}", text(evaluate("SELECT clientid() AS client FROM 'a/b'", MQTT, "{}")));
        assertEquals("{\"client\":\"N/A\"}", text(evaluate("SELECT clientid() AS client FROM 'a/b'", HTTP, "{}")));
        assertTrue(evaluate("SELECT * FROM 'a/b' WHERE startswith(clientid(), 'sensor-')", MQTT, "{}").isPresent());
        assertFalse(evaluate("SELECT * FROM 'a/b' WHERE startswith(clientid(), 'sensor-')", HTTP, "{}").isPresent());
    }

    @Test
    void functionsWithoutAnAliasAreWrittenUnderTheirOwnName() throws Exception {
        JsonNode document = json(evaluate(
                "SELECT timestamp(), accountid(), clientid(), isNull(n), isUndefined(missing) FROM 'a/b'",
                MQTT, "{\"n\":null}"));

        assertEquals(NOW, document.get("timestamp").longValue());
        assertEquals("123456789012", document.get("accountid").stringValue());
        assertEquals("sensor-7", document.get("clientid").stringValue());
        assertTrue(document.get("isNull").booleanValue());
        assertTrue(document.get("isUndefined").booleanValue());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "i          | false | false",
            "d          | false | false",
            "b          | false | false",
            "s          | false | false",
            "a          | false | false",
            "o          | false | false",
            "n          | true  | false",
            "missing    | false | true",
            "o.missing  | false | true",
            "s.deeper   | false | true",
            "NULL       | true  | false",
            "5          | false | false",
            "topic(9)   | false | true",
            "topic(1)   | false | false",
            "clientid() | false | false"
    })
    void isNullAndIsUndefinedFollowTheReferenceTables(String argument, boolean isNull, boolean isUndefined) {
        String payload = "{\"i\":1,\"d\":1.5,\"b\":true,\"s\":\"x\",\"a\":[1],\"o\":{},\"n\":null}";

        assertEquals("{\"n\":" + isNull + ",\"u\":" + isUndefined + "}", text(evaluate(
                "SELECT isNull(" + argument + ") AS n, isUndefined(" + argument + ") AS u FROM 'a/b'", MQTT, payload)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "3 IN arr                   | true",
            "4 IN arr                   | false",
            "'three' IN arr             | true",
            "5.7 IN arr                 | true",
            "3.0 IN arr                 | true",
            "NULL IN arr                | true",
            "TRUE IN arr                | false",
            "[1] IN arr                 | true",
            "num IN arr                 | true",
            "three IN arr               | true",
            "s IN arr                   | false",
            "missing IN arr             | false",
            "3 IN s                     | false",
            "3 IN missing               | false",
            "3 IN o                     | false",
            "3 IN [1, 2, 3]             | true",
            "'x' IN ['x', 'y']          | true",
            "'z' IN ['x', 'y']          | false",
            "3 IN []                    | false",
            "s IN [s]                   | true",
            "NOT 3 IN [1]               | true",
            "NOT missing IN [1]         | false",
            "3 IN [1] OR num = 3        | true",
            "num IN arr AND s = 'x'     | true",
            "topic(1) IN ['a', 'x']     | true",
            "'3' IN arr                 | false",
            "3 IN ['3']                 | false"
    })
    void inChecksMembershipOfAnArrayWithTheEqualityRules(String predicate, boolean fires) {
        String payload = "{\"arr\":[1,2,3,\"three\",5.7,null,[1],{\"k\":1}],\"three\":\"three\",\"s\":\"x\",\"num\":3,\"o\":{}}";

        assertEquals(fires, evaluate("SELECT * FROM 'a/b' WHERE " + predicate, MQTT, payload).isPresent());
    }

    @Test
    void anArrayLiteralProjectsAsAnArray() {
        String payload = "{\"lat\":47.606,\"long\":-122.332}";

        assertEquals("{\"lat_long\":[47.606,-122.332]}",
                text(evaluate("SELECT [lat, long] AS lat_long FROM 'a/b'", MQTT, payload)));
        assertEquals("{\"mixed\":[1,\"a\",true,null,\"a\",[2],[]]}",
                text(evaluate("SELECT [1, 'a', TRUE, NULL, topic(1), [2], []] AS mixed FROM 'a/b'", MQTT, payload)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "1 IN list                          | true",
            "2 IN list                          | false",
            "NOT 2 IN list                      | true",
            "pair = [9007199254740993.0]        | true",
            "pair = [9007199254740992]          | false",
            "NOT pair = [9007199254740992]      | true",
            "pair <> [9007199254740992]         | true",
            "obj = obj                          | true",
            "NOT obj = obj                      | false",
            "list = [9007199254740993, 1.0]     | true",
            "list = [9007199254740993, 1.00001] | false",
            "pair = [1, 2]                      | false",
            "pair = 'x'                         | false",
            "small = [0.30000000000000004]      | true",
            "small = [0.3]                      | false"
    })
    void comparesNumbersInsideArraysAndObjectsExactly(String predicate, boolean fires) {
        String payload = "{\"list\":[9007199254740993.0, 1],\"pair\":[9007199254740993.0],"
                + "\"obj\":{\"k\":0.30000000000000004},\"small\":[0.30000000000000004]}";

        assertEquals(fires, evaluate("SELECT * FROM 'a/b' WHERE " + predicate, MQTT, payload).isPresent());
    }

    @Test
    void anArrayLiteralWithAnUndefinedElementIsUndefined() {
        assertEquals("{\"lat\":47.606}",
                text(evaluate("SELECT lat, [lat, missing] AS lat_long FROM 'a/b'", MQTT, "{\"lat\":47.606}")));
        assertFalse(evaluate("SELECT * FROM 'a/b' WHERE 1 IN [1, missing]", MQTT, "{}").isPresent());
    }

    private Optional<byte[]> evaluate(String sql, RuleSqlContext context, String payload) {
        return evaluator.evaluate("test-rule", RuleSqlParser.parse(sql), context, payload.getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode json(Optional<byte[]> result) throws Exception {
        return objectMapper.readTree(text(result));
    }

    private String text(Optional<byte[]> result) {
        assertTrue(result.isPresent(), "Expected the rule to fire");
        return new String(result.get(), StandardCharsets.UTF_8);
    }
}
