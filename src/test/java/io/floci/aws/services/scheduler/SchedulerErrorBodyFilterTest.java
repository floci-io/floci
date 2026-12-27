package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.SharedTagsController;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchedulerErrorBodyFilterTest {

    @Test
    void anErrorOfATagRequestIsRewrittenOnlyForASchedulerArn() {
        ContainerResponseContext ofScheduler =
                filteredTagError("arn:aws:scheduler:us-east-1:000000000000:schedule-group/reports");
        verify(ofScheduler).setEntity(Map.of("Message", "gone"));

        ContainerResponseContext ofAnotherService =
                filteredTagError("arn:aws:fis:us-east-1:000000000000:experiment-template/EXT1");
        verify(ofAnotherService, never()).setEntity(any());
        verify(ofAnotherService, never()).getHeaders();
    }

    private static ContainerResponseContext filteredTagError(String arn) {
        ResourceInfo sharedTags = mock(ResourceInfo.class);
        doReturn(SharedTagsController.class).when(sharedTags).getResourceClass();
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPathParameters()).thenReturn(new MultivaluedHashMap<>(Map.of("arn", arn)));
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getUriInfo()).thenReturn(uriInfo);
        ContainerResponseContext response = mock(ContainerResponseContext.class);
        when(response.getEntity()).thenReturn(new AwsErrorResponse("ResourceNotFoundException", "gone"));
        when(response.getHeaders()).thenReturn(new MultivaluedHashMap<>());

        SchedulerErrorBodyFilter filter = new SchedulerErrorBodyFilter();
        filter.resourceInfo = sharedTags;
        filter.filter(request, response);
        return response;
    }
}
