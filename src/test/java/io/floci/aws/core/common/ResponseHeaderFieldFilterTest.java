package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResponseHeaderFieldFilterTest {

    private final MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();

    @Test
    void leavesOutAHeaderWhoseValueHoldsALineBreak() {
        headers.add("Content-Disposition", "attachment\r\nSet-Cookie: session=x");
        headers.add("ETag", "\"abc\"");

        filter();

        assertFalse(headers.containsKey("Content-Disposition"));
        assertEquals(List.of("\"abc\""), headers.get("ETag"));
    }

    @Test
    void leavesOutAFoldedValueAndAnyOtherControlCharacter() {
        headers.add("X-Folded", "a\r\n folded");
        headers.add("X-Soh", "a\u0001b");
        headers.add("X-Del", "a\u007fb");
        headers.add("X-Built", new StringBuilder("a\r\nX-Injected: yes"));

        filter();

        assertEquals(0, headers.size());
    }

    @Test
    void keepsTheValuesOfARepeatedHeaderThatCanBeSent() {
        headers.add("Set-Cookie", "a=1; Expires=Wed, 21 Oct 2026 07:28:00 GMT");
        headers.add("Set-Cookie", "b=2\r\nX-Injected: yes");
        headers.add("Set-Cookie", "c=3");

        filter();

        assertEquals(List.of("a=1; Expires=Wed, 21 Oct 2026 07:28:00 GMT", "c=3"), headers.get("Set-Cookie"));
    }

    @Test
    void leavesAValueListItCannotChangeAloneWhenEveryValueCanBeSent() {
        headers.put("Access-Control-Allow-Origin", List.of("https://app.example"));

        filter();

        assertEquals(List.of("https://app.example"), headers.get("Access-Control-Allow-Origin"));
    }

    @Test
    void replacesAValueListItCannotChangeWhenAValueHasToGo() {
        headers.put("Vary", List.of("Origin", "Accept\r\nX-Injected: yes"));
        headers.put("X-Only", List.of("a\r\nX-Injected: yes"));

        filter();

        assertEquals(List.of("Origin"), headers.get("Vary"));
        assertFalse(headers.containsKey("X-Only"));
    }

    @Test
    void leavesOutAHeaderWhoseNameIsNotAToken() {
        headers.add("X-Echo\r\nX-Injected", "yes");
        headers.add("X Echo", "yes");

        filter();

        assertEquals(0, headers.size());
    }

    @Test
    void keepsTabsNonAsciiTextAndValuesThatAreNotStrings() {
        headers.add("X-Tab", "a\tb");
        headers.add("x-amz-meta-name", "café");
        headers.add("Content-Type", MediaType.APPLICATION_JSON_TYPE);
        headers.add("Content-Length", 5);

        filter();

        assertEquals(List.of("a\tb"), headers.get("X-Tab"));
        assertEquals(List.of("café"), headers.get("x-amz-meta-name"));
        assertEquals(List.of(MediaType.APPLICATION_JSON_TYPE), headers.get("Content-Type"));
        assertEquals(List.of(5), headers.get("Content-Length"));
    }

    private void filter() {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost/bucket/key?response-x=y"));
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getUriInfo()).thenReturn(uriInfo);
        ContainerResponseContext response = mock(ContainerResponseContext.class);
        when(response.getHeaders()).thenReturn(headers);

        new ResponseHeaderFieldFilter().filter(request, response);
    }
}
