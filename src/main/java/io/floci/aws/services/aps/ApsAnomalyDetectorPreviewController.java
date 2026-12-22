package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PrometheusForm;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.aps.AnomalyDetectorScoring.QueryReply;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * AMP's PreviewAnomalyDetector, served on a workspace's {@code prometheusEndpoint} as the user guide's anomaly detection
 * page documents it: GET or POST {@code anomalydetectors/preview} with the parameters of a range query, {@code query},
 * {@code start}, {@code end} and {@code step}, URL-encoded, in the query string or a form body, which wins, read as
 * Prometheus reads them ({@link PrometheusForm}). The query wraps its PromQL in the RCF pseudo function (see
 * {@link RandomCutForestQuery}).
 *
 * <p>The answer is QueryMetrics' for the PromQL, from Cortex, with the series the page names after each of its
 * series: its upper band, lower band and score, labelled {@code anomaly_detector_preview}, once the forest has scored
 * any of its points (see {@link AnomalyDetectorScoring}). A query that is no RCF function is answered as Prometheus
 * answers a bad one, 400 with {@code bad_data}; what Cortex refuses is answered as Cortex answered it.
 *
 * <p>The page is not among the Prometheus-compatible APIs the vendored table lists, and Cortex has no such endpoint, so
 * {@link ApsDataPlaneRouteFilter} moves this route to the internal prefix on its own, and Floci answers it.
 */
@Path(ApsDataPlaneRouteFilter.INTERNAL_PREFIX + ApsAnomalyDetectorPreviewController.ROUTE)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ApsAnomalyDetectorPreviewController {

    /** The route, from the page's sample request ({@code POST /workspaces/workspace-id/anomalydetectors/preview}). */
    static final String ROUTE = "/workspaces/{workspaceId}/anomalydetectors/preview";
    /**
     * The paths of {@link #ROUTE}, a workspace ID being one segment of unreserved characters that is not {@code .} or
     * {@code ..}, as the data plane's routes take one.
     */
    static final Pattern PATH = Pattern.compile("^/workspaces/(?!\\.{1,2}/)[A-Za-z0-9._~-]+/anomalydetectors/preview$");
    /** The parameters the preview reads, a range query's. */
    static final Set<String> NAMES = Set.of("query", "start", "end", "step");

    private final ApsService workspaces;
    private final RegionResolver regionResolver;
    private final AnomalyDetectorScoring scoring;
    private final ObjectMapper mapper;
    private final Supplier<String> rawQuery;

    @Inject
    public ApsAnomalyDetectorPreviewController(ApsService workspaces, RegionResolver regionResolver,
                                               AnomalyDetectorScoring scoring, ObjectMapper mapper,
                                               CurrentVertxRequest currentVertxRequest) {
        this(workspaces, regionResolver, scoring, mapper, () -> currentVertxRequest.getCurrent().request().query());
    }

    /** Reads the current request's query string, as the client sent it or null for none, from {@code rawQuery}. */
    ApsAnomalyDetectorPreviewController(ApsService workspaces, RegionResolver regionResolver,
                                        AnomalyDetectorScoring scoring, ObjectMapper mapper,
                                        Supplier<String> rawQuery) {
        this.workspaces = workspaces;
        this.regionResolver = regionResolver;
        this.scoring = scoring;
        this.mapper = mapper;
        this.rawQuery = rawQuery;
    }

    @GET
    public Response get(@PathParam("workspaceId") String workspaceId) {
        return preview(workspaceId, null, null);
    }

    @POST
    @Consumes(MediaType.WILDCARD)
    public Response post(@PathParam("workspaceId") String workspaceId,
                         @HeaderParam(HttpHeaders.CONTENT_TYPE) String contentType, InputStream body) {
        try (InputStream in = body) {
            return preview(workspaceId, contentType, in);
        } catch (IOException e) {
            throw new AwsException("InternalServerException", "The request body could not be read: " + e.getMessage(),
                    500);
        }
    }

    /**
     * The preview of the request's parameters: a form {@code body}'s, then its URL query string's. What it scores is
     * bounded by the workspace's query quotas, which Cortex applies to the range query, and by Cortex's 11,000 points
     * per series; AWS documents no limit of the preview's own, so none is added here.
     */
    private Response preview(String workspaceId, String contentType, InputStream body) {
        // The request's own Region, from its signature or, presigned, its X-Amz-Credential.
        PrometheusWorkspace workspace = workspaces.describeWorkspace(regionResolver.getRegion(), workspaceId);
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        RandomCutForestQuery query;
        try {
            PrometheusForm.addBody(mediaType(contentType), body, NAMES, parameters);
            PrometheusForm.addEncoded(rawQuery.get(), NAMES, parameters);
            query = RandomCutForestQuery.fromPreview(first(parameters, "query"));
        } catch (PrometheusForm.InvalidException | RandomCutForestQuery.InvalidException e) {
            return Response.status(400).entity(badData(e.getMessage())).build();
        }
        String tenant = ApsService.tenant(AwsArnUtils.parse(workspace.getArn()).accountId(), workspaceId);
        QueryReply reply = scoring.rangeQuery(workspaces::syncedCortex, tenant, query.query(),
                first(parameters, "start"), first(parameters, "end"), first(parameters, "step"));
        if (!reply.succeeded()) {
            return Response.status(reply.status()).entity(reply.body()).build();
        }
        return Response.ok(scoring.preview(reply.body(),
                scoring.score(AnomalyDetectorScoring.matrix(reply.body()), query.settings()))).build();
    }

    private ObjectNode badData(String message) {
        ObjectNode error = mapper.createObjectNode();
        error.put("status", "error");
        error.put("errorType", "bad_data");
        error.put("error", message);
        return error;
    }

    /** A parameter's first value, the body's when it gives one; null when the request gives none or it empty. */
    private static String first(Map<String, List<String>> parameters, String name) {
        List<String> values = parameters.get(name);
        return values == null || values.getFirst().isEmpty() ? null : values.getFirst();
    }

    /** The request's content type, null for none or one that does not parse, whose body is then not a form. */
    private static MediaType mediaType(String contentType) {
        try {
            return contentType == null ? null : MediaType.valueOf(contentType);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
