package io.floci.aws.services.cloudwatch.metrics;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromQlParametersTest {

    @Test
    void aTimeIsUnixSecondsWithAFractionOrRfc3339() {
        PromQlParameters parameters = query("start", "1780662000", "end", "1780662000.1234");
        assertEquals(1_780_662_000_000L, parameters.time("start", true));
        assertEquals(1_780_662_000_123L, parameters.time("end", true));
        assertEquals(1_780_688_245_500L, query("start", "2026-06-05T19:37:25.5Z").time("start", true));
        assertNull(query().time("start", false));
    }

    @Test
    void aTimeThatIsNoTimestampOrIsMissingIsBadData() {
        assertBadData(parameters -> parameters.time("start", true), "invalid parameter \"start\": cannot parse "
                + "\"yesterday\" to a valid timestamp", query("start", "yesterday"));
        assertBadData(parameters -> parameters.time("start", true), "cannot parse \"1e400\" to a valid timestamp",
                query("start", "1e400"));
        assertBadData(parameters -> parameters.time("start", true), "cannot parse \"0x10\" to a valid timestamp",
                query("start", "0x10"));
        // A number whose milliseconds no long holds is no timestamp, however short it is written.
        assertBadData(parameters -> parameters.time("start", true),
                "cannot parse \"1e2147483000\" to a valid timestamp", query("start", "1e2147483000"));
        assertBadData(parameters -> parameters.time("start", true),
                "cannot parse \"-9.3e15\" to a valid timestamp", query("start", "-9.3e15"));
        String longDigits = "1".repeat(200_000) + "x";
        assertBadData(parameters -> parameters.time("start", true), "to a valid timestamp",
                query("start", longDigits));
        assertBadData(parameters -> parameters.time("end", true), "missing required parameter \"end\"", query());
    }

    @Test
    void aPostsBodyFieldsComeBeforeItsUrlParameters() {
        MultivaluedMap<String, String> url = new MultivaluedHashMap<>();
        url.add("match[]", "{\"from_url\"}");
        url.add("start", "1");
        String body = "match%5B%5D=%7B%22from_body%22%7D&start=2&limit=&unread=1";

        PromQlParameters parameters = PromQlParameters.of(url, MediaType.APPLICATION_FORM_URLENCODED_TYPE,
                stream(body));

        assertEquals(2_000L, parameters.time("start", true));
        assertEquals(List.of("from_body", "from_url"), parameters.selectors(true, true).stream()
                .map(selector -> selector.matchers().getFirst().value()).toList());
        assertNull(parameters.first("limit"));
        assertNull(parameters.first("unread"));
        // A body of another type, or of none, carries no parameters, as Go's form parser reads only a form.
        assertEquals(1_000L, PromQlParameters.of(url, MediaType.APPLICATION_JSON_TYPE, stream(body))
                .time("start", true));
        assertEquals(1_000L, PromQlParameters.of(url, null, stream(body)).time("start", true));
    }

    @Test
    void aBodyWithAnInvalidEscapeOrOverTenMebibytesIsBadData() {
        PromQlException escape = assertThrows(PromQlException.class, () -> form("start=%zz"));
        assertEquals("error parsing form values: invalid URL escape in \"%zz\"", escape.getMessage());
        String atLimit = "start=1&pad=" + "a".repeat(PromQlParameters.MAX_FORM_BYTES - "start=1&pad=".length());
        assertEquals(1_000L, form(atLimit).time("start", true));
        PromQlException tooLarge = assertThrows(PromQlException.class, () -> form(atLimit + "a"));
        assertEquals(400, tooLarge.status());
        assertEquals("error parsing form values: http: POST too large", tooLarge.getMessage());
    }

    @Test
    void aBodyOfManyFieldsIsReadInOnePass() {
        // Five million fields with no "=": reading each by searching the rest of the body would never finish.
        String fields = "a&".repeat(PromQlParameters.MAX_FORM_BYTES / 2 - 4) + "start=3";
        PromQlParameters parameters = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> form(fields));
        assertEquals(3_000L, parameters.time("start", true));
    }

    @Test
    void selectorsAreRequiredAndMustNameAMetricWhereTheOperationSaysSo() {
        assertBadData(parameters -> parameters.selectors(true, true), "no match[] parameter provided", query());
        assertTrue(query().selectors(false, false).isEmpty());
        assertBadData(parameters -> parameters.selectors(true, true),
                "selectors without a metric-name equal matcher are not supported: \"{job=\\\"api\\\"}\"",
                query("match[]", "{job=\"api\"}"));
        assertEquals(1, query("match[]", "{job=\"api\"}").selectors(false, false).size());
    }

    @Test
    void aStepIsSecondsOrADurationAsPrometheusReadsIt() {
        assertEquals(15_000, query("step", "15").step());
        assertEquals(1_500, query("step", "1.5").step());
        assertEquals(90_000, query("step", "1m30s").step());
        assertEquals(86_400_000 + 1, query("step", "1d1ms").step());
        assertBadData(PromQlParameters::step, "invalid parameter \"step\": cannot parse \"\" to a valid duration",
                query());
        assertBadData(PromQlParameters::step, "invalid parameter \"step\": cannot parse \"1s1m\" to a valid "
                + "duration", query("step", "1s1m"));
        assertBadData(PromQlParameters::step, "invalid parameter \"step\": cannot parse \"1e300\" to a valid "
                + "duration. It overflows int64", query("step", "1e300"));
        assertBadData(PromQlParameters::step, "It overflows int64", query("step", "9223372036.854776"));
        assertEquals(9_223_372_036_853L, query("step", "9223372036.853").step());
        assertBadData(PromQlParameters::step, "invalid parameter \"step\": zero or negative query resolution step "
                + "widths are not accepted. Try a positive integer", query("step", "-1"));
        assertBadData(parameters -> parameters.requiredTime("start"), "invalid parameter \"start\": cannot parse "
                + "\"\" to a valid timestamp", query());
    }

    @Test
    void aRequestCountsTheCharactersOfItsParameters() {
        assertEquals(10, query("match[]", "abc").characters());
        assertEquals(21, query("query", "up", "time", "1780000000").characters());
    }

    @Test
    void aRequestsSelectorsShareOneRegularExpressionBudget() {
        String large = "{\"m\", x=~\"(a{1000}){60}\"}";
        assertEquals(1, query("match[]", large).selectors(true, true).size());
        MultivaluedMap<String, String> two = new MultivaluedHashMap<>();
        two.add("match[]", large);
        two.add("match[]", large);
        assertBadData(parameters -> parameters.selectors(true, true), "may compile to at most 100000 instructions",
                PromQlParameters.of(two));
    }

    @Test
    void aLimitIsFromOneToTheOperationsMaximum() {
        assertNull(query().limit(10_000));
        assertEquals(10_000, query("limit", "10000").limit(10_000));
        assertBadData(parameters -> parameters.limit(10_000), "invalid parameter \"limit\": must be from 1 to 10000",
                query("limit", "0"));
        assertBadData(parameters -> parameters.limit(10_000), "invalid parameter \"limit\": must be from 1 to 10000",
                query("limit", "10001"));
        assertBadData(parameters -> parameters.limit(10_000),
                "invalid parameter \"limit\": cannot parse \"ten\" to a valid integer", query("limit", "ten"));
    }

    private static PromQlParameters form(String body) {
        return PromQlParameters.of(null, MediaType.APPLICATION_FORM_URLENCODED_TYPE, stream(body));
    }

    private static InputStream stream(String body) {
        return new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
    }

    private static PromQlParameters query(String... pairs) {
        MultivaluedMap<String, String> values = new MultivaluedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            values.add(pairs[i], pairs[i + 1]);
        }
        return PromQlParameters.of(values);
    }

    private static void assertBadData(Consumer<PromQlParameters> call, String message, PromQlParameters parameters) {
        PromQlException error = assertThrows(PromQlException.class, () -> call.accept(parameters));
        assertEquals(400, error.status());
        assertEquals("bad_data", error.errorType());
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }
}
