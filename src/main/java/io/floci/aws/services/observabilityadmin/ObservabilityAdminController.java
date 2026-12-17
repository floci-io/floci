package io.floci.aws.services.observabilityadmin;

import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.observabilityadmin.model.TelemetryEnrichment;
import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * CloudWatch Observability Admin (rest-json, API version 2018-05-10): the resource tags for telemetry feature. Its
 * three operations take no input, so a request's body is not read.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ObservabilityAdminController {
    private final ObservabilityAdminService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public ObservabilityAdminController(ObservabilityAdminService service, RegionResolver regionResolver,
                                        ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/StartTelemetryEnrichment")
    public Response startTelemetryEnrichment(@Context HttpHeaders headers) {
        TelemetryEnrichment enrichment = service.startTelemetryEnrichment(regionResolver.resolveRegion(headers));
        return Response.accepted(status(enrichment)).build();
    }

    @POST
    @Path("/StopTelemetryEnrichment")
    public Response stopTelemetryEnrichment(@Context HttpHeaders headers) {
        TelemetryEnrichment enrichment = service.stopTelemetryEnrichment(regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Status", statusOf(enrichment));
        return Response.accepted(response).build();
    }

    @POST
    @Path("/GetTelemetryEnrichmentStatus")
    public Response getTelemetryEnrichmentStatus(@Context HttpHeaders headers) {
        TelemetryEnrichment enrichment = service.getTelemetryEnrichmentStatus(regionResolver.resolveRegion(headers));
        return Response.ok(status(enrichment)).build();
    }

    /** The status, and the managed view's ARN "if the feature is enabled", as the output's documentation says. */
    private ObjectNode status(TelemetryEnrichment enrichment) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("Status", statusOf(enrichment));
        if (enrichment.running()) {
            response.put("AwsResourceExplorerManagedViewArn", enrichment.managedViewArn());
        }
        return response;
    }

    private static String statusOf(TelemetryEnrichment enrichment) {
        return enrichment.running() ? ObservabilityAdminService.STATUS_RUNNING
                : ObservabilityAdminService.STATUS_STOPPED;
    }
}
