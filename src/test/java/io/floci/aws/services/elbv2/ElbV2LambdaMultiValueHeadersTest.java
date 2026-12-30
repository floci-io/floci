package io.floci.aws.services.elbv2;

import io.floci.aws.config.ProxyPeerAddresses;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ElbV2LambdaMultiValueHeadersTest {

    private static final ElbV2ForwardedHeaders FORWARDED = new ElbV2ForwardedHeaders(
            SocketAddress.inetSocketAddress(8080, "12.34.56.78"), false, 80, "remove", false);

    private static Map<String, Object> event(String query, boolean multiValueHeaders) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.method()).thenReturn(HttpMethod.GET);
        when(request.path()).thenReturn("/");
        when(request.query()).thenReturn(query);
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap()
                .add("Cookie", "name1=value1")
                .add("Cookie", "name2=value2")
                .add("Accept", "text/html"));
        return new ElbV2DataPlane(new ConcurrentHashMap<>(), new ProxyPeerAddresses())
                .buildAlbEvent(request, FORWARDED, null, Buffer.buffer(), multiValueHeaders);
    }

    private static Map<String, Object> response() {
        return Map.of(
                "statusCode", 200,
                "headers", Map.of("X-Repeat", "single", "Content-Type", "text/plain"),
                "multiValueHeaders",
                Map.of("X-Repeat", List.of("first", "second"), "Set-Cookie", List.of("a=1", "b=2")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void defaultEventCarriesTheLastValueOfARepeatedName() {
        Map<String, Object> event = event("myKey=val1&myKey=val2&other=1", false);

        assertEquals(Map.of("myKey", "val2", "other", "1"), event.get("queryStringParameters"));
        Map<String, String> headers = (Map<String, String>) event.get("headers");
        assertEquals("name2=value2", headers.get("cookie"));
        assertEquals("text/html", headers.get("accept"));
        assertFalse(event.containsKey("multiValueQueryStringParameters"));
        assertFalse(event.containsKey("multiValueHeaders"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void multiValueEventCarriesEveryValueOfARepeatedName() {
        Map<String, Object> event = event("myKey=val1&myKey=val2&other=1", true);

        assertEquals(Map.of("myKey", List.of("val1", "val2"), "other", List.of("1")),
                event.get("multiValueQueryStringParameters"));
        Map<String, List<String>> headers = (Map<String, List<String>>) event.get("multiValueHeaders");
        assertEquals(List.of("name1=value1", "name2=value2"), headers.get("cookie"));
        assertEquals(List.of("text/html"), headers.get("accept"));
        assertFalse(event.containsKey("queryStringParameters"));
        assertFalse(event.containsKey("headers"));
    }

    @Test
    void eventWithoutAQueryStringKeepsOnlyTheFieldOfItsFormat() {
        Map<String, Object> singleValue = event(null, false);
        Map<String, Object> multiValue = event(null, true);

        assertNull(singleValue.get("queryStringParameters"));
        assertFalse(singleValue.containsKey("multiValueQueryStringParameters"));
        assertNull(multiValue.get("multiValueQueryStringParameters"));
        assertFalse(multiValue.containsKey("queryStringParameters"));
    }

    @Test
    void defaultResponseReadsOnlyTheHeadersField() {
        assertEquals(Map.of("X-Repeat", List.of("single"), "Content-Type", List.of("text/plain")),
                ElbV2DataPlane.lambdaResponseHeaders(response(), false));
    }

    @Test
    void multiValueResponseReadsOnlyTheMultiValueHeadersField() {
        assertEquals(Map.of("X-Repeat", List.of("first", "second"), "Set-Cookie", List.of("a=1", "b=2")),
                ElbV2DataPlane.lambdaResponseHeaders(response(), true));
    }

    @Test
    void responseInTheOtherFormatYieldsNoHeaders() {
        assertEquals(Map.of(), ElbV2DataPlane.lambdaResponseHeaders(
                Map.of("multiValueHeaders", Map.of("Set-Cookie", List.of("a=1"))), false));
        assertEquals(Map.of(), ElbV2DataPlane.lambdaResponseHeaders(
                Map.of("headers", Map.of("Content-Type", "text/plain")), true));
    }
}
