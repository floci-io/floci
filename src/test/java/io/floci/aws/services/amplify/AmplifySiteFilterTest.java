package io.floci.aws.services.amplify;

import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AmplifySiteFilterTest {

    @Test
    @SuppressWarnings("unchecked")
    void visitThatGen3TookStaysWithGen3() {
        Instance<AmplifyService> amplify = mock(Instance.class);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("Host")).thenReturn("www.shop.test");
        when(request.getProperty(AmplifySiteFilter.ROUTED_PROPERTY)).thenReturn(Boolean.TRUE);

        new AmplifySiteFilter(amplify, mock(CurrentVertxRequest.class)).filter(request);

        verifyNoInteractions(amplify);
        verify(request, never()).setRequestUri(any());
    }
}
