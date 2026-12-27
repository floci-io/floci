package io.floci.aws.services.servicequotas;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

/**
 * JSON 1.1 handler for Service Quotas operations.
 * Dispatches {@code X-Amz-Target: ServiceQuotasV20190624.*} actions to {@link ServiceQuotasService}.
 *
 * @see <a href="https://docs.aws.amazon.com/servicequotas/2019-06-24/apireference/Welcome.html">Service Quotas API</a>
 */
@ApplicationScoped
public class ServiceQuotasJsonHandler {

    private static final Logger LOG = Logger.getLogger(ServiceQuotasJsonHandler.class);

    private final ServiceQuotasService service;
    private final ServiceQuotaTemplates templates;
    private final QuotaMonitoringService monitoring;

    @Inject
    public ServiceQuotasJsonHandler(ServiceQuotasService service, ServiceQuotaTemplates templates,
                                    QuotaMonitoringService monitoring) {
        this.service = service;
        this.templates = templates;
        this.monitoring = monitoring;
    }

    public Response handle(String action, JsonNode request, String region, String accountId) {
        LOG.debugv("ServiceQuotas action: {0}", action);
        return switch (action) {
            case "ListServiceQuotas" -> handleListServiceQuotas(request, region, accountId, false);
            case "GetServiceQuota" -> handleGetServiceQuota(request, region, accountId, false);
            case "GetAWSDefaultServiceQuota" -> handleGetServiceQuota(request, region, accountId, true);
            case "ListAWSDefaultServiceQuotas" -> handleListServiceQuotas(request, region, accountId, true);
            case "RequestServiceQuotaIncrease" -> handleRequestServiceQuotaIncrease(request, region, accountId);
            case "GetRequestedServiceQuotaChange" ->
                    Response.ok(service.getRequestedServiceQuotaChange(
                            stringOrNull(request, "RequestId"), region, accountId)).build();
            case "ListRequestedServiceQuotaChangeHistoryByQuota" ->
                    Response.ok(service.listRequestedServiceQuotaChangeHistoryByQuota(
                            stringOrNull(request, "ServiceCode"), stringOrNull(request, "QuotaCode"),
                            stringOrNull(request, "NextToken"), integerOrNull(request, "MaxResults"),
                            region, accountId)).build();
            case "ListServices" -> handleListServices(request, region, accountId);
            case "ListRequestedServiceQuotaChangeHistory" -> Response.ok(
                    service.listRequestedServiceQuotaChangeHistory(request, region, accountId)).build();
            case "CreateSupportCase" -> Response.ok(service.createSupportCase(request, region, accountId)).build();
            case "ListTagsForResource" -> Response.ok(service.listTagsForResource(request, region, accountId)).build();
            case "TagResource" -> Response.ok(service.tagResource(request, region, accountId)).build();
            case "UntagResource" -> Response.ok(service.untagResource(request, region, accountId)).build();
            case "AssociateServiceQuotaTemplate" -> Response.ok(templates.associate(region, accountId)).build();
            case "DisassociateServiceQuotaTemplate" -> Response.ok(templates.disassociate(region, accountId)).build();
            case "GetAssociationForServiceQuotaTemplate" -> Response.ok(templates.association(region, accountId)).build();
            case "PutServiceQuotaIncreaseRequestIntoTemplate" -> Response.ok(
                    templates.put(region, accountId, request)).build();
            case "GetServiceQuotaIncreaseRequestFromTemplate" -> Response.ok(
                    templates.get(region, accountId, request)).build();
            case "DeleteServiceQuotaIncreaseRequestFromTemplate" -> Response.ok(
                    templates.delete(region, accountId, request)).build();
            case "ListServiceQuotaIncreaseRequestsInTemplate" -> Response.ok(
                    templates.list(region, accountId, request)).build();
            case "StartAutoManagement" -> Response.ok(monitoring.start(region, accountId, request)).build();
            case "UpdateAutoManagement" -> Response.ok(monitoring.update(region, accountId, request)).build();
            case "StopAutoManagement" -> Response.ok(monitoring.stop(region, accountId)).build();
            case "GetAutoManagementConfiguration" -> Response.ok(monitoring.configuration(region, accountId)).build();
            case "StartQuotaUtilizationReport" -> Response.ok(monitoring.startReport(region, accountId)).build();
            case "GetQuotaUtilizationReport" -> Response.ok(monitoring.report(region, accountId, request)).build();
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnknownOperationException",
                            "Unknown operation: ServiceQuotasV20190624." + action))
                    .build();
        };
    }

    private Response handleListServices(JsonNode request, String region, String accountId) {
        String nextToken = stringOrNull(request, "NextToken");
        Integer maxResults = integerOrNull(request, "MaxResults");
        return Response.ok(service.listServices(nextToken, maxResults)).build();
    }

    private Response handleListServiceQuotas(JsonNode request, String region, String accountId, boolean awsDefault) {
        String serviceCode = stringOrNull(request, "ServiceCode");
        String quotaCode = stringOrNull(request, "QuotaCode");
        String nextToken = stringOrNull(request, "NextToken");
        Integer maxResults = integerOrNull(request, "MaxResults");
        if (awsDefault) {
            // ListAWSDefaultServiceQuotas does not have QuotaAppliedAtLevel in the service model
            return Response.ok(service.listAwsDefaultServiceQuotas(serviceCode, quotaCode, nextToken, maxResults, region, accountId)).build();
        }
        String appliedAtLevel = stringOrNull(request, "QuotaAppliedAtLevel");
        return Response.ok(service.listServiceQuotas(serviceCode, quotaCode, appliedAtLevel, nextToken, maxResults, region, accountId)).build();
    }

    private Response handleGetServiceQuota(JsonNode request, String region, String accountId, boolean awsDefault) {
        String serviceCode = stringOrNull(request, "ServiceCode");
        String quotaCode = stringOrNull(request, "QuotaCode");
        return Response.ok(awsDefault
                ? service.getAwsDefaultServiceQuota(serviceCode, quotaCode, region, accountId)
                : service.getServiceQuota(serviceCode, quotaCode, region, accountId)).build();
    }

    private static String stringOrNull(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return (value != null && !value.isNull()) ? JsonNodes.asText(value) : null;
    }

    private static Integer integerOrNull(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isInt()) {
            throw new AwsException("ValidationException",
                    "1 validation error detected: Value '" + JsonNodes.asText(value) + "' at 'maxResults' failed to satisfy constraint: Member must be an integer.", 400);
        }
        return JsonNodes.asInt(value, 0);
    }

    private Response handleRequestServiceQuotaIncrease(JsonNode request, String region, String accountId) {
        return Response.ok(service.requestServiceQuotaIncrease(
                stringOrNull(request, "ServiceCode"),
                stringOrNull(request, "QuotaCode"),
                doubleOrNull(request, "DesiredValue"),
                stringOrNull(request, "ContextId"),
                region, accountId)).build();
    }

    private static Double doubleOrNull(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return (value != null && value.isNumber()) ? JsonNodes.asDouble(value, 0.0) : null;
    }
}
