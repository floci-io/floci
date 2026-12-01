package io.floci.aws.testing;

import jakarta.ws.rs.core.UriInfo;
import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.ResteasyRequestFixtures.withRequest;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class ResteasyRequestFixturesTest {

    @Test
    void restoresPreviousRequestAfterSuccess() {
        ResteasyReactiveRequestContext previous = CurrentRequestManager.get();
        UriInfo outerUri = mock(UriInfo.class);
        UriInfo innerUri = mock(UriInfo.class);
        withRequest("outer=1", outerUri, () -> {
            ResteasyReactiveRequestContext outer = CurrentRequestManager.get();
            withRequest("inner=1", innerUri, () -> {
                assertSame(innerUri, CurrentRequestManager.get().getUriInfo());
                assertEquals("inner=1", CurrentRequestManager.get().serverRequest().query());
            });
            assertSame(outer, CurrentRequestManager.get());
            assertSame(outerUri, CurrentRequestManager.get().getUriInfo());
        });
        assertSame(previous, CurrentRequestManager.get());
    }

    @Test
    void restoresPreviousRequestAfterAssertionFailure() {
        ResteasyReactiveRequestContext previous = CurrentRequestManager.get();
        AssertionError failure = new AssertionError("request assertion failed");
        withRequest(null, null, () -> {
            ResteasyReactiveRequestContext outer = CurrentRequestManager.get();
            assertSame(failure, assertThrows(AssertionError.class, () -> withRequest("inner=1", null, () -> {
                throw failure;
            })));
            assertSame(outer, CurrentRequestManager.get());
        });
        assertSame(previous, CurrentRequestManager.get());
    }
}
