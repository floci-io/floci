package io.floci.aws.testing;

import io.floci.aws.core.common.SignedServiceRoute;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Mocked REST requests as IAM reads them: at the path a service's route filter moves them to under its internal
 * prefix, which the request records, keeping each property set on it as a request does.
 */
public final class MockRoutedRequests {

    private MockRoutedRequests() {
    }

    /**
     * A {@code method} request for {@code path} with the query {@code parameters}, moved under {@code internalPrefix}
     * (none where null), sending {@code body} (none where null), each read of it reading the whole body.
     */
    public static ContainerRequestContext request(String method, String path, Map<String, String> parameters,
                                                  String internalPrefix, String body) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        Map<String, Object> properties = new HashMap<>();
        when(request.getProperty(anyString())).thenAnswer(call -> properties.get(call.<String>getArgument(0)));
        doAnswer(call -> properties.put(call.getArgument(0), call.getArgument(1)))
                .when(request).setProperty(anyString(), any());
        if (internalPrefix != null) {
            properties.put(SignedServiceRoute.INTERNAL_PREFIX_PROPERTY, internalPrefix);
        }
        if (body != null) {
            when(request.getEntityStream()).thenAnswer(call ->
                    new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        }
        String routed = internalPrefix == null ? path : internalPrefix + path;
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        parameters.forEach(query::add);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(uriInfo.getPath()).thenReturn(routed);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost" + routed));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost/"));
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getMethod()).thenReturn(method);
        when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        return request;
    }
}
