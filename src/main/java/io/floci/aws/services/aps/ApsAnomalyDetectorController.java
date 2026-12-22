package io.floci.aws.services.aps;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.model.AnomalyDetector;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AMP's anomaly detectors (Smithy restJson1, SigV4 scope {@code aps}): create, put, describe, list and delete a
 * workspace's detector. Tags go through the shared {@code /tags/{resourceArn}} dispatcher to {@link ApsService}, as a
 * workspace's do. Every request is checked against the model's constraints before {@link ApsAnomalyDetectorService}
 * takes it.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ApsAnomalyDetectorController {

    private static final String DETECTORS = "/workspaces/{workspaceId}/anomalydetectors";

    private final ApsAnomalyDetectorService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public ApsAnomalyDetectorController(ApsAnomalyDetectorService service, RegionResolver regionResolver,
                                        ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path(DETECTORS)
    public Response createAnomalyDetector(@Context HttpHeaders headers, @PathParam("workspaceId") String workspaceId,
                                          Map<String, Object> request) {
        ObjectNode checked = checked("CreateAnomalyDetector", workspaceId, null, request);
        AnomalyDetector detector = service.createAnomalyDetector(regionResolver.resolveRegion(headers), workspaceId,
                checked);
        return Response.status(202).entity(mutation(detector)).build();
    }

    @GET
    @Path(DETECTORS)
    public Response listAnomalyDetectors(@Context HttpHeaders headers, @PathParam("workspaceId") String workspaceId,
                                         @QueryParam("alias") String alias,
                                         @QueryParam("maxResults") String maxResults,
                                         @QueryParam("nextToken") String nextToken) {
        Map<String, Object> members = new LinkedHashMap<>();
        if (alias != null) {
            members.put("alias", alias);
        }
        if (nextToken != null) {
            members.put("nextToken", nextToken);
        }
        Integer pageSize = Pagination.parseMaxResults(maxResults, "ValidationException");
        if (pageSize != null) {
            members.put("maxResults", pageSize);
        }
        checked("ListAnomalyDetectors", workspaceId, null, members);
        PaginatedResult<AnomalyDetector> page = service.listAnomalyDetectors(regionResolver.resolveRegion(headers),
                workspaceId, alias, pageSize, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("anomalyDetectors", objectMapper.valueToTree(page.items().stream()
                .map(detector -> description(detector, false)).toList()));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path(DETECTORS + "/{anomalyDetectorId}")
    public Response describeAnomalyDetector(@Context HttpHeaders headers,
                                            @PathParam("workspaceId") String workspaceId,
                                            @PathParam("anomalyDetectorId") String detectorId) {
        checked("DescribeAnomalyDetector", workspaceId, detectorId, null);
        AnomalyDetector detector = service.describeAnomalyDetector(regionResolver.resolveRegion(headers), workspaceId,
                detectorId);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("anomalyDetector", description(detector, true));
        return Response.ok(response).build();
    }

    @PUT
    @Path(DETECTORS + "/{anomalyDetectorId}")
    public Response putAnomalyDetector(@Context HttpHeaders headers, @PathParam("workspaceId") String workspaceId,
                                       @PathParam("anomalyDetectorId") String detectorId,
                                       Map<String, Object> request) {
        ObjectNode checked = checked("PutAnomalyDetector", workspaceId, detectorId, request);
        AnomalyDetector detector = service.putAnomalyDetector(regionResolver.resolveRegion(headers), workspaceId,
                detectorId, checked);
        return Response.status(202).entity(mutation(detector)).build();
    }

    @DELETE
    @Path(DETECTORS + "/{anomalyDetectorId}")
    public Response deleteAnomalyDetector(@Context HttpHeaders headers, @PathParam("workspaceId") String workspaceId,
                                          @PathParam("anomalyDetectorId") String detectorId,
                                          @QueryParam("clientToken") String clientToken) {
        checked("DeleteAnomalyDetector", workspaceId, detectorId,
                clientToken == null ? null : Map.of("clientToken", clientToken));
        service.deleteAnomalyDetector(regionResolver.resolveRegion(headers), workspaceId, detectorId, clientToken);
        return Response.status(202).build();
    }

    // ── Helpers ──

    /**
     * The members of {@code operation}'s request, the body's or query string's {@code members} with the workspace and
     * detector IDs of its path, once they meet the model's constraints; the path's IDs are left out of what is
     * returned.
     */
    private ObjectNode checked(String operation, String workspaceId, String detectorId, Map<String, Object> members) {
        ObjectNode request = members == null ? objectMapper.createObjectNode() : objectMapper.valueToTree(members);
        ObjectNode withPath = request.deepCopy();
        withPath.put("workspaceId", workspaceId);
        if (detectorId != null) {
            withPath.put("anomalyDetectorId", detectorId);
        }
        ApsRequestShapes.check(operation, withPath);
        request.remove("workspaceId");
        request.remove("anomalyDetectorId");
        return request;
    }

    /** What CreateAnomalyDetector and PutAnomalyDetector answer: the detector's ID, ARN, status and tags. */
    private ObjectNode mutation(AnomalyDetector detector) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("anomalyDetectorId", detector.getAnomalyDetectorId());
        response.put("arn", detector.getArn());
        response.set("status", status(detector));
        if (detector.getTags() != null) {
            response.set("tags", objectMapper.valueToTree(detector.getTags()));
        }
        return response;
    }

    /**
     * An AnomalyDetectorDescription, or with {@code withConfiguration} false an AnomalyDetectorSummary, which has no
     * configuration, interval, missing data action or labels.
     */
    private ObjectNode description(AnomalyDetector detector, boolean withConfiguration) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("arn", detector.getArn());
        node.put("anomalyDetectorId", detector.getAnomalyDetectorId());
        node.put("alias", detector.getAlias());
        node.set("status", status(detector));
        node.put("createdAt", EpochSeconds.fromInstant(detector.getCreatedAt()));
        node.put("modifiedAt", EpochSeconds.fromInstant(detector.getModifiedAt()));
        node.set("tags", objectMapper.valueToTree(detector.getTags() == null ? Map.of() : detector.getTags()));
        if (withConfiguration) {
            node.put("evaluationIntervalInSeconds", detector.getEvaluationIntervalInSeconds());
            if (detector.getMissingDataAction() != null) {
                node.set("missingDataAction", objectMapper.readTree(detector.getMissingDataAction()));
            }
            node.set("configuration", objectMapper.readTree(detector.getConfiguration()));
            node.set("labels", objectMapper.valueToTree(detector.getLabels() == null ? Map.of()
                    : detector.getLabels()));
        }
        return node;
    }

    private ObjectNode status(AnomalyDetector detector) {
        ObjectNode status = objectMapper.createObjectNode();
        status.put("statusCode", detector.getStatus());
        if (detector.getStatusReason() != null) {
            status.put("statusReason", detector.getStatusReason());
        }
        return status;
    }
}
