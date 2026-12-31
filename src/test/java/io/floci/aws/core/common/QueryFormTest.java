package io.floci.aws.core.common;

import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QueryFormTest {

    @Test
    void namesAreTheSameHoweverTheyAreEncodedAndKeepTheOrderTheyWereSentIn() {
        ContainerRequestContext request = request("application/x-www-form-urlencoded");
        byte[] body = bytes("b=1&%61=2&a=3&&%62=4&a=5&c&d=x=y&e=1%3D2+3");

        MultivaluedMap<String, String> form = QueryForm.parameters(body, request);

        assertEquals(List.of("b", "a", "c", "d", "e"), List.copyOf(form.keySet()));
        assertEquals(List.of("1", "4"), form.get("b"));
        assertEquals(List.of("2", "3", "5"), form.get("a"));
        assertEquals("", form.getFirst("c"));
        assertEquals("x=y", form.getFirst("d"));
        assertEquals("1=2 3", form.getFirst("e"));
        for (String name : List.of("a", "b", "c", "d", "e", "f")) {
            assertEquals(form.getFirst(name), QueryForm.first(body, name, request), name);
        }
    }

    @Test
    void theCharsetOfTheRequestIsRead() {
        byte[] body = "name=é%E9".getBytes(StandardCharsets.ISO_8859_1);
        ContainerRequestContext latin = request("application/x-www-form-urlencoded; charset=ISO-8859-1");

        assertEquals("éé", QueryForm.parameters(body, latin).getFirst("name"));
        assertEquals("éé", QueryForm.first(body, "name", latin));
        ContainerRequestContext unknown = request("application/x-www-form-urlencoded; charset=none-such");
        assertEquals("é", QueryForm.first(bytes("name=é"), "name", unknown));
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/*", "*/*"})
    void onlyAFormHasParameters(String contentType) {
        ContainerRequestContext request = request(contentType);

        assertTrue(QueryForm.parameters(bytes("a=1"), request).isEmpty());
        assertNull(QueryForm.first(bytes("a=1"), "a", request));
    }

    @Test
    void aBrokenEscapeIsRefused() {
        ContainerRequestContext request = request("application/x-www-form-urlencoded");

        for (String body : List.of("a=%ZZ", "%A=1", "a=1&b=%")) {
            assertThrows(WebApplicationException.class, () -> QueryForm.parameters(bytes(body), request), body);
            assertThrows(WebApplicationException.class, () -> QueryForm.first(bytes(body), "b", request), body);
        }
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static ContainerRequestContext request(String contentType) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMediaType()).thenReturn(MediaType.valueOf(contentType));
        return request;
    }
}
