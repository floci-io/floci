package io.floci.aws.services.lambda.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TelemetrySubscriptionTest {

    private static final String HTTP = "\"destination\":{\"protocol\":\"HTTP\",\"URI\":\"http://sandbox.localdomain:8080\"}";

    @Test
    void parse_fullRequest_keepsEverySetting() throws Exception {
        TelemetrySubscription subscription = TelemetrySubscription.parse("""
                {"schemaVersion":"2022-12-13","types":["platform","function"],
                 "buffering":{"maxItems":1000,"maxBytes":1048576,"timeoutMs":25},
                 "destination":{"protocol":"HTTP","URI":"http://sandbox:4243/logs?a=b","method":"POST"}}""");

        assertEquals(new TelemetrySubscription("2022-12-13", Set.of("platform", "function"), 1000, 1_048_576, 25,
                4243, "/logs?a=b"), subscription);
        assertTrue(subscription.overHttp());
    }

    @Test
    void parse_withoutBuffering_usesTheDocumentedDefaults() throws Exception {
        TelemetrySubscription subscription = TelemetrySubscription.parse(
                "{\"schemaVersion\":\"2022-07-01\",\"types\":[\"extension\"]," + HTTP + "}");

        assertEquals(10_000, subscription.maxItems());
        assertEquals(262_144, subscription.maxBytes());
        assertEquals(1_000, subscription.timeoutMs());
        assertEquals("/", subscription.path());
    }

    @Test
    void parse_tcpDestination_isValidButNotOverHttp() throws Exception {
        TelemetrySubscription subscription = TelemetrySubscription.parse("""
                {"schemaVersion":"2025-01-29","types":["platform"],
                 "destination":{"protocol":"TCP","port":8080}}""");

        assertFalse(subscription.overHttp());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "65536", "8080.5", "\"8080\"", "99999999999999999999"})
    void parse_tcpPortThatIsNotAPort_isRefused(String port) {
        assertRefused("{\"schemaVersion\":\"2022-07-01\",\"types\":[\"platform\"],"
                + "\"destination\":{\"protocol\":\"TCP\",\"port\":" + port + "}}", "port should be between 1 and 65535");
    }

    @ParameterizedTest
    @CsvSource({
            "maxItems, 999, maxItems should be between 1000 and 10000",
            "maxItems, 10001, maxItems should be between 1000 and 10000",
            "maxBytes, 262143, maxBytes should be between 262144 and 1048576",
            "maxBytes, 1048577, maxBytes should be between 262144 and 1048576",
            "timeoutMs, 24, timeoutMs should be between 25 and 30000",
            "timeoutMs, 30001, timeoutMs should be between 25 and 30000",
            "timeoutMs, 30.5, timeoutMs should be between 25 and 30000",
            "timeoutMs, '\"25\"', timeoutMs should be between 25 and 30000"
    })
    void parse_bufferingOutsideTheLimits_isRefused(String name, String value, String message) {
        assertRefused("{\"schemaVersion\":\"2022-07-01\",\"types\":[\"platform\"],\"buffering\":{\""
                + name + "\":" + value + "}," + HTTP + "}", message);
    }

    @ParameterizedTest
    @CsvSource({
            "http://sandbox.localdomain, URI port is not provided",
            "http://sandbox.localdomain:0, URI port should be between 1 and 65535",
            "http://sandbox.localdomain:70000, URI port should be between 1 and 65535",
            "https://sandbox.localdomain:8080, URI scheme should be http",
            "http://169.254.169.254:80, URI host should be sandbox.localdomain",
            "http://sandbox.localdomain@evil.example:80, URI host should be sandbox.localdomain",
            "http://sandbox.localdomain:8080/a b, URI is not valid"
    })
    void parse_destinationThatIsNotAListenerInTheEnvironment_isRefused(String uri, String message) {
        assertRefused("{\"schemaVersion\":\"2022-07-01\",\"types\":[\"platform\"],"
                + "\"destination\":{\"protocol\":\"HTTP\",\"URI\":\"" + uri + "\"}}", message);
    }

    @Test
    void parse_severalMistakes_namesThemTogether() {
        assertRefused("""
                {"schemaVersion":"2022-07-01","types":[],
                 "destination":{"protocol":"HTTP","URI":"http://sandbox.localdomain"}}""",
                "URI port is not provided; types should not be empty");
    }

    @Test
    void parse_unknownValues_areRefused() {
        assertRefused("{\"schemaVersion\":\"2020-08-15\",\"types\":[\"platform\"]," + HTTP + "}",
                "schemaVersion should be one of 2022-07-01, 2022-12-13, 2025-01-29");
        assertRefused("{\"schemaVersion\":\"2022-07-01\",\"types\":[\"platform\",\"other\"]," + HTTP + "}",
                "types should only contain platform, function, extension");
        assertRefused("{\"schemaVersion\":\"2022-07-01\",\"types\":[\"platform\"],"
                + "\"destination\":{\"protocol\":\"UDP\"}}", "protocol should be HTTP or TCP");
        assertRefused("{\"schemaVersion\":\"2022-07-01\",\"types\":[\"platform\"]}",
                "destination should not be empty");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "null", "[]", "\"text\""})
    void parse_bodyThatIsNoJsonObject_isRefused(String body) {
        assertThrows(TelemetrySubscription.InvalidSubscriptionException.class,
                () -> TelemetrySubscription.parse(body));
    }

    private static void assertRefused(String body, String message) {
        assertEquals(message, assertThrows(TelemetrySubscription.InvalidSubscriptionException.class,
                () -> TelemetrySubscription.parse(body)).getMessage());
    }
}
