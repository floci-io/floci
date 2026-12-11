package io.floci.aws.core.common;

import io.floci.aws.testutil.UrlEncodedTagSets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UrlEncodedTagsTest {

    @Test
    void parseDecodesEachPairInOrderAndKeepsTheKeysCase() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("Team", "one");
        tags.put("team", "a b");
        tags.put("Cost Center", "");
        Map<String, String> parsed = UrlEncodedTags.parse("%54eam=one&&team=a+b&Cost%20Center=");
        assertEquals(tags, parsed);
        assertEquals(List.of("Team", "team", "Cost Center"), List.copyOf(parsed.keySet()));
    }

    @Test
    void parseReadsNothingFromNoValue() {
        assertEquals(Map.of(), UrlEncodedTags.parse(null));
        assertEquals(Map.of(), UrlEncodedTags.parse(""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"team", "=a", "team=a&team=b", "%54eam=a&Team=b", "team=%zz", "%zz=a", "team=%4"})
    void parseRefusesAPairTheHandlerCannotApply(String value) {
        AwsException refused = assertThrows(AwsException.class, () -> UrlEncodedTags.parse(value));
        assertEquals("InvalidArgument", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    /** The same pairs, with S3's limit on an object's tags left to S3's {@code parse}: IoT takes up to 50. */
    @Test
    void pairsReadsMoreTagsThanAnObjectTakesAndParseRefusesThem() {
        String eleven = UrlEncodedTagSets.header(UrlEncodedTagSets.numbered(11));
        assertEquals(11, UrlEncodedTags.pairs(eleven).size());
        assertEquals("BadRequest", assertThrows(AwsException.class, () -> UrlEncodedTags.parse(eleven)).getErrorCode());
        assertEquals(Map.of(), UrlEncodedTags.pairs(null));
        for (String value : List.of("team", "=a", "team=a&team=b", "team=%zz")) {
            assertEquals("InvalidArgument", assertThrows(AwsException.class, () -> UrlEncodedTags.pairs(value))
                    .getErrorCode(), value);
        }
    }

    /** The header as sent, empty too, else the query parameter a presigner hoists it into. */
    @Test
    void headerOrQueryPrefersTheHeaderEvenEmpty() {
        Map<String, List<String>> query = Map.of("x-amz-tagging", List.of("team=query", "team=second"));
        assertEquals("team=header", UrlEncodedTags.headerOrQuery("team=header", query, "x-amz-tagging"));
        assertEquals("", UrlEncodedTags.headerOrQuery("", query, "x-amz-tagging"));
        assertEquals("team=query", UrlEncodedTags.headerOrQuery(null, query, "x-amz-tagging"));
        assertNull(UrlEncodedTags.headerOrQuery(null, Map.of("x-amz-tagging", List.of()), "x-amz-tagging"));
        assertNull(UrlEncodedTags.headerOrQuery(null, null, "x-amz-tagging"));
    }

    @Test
    void parseRefusesMoreThanTenTagsAndMoreThan8Kb() {
        String ten = IntStream.range(0, 10).mapToObj(i -> "k" + i + "=v").collect(Collectors.joining("&"));
        assertEquals(10, UrlEncodedTags.parse(ten).size());
        AwsException tags = assertThrows(AwsException.class, () -> UrlEncodedTags.parse(ten + "&k10=v"));
        assertEquals("BadRequest", tags.getErrorCode());
        AwsException size = assertThrows(AwsException.class, () -> UrlEncodedTags.parse("k=" + "v".repeat(8 * 1024)));
        assertEquals("InvalidArgument", size.getErrorCode());
    }
}
