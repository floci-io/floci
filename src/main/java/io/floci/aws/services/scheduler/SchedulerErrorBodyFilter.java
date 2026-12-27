package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsRestJsonErrorHeaderFilter;
import io.floci.aws.core.common.RoutedResource;
import io.floci.aws.core.common.SharedTagsController;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Writes an error of the Scheduler API as AWS does: its type, with the namespace of the type, in
 * {@code x-amzn-ErrorType} alone and its text in {@code Message}, beside a null {@code Context} when access is
 * denied.
 */
@Provider
public class SchedulerErrorBodyFilter implements ContainerResponseFilter {

    private static final String SCHEDULER_NAMESPACE = ":http://internal.amazon.com/coral/com.amazonaws.chronos/";
    private static final String SHARED_NAMESPACE = ":http://internal.amazon.com/coral/com.amazon.coral.service/";
    /** The errors the Scheduler model defines. */
    private static final Set<String> SCHEDULER_ERRORS = Set.of("ConflictException", "InternalServerException",
            "ResourceNotFoundException", "ServiceQuotaExceededException", "ThrottlingException", "ValidationException");
    /** AWS writes these as the service's own. An authentication error has another body and is left as it is. */
    private static final Set<String> SHARED_ERRORS = Set.of("AccessDeniedException", "SerializationException");

    @Context
    ResourceInfo resourceInfo;

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (!(response.getEntity() instanceof AwsErrorResponse error) || !reachedScheduler(request)) {
            return;
        }
        boolean ofScheduler = SCHEDULER_ERRORS.contains(error.type());
        if (!ofScheduler && !SHARED_ERRORS.contains(error.type())) {
            return;
        }
        Map<String, String> body = new LinkedHashMap<>();
        if ("AccessDeniedException".equals(error.type())) {
            body.put("Context", null);
        }
        body.put("Message", error.message());
        response.getHeaders().putSingle(AwsRestJsonErrorHeaderFilter.ERROR_TYPE_HEADER,
                error.type() + (ofScheduler ? SCHEDULER_NAMESPACE : SHARED_NAMESPACE));
        response.setEntity(body);
    }

    /** The tag operations are served by the controller every service with a {@code /tags/{ResourceArn}} shares. */
    private boolean reachedScheduler(ContainerRequestContext request) {
        Class<?> resource = RoutedResource.resourceClass(resourceInfo);
        return resource == SchedulerController.class
                || resource == SharedTagsController.class
                && AwsArnUtils.isArnFor(request.getUriInfo().getPathParameters().getFirst("arn"), "scheduler");
    }
}
