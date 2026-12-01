package io.floci.aws.core.common;

import com.google.rpc.Status;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OtlpMetricsAuthResponseFilterTest {

    @Test
    void blankContentTypeKeepsTheDeniedResponseInProtobuf() throws Exception {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        when(request.getMethod()).thenReturn("POST");
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getPath()).thenReturn("v1/metrics");
        when(request.getHeaderString(HttpHeaders.CONTENT_TYPE)).thenReturn(" ");
        ContainerResponseContext response = mock(ContainerResponseContext.class);
        MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
        when(response.getHeaders()).thenReturn(headers);
        when(response.getStatus()).thenReturn(403);
        when(response.getEntity()).thenReturn(new AwsErrorResponse("AccessDeniedException", "Access denied"));

        new OtlpMetricsAuthResponseFilter().filter(request, response);

        verify(request, never()).getMediaType();
        verify(response).setStatus(403);
        assertEquals("application/x-protobuf", headers.getFirst(HttpHeaders.CONTENT_TYPE));
        ArgumentCaptor<byte[]> body = ArgumentCaptor.forClass(byte[].class);
        verify(response).setEntity(body.capture());
        Status status = Status.parseFrom(body.getValue());
        assertEquals(7, status.getCode());
        assertEquals("Access denied", status.getMessage());
    }
}
