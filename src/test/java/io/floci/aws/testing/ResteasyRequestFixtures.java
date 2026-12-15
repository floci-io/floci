package io.floci.aws.testing;

import jakarta.ws.rs.core.UriInfo;
import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.spi.ServerHttpRequest;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Mocked RESTEasy requests with per-request properties and scoped current-request ownership. */
public final class ResteasyRequestFixtures {

    private ResteasyRequestFixtures() {
    }

    public static ResteasyReactiveRequestContext requestContext(String query, UriInfo uriInfo) {
        ResteasyReactiveRequestContext request = mock(ResteasyReactiveRequestContext.class);
        ServerHttpRequest serverRequest = mock(ServerHttpRequest.class);
        when(serverRequest.query()).thenReturn(query);
        when(request.serverRequest()).thenReturn(serverRequest);
        when(request.getUriInfo()).thenReturn(uriInfo);
        Map<String, Object> properties = new HashMap<>();
        when(request.getProperty(anyString())).thenAnswer(call -> properties.get(call.<String>getArgument(0)));
        doAnswer(call -> properties.put(call.getArgument(0), call.getArgument(1)))
                .when(request).setProperty(anyString(), any());
        return request;
    }

    /** Runs assertions inside a mocked request, restoring the prior request even if they fail. */
    public static void withRequest(String query, UriInfo uriInfo, Runnable assertions) {
        ResteasyReactiveRequestContext previous = CurrentRequestManager.get();
        CurrentRequestManager.set(requestContext(query, uriInfo));
        try {
            assertions.run();
        } finally {
            CurrentRequestManager.set(previous);
        }
    }
}
