package io.floci.aws.services.pi;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.RegionResolver;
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
            "DeletePerformanceAnalysisReport");

    private final PiService service;
    private final PiReports reports;
    private final ObjectMapper mapper;
    private final RegionResolver regionResolver;
    private final IamEnforcementFilter iam;

    @Inject
    public PiJsonHandler(PiService service, PiReports reports, ObjectMapper mapper, RegionResolver regionResolver,
                         IamEnforcementFilter iam) {
        this.service = service;
        this.reports = reports;
        this.mapper = mapper;
        this.regionResolver = regionResolver;
        this.iam = iam;
    }

    public Response handle(String action, JsonNode request, String region, String authorization) {
        if (!ACTIONS.contains(action)) {
            return JsonErrorResponseUtils.createUnknownOperationErrorResponse(action);
        }
        DbInstance instance = service.instance(request, region);
        Map<String, Object> response = switch (action) {
            case "GetResourceMetrics" -> service.metrics(instance, region, request);
            case "DescribeDimensionKeys" -> service.describe(instance, region, request);
            case "GetDimensionKeyDetails" -> service.details(instance, region, request);
            case "GetResourceMetadata" -> service.metadata(instance);
            case "ListAvailableResourceMetrics" -> service.availableMetrics(request);
            case "ListAvailableResourceDimensions" -> {
                String arn = regionResolver.buildArn("pi", region, metricResource(instance.getDbiResourceId()));
                yield service.availableDimensions(request, permission ->
                        iam.signedCallerRefusal(authorization, "pi:" + permission.action(), arn,
                                Map.of("pi:Dimensions", List.of(permission.dimension()))).isEmpty());
            }
            case "CreatePerformanceAnalysisReport" -> reports.create(instance, region, request);
            case "GetPerformanceAnalysisReport" -> reports.get(instance, region, request);
            case "ListPerformanceAnalysisReports" -> reports.list(instance, region, request);
            case "ListPerformanceAnalysisReportRecommendations" -> reports.recommendations(instance, region, request);
            case "DeletePerformanceAnalysisReport" -> {
                reports.delete(instance, region, request);
                yield null;
            }
            default -> throw new IllegalArgumentException(action);
        };
        return response == null ? Response.ok().build() : Response.ok(mapper.valueToTree(response)).build();
    }

    public static String metricResource(String resourceId) {
        return "metrics/rds/" + resourceId;
    }
}
