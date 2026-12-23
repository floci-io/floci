package io.floci.aws.services.pi;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.services.rds.model.DbInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

@ApplicationScoped
public class PiJsonHandler {

    private static final Set<String> ACTIONS = Set.of("GetResourceMetrics", "DescribeDimensionKeys",
            "GetDimensionKeyDetails", "GetResourceMetadata", "ListAvailableResourceDimensions",
            "ListAvailableResourceMetrics", "CreatePerformanceAnalysisReport", "GetPerformanceAnalysisReport",
            "ListPerformanceAnalysisReports", "ListPerformanceAnalysisReportRecommendations",
            "DeletePerformanceAnalysisReport", "ListTagsForResource", "TagResource", "UntagResource");

    private final PiService service;
    private final PiReports reports;
    private final ObjectMapper mapper;
    private final IamEnforcementFilter iam;

    @Inject
    public PiJsonHandler(PiService service, PiReports reports, ObjectMapper mapper, IamEnforcementFilter iam) {
        this.service = service;
        this.reports = reports;
        this.mapper = mapper;
        this.iam = iam;
    }

    public Response handle(String action, JsonNode request, String region, String authorization) {
        if (!ACTIONS.contains(action)) {
            return JsonErrorResponseUtils.createUnknownOperationErrorResponse(action);
        }
        Map<String, Object> response = switch (action) {
            case "ListTagsForResource" -> reports.listTags(request, region);
            case "TagResource" -> {
                reports.tag(request, region);
                yield null;
            }
            case "UntagResource" -> {
                reports.untag(request, region);
                yield null;
            }
            default -> handleInstance(action, request, region, authorization);
        };
        return response == null ? Response.ok().build() : Response.ok(mapper.valueToTree(response)).build();
    }

    private Map<String, Object> handleInstance(String action, JsonNode request, String region, String authorization) {
        DbInstance instance = service.instance(request, region);
        return switch (action) {
            case "GetResourceMetrics" -> service.metrics(instance, region, request);
            case "DescribeDimensionKeys" -> service.describe(instance, region, request);
            case "GetDimensionKeyDetails" -> service.details(instance, region, request);
            case "GetResourceMetadata" -> service.metadata(instance);
            case "ListAvailableResourceMetrics" -> service.availableMetrics(request);
            case "ListAvailableResourceDimensions" -> service.availableDimensions(request, permission ->
                    iam.responseItemAllowed(authorization, "pi:ListAvailableResourceDimensions",
                            permission.action(), request, Map.of("Dimensions", List.of(permission.dimension()))));
            case "CreatePerformanceAnalysisReport" -> reports.create(instance, region, request);
            case "GetPerformanceAnalysisReport" -> reports.get(instance, region, request);
            case "ListPerformanceAnalysisReports" -> reports.list(instance, region, request, arn ->
                    iam.signedCallerRefusal(authorization, "pi:ListTagsForResource", arn, Map.of()).isEmpty());
            case "ListPerformanceAnalysisReportRecommendations" -> reports.recommendations(instance, region, request);
            case "DeletePerformanceAnalysisReport" -> {
                reports.delete(instance, region, request);
                yield null;
            }
            default -> throw new IllegalArgumentException(action);
        };
    }
}
