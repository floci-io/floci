package io.floci.aws.services.servicecatalog;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Function;

@ApplicationScoped
public class ServiceCatalogJsonHandler {

    private static final Logger LOG = Logger.getLogger(ServiceCatalogJsonHandler.class);
    private final ServiceCatalogService service;
    private final ObjectMapper objectMapper;

    @Inject
    public ServiceCatalogJsonHandler(ServiceCatalogService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region, String accountId) {
        try {
            return switch (action) {
                case "CreatePortfolio" -> portfolioResponse(service.createPortfolio(request, region, accountId));
                case "UpdatePortfolio" -> portfolioResponse(service.updatePortfolio(text(request, "Id"), request));
                case "DescribePortfolio" -> portfolioResponse(service.describePortfolio(text(request, "Id")));
                case "ListPortfolios" -> listPortfolios(request, region, accountId);
                case "DeletePortfolio" -> empty(() -> service.deletePortfolio(text(request, "Id")));
                case "CreateProduct" -> productResponse(service.createProduct(request, region, accountId));
                case "UpdateProduct" -> productResponse(service.updateProduct(text(request, "Id"), request));
                case "DescribeProductAsAdmin" -> productResponse(service.describeProduct(text(request, "Id")));
                case "SearchProductsAsAdmin" -> listProducts();
                case "SearchProducts" -> searchProducts(request, region, accountId);
                case "ListProvisioningArtifacts" -> provisioningArtifacts(text(request, "ProductId"));
                case "ProvisionProduct" -> provisionProduct(request, region, accountId);
                case "SearchProvisionedProducts" -> searchProvisionedProducts(request);
                case "DeleteProduct" -> empty(() -> service.deleteProduct(text(request, "Id")));
                case "CreateTagOption" -> tagOptionResponse(service.createTagOption(request));
                case "UpdateTagOption" -> tagOptionResponse(service.updateTagOption(text(request, "Id"), request));
                case "DescribeTagOption" -> tagOptionResponse(service.describeTagOption(text(request, "Id")));
                case "ListTagOptions" -> listTagOptions();
                case "DeleteTagOption" -> empty(() -> service.deleteTagOption(text(request, "Id")));
                case "AssociateProductWithPortfolio" -> empty(() -> service.associateProduct(
                        text(request, "PortfolioId"), text(request, "ProductId")));
                case "DisassociateProductFromPortfolio" -> empty(() -> service.disassociateProduct(
                        text(request, "PortfolioId"), text(request, "ProductId")));
                case "AssociateTagOptionWithResource" -> empty(() -> service.associateTagOption(
                        text(request, "ResourceId"), text(request, "TagOptionId")));
                case "DisassociateTagOptionFromResource" -> empty(() -> service.disassociateTagOption(
                        text(request, "ResourceId"), text(request, "TagOptionId")));
                case "UpdatePortfolioShare", "CreatePortfolioShare" -> shareResponse(
                        service.updatePortfolioShare(request));
                case "DescribePortfolioShareStatus" -> shareStatusResponse(
                        service.describePortfolioShareStatus(text(request, "PortfolioShareToken")));
                case "DescribeProduct" -> describeProductForUser(request);
                case "DescribePortfolioShares" -> describePortfolioShares(request, region, accountId);
                case "ListPortfoliosForProduct" -> listPortfoliosForProduct(text(request, "ProductId"));
                case "CopyProduct" -> copyProductResponse(service.copyProduct(request, region, accountId));
                case "DescribeProvisioningArtifact" -> describeProvisioningArtifact(request);
                case "AcceptPortfolioShare" -> empty(() -> service.acceptPortfolioShare(text(request, "PortfolioId")));
                case "DeletePortfolioShare" -> deletePortfolioShare(request);
                case "RejectPortfolioShare" -> empty(() -> service.rejectPortfolioShare(text(request, "PortfolioId")));
                case "AssociateBudgetWithResource" -> empty(() -> service.associateBudgetWithResource(
                text(request, "BudgetName"), text(request, "ResourceId")));
                case "AssociatePrincipalWithPortfolio" -> empty(() -> service.associatePrincipal(
                text(request, "PortfolioId"), text(request, "PrincipalARN"), text(request, "PrincipalType")));
                case "AssociateServiceActionWithProvisioningArtifact" -> empty(() -> service.associateServiceActionWithProvisioningArtifact(
                text(request, "ProductId"), text(request, "ProvisioningArtifactId"), text(request, "ServiceActionId")));
                case "BatchAssociateServiceActionWithProvisioningArtifact" -> batchAssociateServiceActionWithProvisioningArtifact(request);
                case "BatchDisassociateServiceActionFromProvisioningArtifact" -> batchDisassociateServiceActionFromProvisioningArtifact(request);
                case "CreateConstraint" -> createConstraintResponse(request, region, accountId);
                case "CreateProvisionedProductPlan" -> createProvisionedProductPlan(request, region, accountId);
                case "CreateServiceAction" -> createServiceActionResponse(service.createServiceAction(request));
                case "DeleteConstraint" -> empty(() -> service.deleteConstraint(text(request, "Id")));
                case "DeleteProvisionedProductPlan" -> empty(() -> service.deleteProvisionedProductPlan(text(request, "PlanId")));
                case "DeleteProvisioningArtifact" -> empty(() -> service.deleteProvisioningArtifact(
                text(request, "ProductId"), text(request, "ProvisioningArtifactId")));
                case "DeleteServiceAction" -> empty(() -> service.deleteServiceAction(text(request, "Id")));
                case "DescribeConstraint" -> describeConstraint(request);
                case "DescribeProductView" -> describeProductView(request);
                case "DescribeProvisionedProduct" -> describeProvisionedProduct(request);
                case "DescribeProvisionedProductPlan" -> describeProvisionedProductPlan(request);
                case "DescribeProvisioningParameters" -> describeProvisioningParameters(request);
                case "DescribeRecord" -> describeRecord(request);
                case "DescribeServiceAction" -> serviceActionResponse(service.describeServiceAction(text(request, "Id")));
                case "DescribeServiceActionExecutionParameters" -> describeServiceActionExecutionParameters(request);
                case "DisableAWSOrganizationsAccess" -> empty(() -> {});
                case "DisassociateBudgetFromResource" -> empty(() -> service.disassociateBudgetFromResource(
                text(request, "BudgetName"), text(request, "ResourceId")));
                case "DisassociatePrincipalFromPortfolio" -> empty(() -> service.disassociatePrincipal(
                text(request, "PortfolioId"), text(request, "PrincipalARN")));
                case "DisassociateServiceActionFromProvisioningArtifact" -> empty(() -> service.disassociateServiceActionFromProvisioningArtifact(
                text(request, "ProductId"), text(request, "ProvisioningArtifactId"), text(request, "ServiceActionId")));
                case "EnableAWSOrganizationsAccess" -> Response.ok(objectMapper.createObjectNode()).build();
                case "ExecuteProvisionedProductPlan" -> executeProvisionedProductPlan(request);
                case "ExecuteProvisionedProductServiceAction" -> executeProvisionedProductServiceAction(request, region, accountId);
                case "GetAWSOrganizationsAccessStatus" -> getAWSOrganizationsAccessStatus();
                case "GetProvisionedProductOutputs" -> getProvisionedProductOutputs(request);
                case "ImportAsProvisionedProduct" -> importAsProvisionedProduct(request, region, accountId);
                case "ListAcceptedPortfolioShares" -> listPortfolios(region, accountId);
                case "ListBudgetsForResource" -> listBudgetsForResource(text(request, "ResourceId"));
                case "ListConstraintsForPortfolio" -> listConstraintsForPortfolio(text(request, "PortfolioId"), text(request, "ProductId"));
                case "ListLaunchPaths" -> listLaunchPaths(request);
                case "ListOrganizationPortfolioAccess" -> listOrganizationPortfolioAccess(request);
                case "ListPortfolioAccess" -> listPortfolioAccess(request);
                case "ListPrincipalsForPortfolio" -> listPrincipalsForPortfolio(text(request, "PortfolioId"));
                case "ListProvisionedProductPlans" -> listProvisionedProductPlans(request);
                case "ListProvisioningArtifactsForServiceAction" -> listProvisioningArtifactsForServiceAction(request);
                case "ListRecordHistory" -> listRecordHistory();
                case "ListResourcesForTagOption" -> listResourcesForTagOption(request);
                case "ListServiceActions" -> listServiceActions();
                case "ListServiceActionsForProvisioningArtifact" -> listServiceActionsForProvisioningArtifact(request);
                case "ListStackInstancesForProvisionedProduct" -> listStackInstancesForProvisionedProduct(request);
                case "NotifyProvisionProductEngineWorkflowResult" -> empty(() -> service.notifyProvisionProductEngineWorkflowResult(request));
                case "NotifyTerminateProvisionedProductEngineWorkflowResult" -> empty(() ->
                service.notifyTerminateProvisionedProductEngineWorkflowResult(request));
                case "NotifyUpdateProvisionedProductEngineWorkflowResult" -> empty(() -> service.notifyUpdateProvisionedProductEngineWorkflowResult(request));
                case "ScanProvisionedProducts" -> scanProvisionedProducts(request);
                case "UpdateConstraint" -> updateConstraint(request, region, accountId);
                case "UpdateProvisionedProduct" -> updateProvisionedProduct(request, region, accountId);
                case "UpdateProvisionedProductProperties" -> updateProvisionedProductProperties(request);
                case "UpdateServiceAction" -> updateServiceAction(request);
                case "CreateProvisioningArtifact" -> createProvisioningArtifact(request, region, accountId);
                case "DescribeCopyProductStatus" -> describeCopyProductStatus(request);
                case "TerminateProvisionedProduct" -> terminateProvisionedProduct(request, region, accountId);
                case "UpdateProvisioningArtifact" -> updateProvisioningArtifact(request);
                default -> Response.status(400).entity(new AwsErrorResponse(
                        "InvalidParametersException", "Operation " + action + " is not supported.")).build();
            };
        } catch (AwsException e) {
            return Response.status(e.getHttpStatus())
                    .entity(new AwsErrorResponse(e.jsonType(), e.getMessage())).build();
        } catch (Exception e) {
            LOG.errorf(e, "Service Catalog error processing %s", action);
            return Response.status(500).entity(new AwsErrorResponse("InternalFailure", e.getMessage())).build();
        }
    }

    /**
     * Pages one Service Catalog listing with the bounds the model pins on it: {@code PageSize} of 0 means
     * "no size given", the page defaults to and caps at 100, the minted cursor is a {@code PageToken} the
     * model bounds at 2,024 characters, and every refusal is the service's only modeled page error.
     */
    private Response pagedListing(JsonNode request, String listKey, List<ObjectNode> rows,
                                  Function<ObjectNode, String> cursorOf, String namespace) {
        Integer pageSize = Pagination.parseMaxResults(request, "PageSize", "InvalidParametersException");
        if (pageSize != null && pageSize == 0) {
            pageSize = null;
        }
        String pageToken = Pagination.parseNextToken(request, "PageToken", "InvalidParametersException");
        PaginatedResult<ObjectNode> page = Pagination.paginate(rows, cursorOf, pageSize, pageToken,
                100, 100, 2024, "InvalidParametersException", namespace);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray(listKey);
        page.items().forEach(details::add);
        if (page.nextToken() != null) {
            response.put("NextPageToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response listPortfolios(JsonNode request, String region, String accountId) {
        return pagedListing(request, "PortfolioDetails", service.listPortfolios(region, accountId),
                item -> text(item, "Id"), "ListPortfolios:" + accountId + ":" + region);
    }

    private Response listPortfolios(String region, String accountId) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray("PortfolioDetails");
        service.listPortfolios(region, accountId).forEach(details::add);
        return Response.ok(response).build();
    }

    /** A portfolio's detail, with its tags beside it, as DescribePortfolio and UpdatePortfolio answer them. */
    private Response portfolioResponse(ObjectNode portfolio) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("PortfolioDetail", portfolio);
        if (portfolio.has("Tags")) {
            response.set("Tags", portfolio.get("Tags").deepCopy());
        }
        return Response.ok(response).build();
    }

    private Response listProducts() {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray("ProductViewDetails");
        service.listProducts().forEach(product -> details.add(productView(product)));
        return Response.ok(response).build();
    }

    private Response searchProducts(JsonNode request, String region, String accountId) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("ProductViewSummaries");
        service.searchProducts(request, region, accountId).forEach(product ->
                summaries.add(productView(product).path("ProductViewSummary")));
        return Response.ok(response).build();
    }

    private Response provisioningArtifacts(String productId) {
        ObjectNode product = service.describeProduct(productId);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode artifacts = response.putArray("ProvisioningArtifactDetails");
        JsonNode ids = product.path("ProvisioningArtifactIds");
        JsonNode names = product.path("ProvisioningArtifactNames");
        for (int i = 0; i < ids.size(); i++) {
            artifacts.add(objectMapper.createObjectNode().put("Id", JsonNodes.asText(ids.get(i)))
                    .put("Name", i < names.size() ? JsonNodes.asText(names.get(i)) : "")
                    .put("Active", true).put("Type", "CLOUD_FORMATION_TEMPLATE"));
        }
        return Response.ok(response).build();
    }

    private Response provisionProduct(JsonNode request, String region, String accountId) {
        ObjectNode detail = service.provisionProduct(request, region, accountId);
        return recordResponse(detail);
    }

    private Response searchProvisionedProducts(JsonNode request) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode products = response.putArray("ProvisionedProducts");
        service.searchProvisionedProducts(request).forEach(products::add);
        response.put("TotalResultsCount", products.size());
        return Response.ok(response).build();
    }

    private Response productResponse(ObjectNode product) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ProductViewDetail", productView(product));
        // DescribeProductAsAdmin and UpdateProduct answer the product's tags beside its view.
        if (product.has("Tags")) {
            response.set("Tags", product.get("Tags").deepCopy());
        }
        ArrayNode artifacts = response.putArray("ProvisioningArtifactDetails");
        JsonNode ids = product.path("ProvisioningArtifactIds");
        JsonNode names = product.path("ProvisioningArtifactNames");
        for (int i = 0; i < ids.size(); i++) {
            artifacts.add(objectMapper.createObjectNode().put("Id", JsonNodes.asText(ids.get(i)))
                    .put("Name", i < names.size() ? JsonNodes.asText(names.get(i)) : "")
                    .put("Active", true).put("Type", "CLOUD_FORMATION_TEMPLATE"));
        }
        return Response.ok(response).build();
    }

    private ObjectNode productView(ObjectNode product) {
        ObjectNode summary = product.deepCopy();
        summary.put("ProductId", JsonNodes.asText(product.path("Id")));
        ObjectNode view = objectMapper.createObjectNode();
        view.set("ProductViewSummary", summary);
        view.put("Status", "AVAILABLE");
        return view;
    }

    private Response listTagOptions() {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray("TagOptionDetails");
        service.listTagOptions().forEach(details::add);
        return Response.ok(response).build();
    }

    private Response tagOptionResponse(ObjectNode option) {
        return Response.ok(objectMapper.createObjectNode().set("TagOptionDetail", option)).build();
    }

    private Response shareResponse(ObjectNode share) {
        return Response.ok(objectMapper.createObjectNode()
                .put("PortfolioShareToken", JsonNodes.asText(share.path("PortfolioShareToken")))
                .put("Status", JsonNodes.asText(share.path("Status")))).build();
    }

    private Response shareStatusResponse(ObjectNode share) {
        return Response.ok(objectMapper.createObjectNode()
                .put("PortfolioShareToken", JsonNodes.asText(share.path("PortfolioShareToken")))
                .put("Status", JsonNodes.asText(share.path("Status")))).build();
    }

    private Response empty(Runnable operation) {
        operation.run();
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private Response describeProductForUser(JsonNode request) {
        String id = text(request, "Id");
        if (id == null || id.isBlank()) {
            id = text(request, "Name");
        }
        ObjectNode product = service.describeProduct(id);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ProductViewSummary", productView(product).path("ProductViewSummary"));
        ArrayNode artifacts = response.putArray("ProvisioningArtifacts");
        JsonNode ids = product.path("ProvisioningArtifactIds");
        JsonNode names = product.path("ProvisioningArtifactNames");
        for (int i = 0; i < ids.size(); i++) {
            artifacts.add(objectMapper.createObjectNode()
                    .put("Id", JsonNodes.asText(ids.get(i)))
                    .put("Name", i < names.size() ? JsonNodes.asText(names.get(i)) : "")
                    .put("CreatedTime", JsonNodes.asDouble(product.path("CreatedTime"), 0.0)));
        }
        return Response.ok(response).build();
    }

    private Response describePortfolioShares(JsonNode request, String region, String accountId) {
        String portfolioId = text(request, "PortfolioId");
        String type = text(request, "Type");
        // Validated only when supplied: botocore marks Type required, but this emulator has
        // always treated it as an optional filter and tests pin that leniency (lesson 3's
        // territory). What matters here is that a supplied value is a real share type
        // rather than silently filtering everything out.
        if (type != null) {
            ServiceCatalogService.requireEnum(type, "Type",
                    ServiceCatalogService.DESCRIBE_PORTFOLIO_SHARE_TYPES);
        }
        // The type and principal together are what the share store keys a row under, so they are the only
        // cursor unique per row: the modeled OrganizationNode.Value pattern takes an account id under every
        // node type, so one id can sit under two share types, and either half alone would put two shares
        // on one cursor and drop the second past every page.
        // The filter the token was minted under belongs in the namespace for the same reason: a cursor
        // read back against a different filter names a position in a listing the caller is not walking,
        // and every ACCOUNT cursor sorts before an ORGANIZATIONAL_UNIT one, so the resume would answer an
        // empty final page while account shares are still unread. PageSize stays out of it, so a caller
        // may shrink or grow the page between requests.
        String filter = type == null ? "ALL" : type;
        return pagedListing(request, "PortfolioShareDetails",
                service.describePortfolioShares(portfolioId, type),
                item -> text(item, "Type") + ":" + text(item, "PrincipalId"),
                "DescribePortfolioShares:" + accountId + ":" + region + ":" + portfolioId + ":" + filter);
    }

    private Response listPortfoliosForProduct(String productId) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray("PortfolioDetails");
        service.listPortfoliosForProduct(productId).forEach(details::add);
        return Response.ok(response).build();
    }

    private Response copyProductResponse(String token) {
        return Response.ok(objectMapper.createObjectNode().put("CopyProductToken", token)).build();
    }

    private Response describeProvisioningArtifact(JsonNode request) {
        String artifactId = text(request, "ProvisioningArtifactId");
        String productId = text(request, "ProductId");
        String artifactName = text(request, "ProvisioningArtifactName");
        ObjectNode product = service.describeProduct(productId != null ? productId : artifactId);
        JsonNode ids = product.path("ProvisioningArtifactIds");
        JsonNode names = product.path("ProvisioningArtifactNames");
        int index = -1;
        if (artifactId != null) {
            for (int i = 0; i < ids.size(); i++) {
                if (artifactId.equals(JsonNodes.asText(ids.get(i)))) {
                    index = i;
                    break;
                }
            }
        } else if (artifactName != null) {
            for (int i = 0; i < names.size(); i++) {
                if (artifactName.equals(JsonNodes.asText(names.get(i)))) {
                    index = i;
                    break;
                }
            }
        }
        if (index < 0) {
            throw new AwsException("ResourceNotFoundException",
                    "Unknown provisioning artifact: " + (artifactId != null ? artifactId : artifactName), 400);
        }
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("Id", JsonNodes.asText(ids.get(index)));
        detail.put("Name", index < names.size() ? JsonNodes.asText(names.get(index)) : "");
        detail.put("Type", "CLOUD_FORMATION_TEMPLATE");
        detail.put("CreatedTime", JsonNodes.asDouble(product.path("CreatedTime"), 0.0));
        detail.put("Active", true);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ProvisioningArtifactDetail", detail);
        response.put("Status", "AVAILABLE");
        return Response.ok(response).build();
    }

    private Response deletePortfolioShare(JsonNode request) {
        String token = service.deletePortfolioShare(request);
        ObjectNode response = objectMapper.createObjectNode();
        if (token != null) {
            response.put("PortfolioShareToken", token);
        }
        return Response.ok(response).build();
    }

    private Response batchAssociateServiceActionWithProvisioningArtifact(JsonNode request) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode failed = response.putArray("FailedServiceActionAssociations");
        service.batchAssociateServiceActionWithProvisioningArtifact(request).forEach(failed::add);
        return Response.ok(response).build();
    }

    private Response batchDisassociateServiceActionFromProvisioningArtifact(JsonNode request) {
        ObjectNode response = objectMapper.createObjectNode();
        List<ObjectNode> failures = service.batchDisassociateServiceActionFromProvisioningArtifact(request);
        if (!failures.isEmpty()) {
            ArrayNode failed = response.putArray("FailedServiceActionAssociations");
            failures.forEach(failed::add);
        }
        return Response.ok(response).build();
    }

    private Response createConstraintResponse(JsonNode request, String region, String accountId) {
        ObjectNode constraint = service.createConstraint(request, region, accountId);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ConstraintDetail", constraint);
        response.set("ConstraintParameters", request.path("Parameters"));
        response.put("Status", "AVAILABLE");
        return Response.ok(response).build();
    }

    private Response createProvisionedProductPlan(JsonNode request, String region, String accountId) {
        ObjectNode plan = service.createProvisionedProductPlan(request, region, accountId);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("PlanId", JsonNodes.asText(plan.path("PlanId")));
        response.put("PlanName", JsonNodes.asText(plan.path("PlanName")));
        response.put("ProvisionProductId", JsonNodes.asText(plan.path("ProvisionProductId")));
        response.put("ProvisionedProductName", JsonNodes.asText(plan.path("ProvisionedProductName")));
        response.put("ProvisioningArtifactId", JsonNodes.asText(plan.path("ProvisioningArtifactId")));
        return Response.ok(response).build();
    }

    private Response createServiceActionResponse(ObjectNode action) {
        ObjectNode summary = objectMapper.createObjectNode();
        summary.put("Id", JsonNodes.asText(action.path("Id")));
        summary.put("Name", JsonNodes.asText(action.path("Name")));
        summary.put("DefinitionType", JsonNodes.asText(action.path("DefinitionType")));
        summary.put("Description", JsonNodes.asText(action.path("Description")));
        ObjectNode detail = objectMapper.createObjectNode();
        detail.set("Definition", action.path("Definition"));
        detail.set("ServiceActionSummary", summary);
        return Response.ok(objectMapper.createObjectNode().set("ServiceActionDetail", detail)).build();
    }

    private Response describeConstraint(JsonNode request) {
        ObjectNode constraint = service.describeConstraint(text(request, "Id"));
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("ConstraintId", JsonNodes.asText(constraint.path("ConstraintId")));
        detail.put("Description", JsonNodes.asText(constraint.path("Description")));
        detail.put("Owner", JsonNodes.asText(constraint.path("Owner")));
        detail.put("PortfolioId", JsonNodes.asText(constraint.path("PortfolioId")));
        detail.put("ProductId", JsonNodes.asText(constraint.path("ProductId")));
        detail.put("Type", JsonNodes.asText(constraint.path("Type")));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ConstraintDetail", detail);
        response.put("Status", "AVAILABLE");
        return Response.ok(response).build();
    }

    private Response describeProductView(JsonNode request) {
        String id = text(request, "Id");
        if (id == null || id.isBlank()) {
            throw new AwsException("InvalidParametersException", "Id is required", 400);
        }
        ObjectNode product = service.describeProduct(id);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ProductViewSummary", productView(product).path("ProductViewSummary"));
        ArrayNode artifacts = response.putArray("ProvisioningArtifacts");
        JsonNode ids = product.path("ProvisioningArtifactIds");
        JsonNode names = product.path("ProvisioningArtifactNames");
        for (int i = 0; i < ids.size(); i++) {
            artifacts.add(objectMapper.createObjectNode()
                    .put("Id", JsonNodes.asText(ids.get(i)))
                    .put("Name", i < names.size() ? JsonNodes.asText(names.get(i)) : "")
                    .put("CreatedTime", JsonNodes.asDouble(product.path("CreatedTime"), 0.0)));
        }
        return Response.ok(response).build();
    }

    private Response describeProvisionedProduct(JsonNode request) {
        ObjectNode detail = service.describeProvisionedProduct(text(request, "Id"), text(request, "Name"));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ProvisionedProductDetail", detail);
        return Response.ok(response).build();
    }

    private Response describeProvisionedProductPlan(JsonNode request) {
        ObjectNode plan = service.describeProvisionedProductPlan(text(request, "PlanId"));
        ObjectNode details = objectMapper.createObjectNode();
        details.put("PlanId", JsonNodes.asText(plan.path("Id")));
        if (plan.has("PlanName")) {
            details.put("PlanName", JsonNodes.asText(plan.get("PlanName")));
        }
        if (plan.has("ProductId")) {
            details.put("ProductId", JsonNodes.asText(plan.get("ProductId")));
        }
        if (plan.has("ProvisionProductId")) {
            details.put("ProvisionProductId", JsonNodes.asText(plan.get("ProvisionProductId")));
        }
        if (plan.has("ProvisionedProductName")) {
            details.put("ProvisionProductName", JsonNodes.asText(plan.get("ProvisionedProductName")));
        }
        if (plan.has("ProvisioningArtifactId")) {
            details.put("ProvisioningArtifactId", JsonNodes.asText(plan.get("ProvisioningArtifactId")));
        }
        if (plan.has("CreatedTime")) {
            details.put("CreatedTime", JsonNodes.asDouble(plan.get("CreatedTime"), 0.0));
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ProvisionedProductPlanDetails", details);
        return Response.ok(response).build();
    }

    private Response describeProvisioningParameters(JsonNode request) {
        ObjectNode product = service.describeProvisioningParameters(request);
        ObjectNode response = objectMapper.createObjectNode();
        JsonNode storedParams = product.path("ProvisioningArtifactParameters");
        if (storedParams.isArray() && !storedParams.isEmpty()) {
            ArrayNode params = response.putArray("ProvisioningArtifactParameters");
            for (JsonNode param : storedParams) {
                ObjectNode p = objectMapper.createObjectNode();
                if (param.has("Name")) {
                    p.put("ParameterKey", JsonNodes.asText(param.get("Name")));
                }
                if (param.has("Description")) {
                    p.put("Description", JsonNodes.asText(param.get("Description")));
                }
                if (param.has("Type")) {
                    p.put("ParameterType", JsonNodes.asText(param.get("Type")));
                }
                params.add(p);
            }
        }
        return Response.ok(response).build();
    }

    private Response describeRecord(JsonNode request) {
        ObjectNode record = service.describeRecord(text(request, "Id"));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("RecordDetail", record);
        return Response.ok(response).build();
    }

    private Response recordResponse(ObjectNode result) {
        ObjectNode record = service.describeRecord(JsonNodes.asText(result.path("RecordId")));
        return Response.ok(objectMapper.createObjectNode().set("RecordDetail", record)).build();
    }

    private Response describeServiceActionExecutionParameters(JsonNode request) {
        service.describeServiceActionExecutionParameters(
                text(request, "ProvisionedProductId"), text(request, "ServiceActionId"));
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("ServiceActionParameters");
        return Response.ok(response).build();
    }

    private Response executeProvisionedProductPlan(JsonNode request) {
        ObjectNode record = service.executeProvisionedProductPlan(request);
        return Response.ok(objectMapper.createObjectNode().set("RecordDetail", record)).build();
    }

    private Response executeProvisionedProductServiceAction(JsonNode request, String region, String accountId) {
        ObjectNode product = service.executeProvisionedProductServiceAction(request, region, accountId);
        return recordResponse(product);
    }

    private Response getAWSOrganizationsAccessStatus() {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("AccessStatus", "ENABLED");
        return Response.ok(response).build();
    }

    private Response getProvisionedProductOutputs(JsonNode request) {
        service.getProvisionedProductOutputs(request);
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("Outputs");
        return Response.ok(response).build();
    }

    private Response importAsProvisionedProduct(JsonNode request, String region, String accountId) {
        ObjectNode detail = service.importAsProvisionedProduct(request, region, accountId);
        return recordResponse(detail);
    }

    private Response listBudgetsForResource(String resourceId) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode budgets = response.putArray("Budgets");
        service.listBudgetsForResource(resourceId).forEach(assoc ->
                budgets.add(objectMapper.createObjectNode().put("BudgetName", text(assoc, "BudgetName"))));
        return Response.ok(response).build();
    }

    private Response listConstraintsForPortfolio(String portfolioId, String productId) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray("ConstraintDetails");
        service.listConstraintsForPortfolio(portfolioId, productId).forEach(details::add);
        return Response.ok(response).build();
    }

    private Response listLaunchPaths(JsonNode request) {
        String productId = text(request, "ProductId");
        if (productId == null || productId.isBlank()) {
            throw new AwsException("InvalidParametersException", "ProductId is required", 400);
        }
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("LaunchPathSummaries");
        service.listPortfoliosForProduct(productId).forEach(portfolio -> {
            ObjectNode summary = objectMapper.createObjectNode();
            summary.put("Id", JsonNodes.asText(portfolio.path("Id")));
            summary.put("Name", JsonNodes.asText(portfolio.path("DisplayName")));
            if (portfolio.has("Tags")) {
                summary.set("Tags", portfolio.get("Tags").deepCopy());
            }
            summaries.add(summary);
        });
        return Response.ok(response).build();
    }

    private Response listOrganizationPortfolioAccess(JsonNode request) {
        String nodeType = text(request, "OrganizationNodeType");
        if (nodeType == null || nodeType.isBlank()) {
            throw new AwsException("InvalidParametersException", "OrganizationNodeType is required", 400);
        }
        ServiceCatalogService.requireEnum(nodeType, "OrganizationNodeType",
                ServiceCatalogService.ORGANIZATION_NODE_TYPES);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode nodes = response.putArray("OrganizationNodes");
        service.describePortfolioShares(text(request, "PortfolioId"), nodeType).forEach(share -> {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Type", JsonNodes.asText(share.path("Type")));
            node.put("Value", JsonNodes.asText(share.path("PrincipalId")));
            nodes.add(node);
        });
        return Response.ok(response).build();
    }

    private Response listPortfolioAccess(JsonNode request) {
        String portfolioId = text(request, "PortfolioId");
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode ids = response.putArray("AccountIds");
        service.listPortfolioAccess(portfolioId, text(request, "OrganizationParentId")).forEach(ids::add);
        return Response.ok(response).build();
    }

    private Response listPrincipalsForPortfolio(String portfolioId) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode principals = response.putArray("Principals");
        service.listPrincipalsForPortfolio(portfolioId).forEach(principals::add);
        return Response.ok(response).build();
    }

    private Response listProvisionedProductPlans(JsonNode request) {
        String provisionProductId = text(request, "ProvisionProductId");
        int pageSize = 20;
        JsonNode pageSizeNode = request.get("PageSize");
        if (pageSizeNode != null && pageSizeNode.isInt()) {
            pageSize = Math.max(0, Math.min(20, JsonNodes.asInt(pageSizeNode, 0)));
        }
        String pageToken = text(request, "PageToken");
        int offset = parsePageToken(pageToken);

        List<ObjectNode> all = service.listProvisionedProductPlans(provisionProductId);
        List<ObjectNode> page = all.stream().skip(offset).limit(pageSize).toList();

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode plans = response.putArray("ProvisionedProductPlans");
        for (ObjectNode product : page) {
            ObjectNode plan = objectMapper.createObjectNode();
            plan.put("PlanId", text(product, "Id"));
            plan.put("PlanName", text(product, "PlanName"));
            plan.put("PlanType", "CLOUDFORMATION");
            plan.put("ProvisionProductId", text(product, "ProvisionProductId"));
            plan.put("ProvisionProductName", text(product, "ProvisionedProductName"));
            plan.put("ProvisioningArtifactId", text(product, "ProvisioningArtifactId"));
            plans.add(plan);
        }
        int nextOffset = offset + page.size();
        if (nextOffset < all.size()) {
            response.put("NextPageToken", String.valueOf(nextOffset));
        }
        return Response.ok(response).build();
    }

    private static int parsePageToken(String pageToken) {
        if (pageToken == null || pageToken.isBlank()) {
            return 0;
        }
        try {
            int offset = Integer.parseInt(pageToken);
            if (offset < 0) {
                throw new AwsException("InvalidParametersException", "Invalid PageToken: " + pageToken, 400);
            }
            return offset;
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParametersException", "Invalid PageToken: " + pageToken, 400);
        }
    }

    private Response listProvisioningArtifactsForServiceAction(JsonNode request) {
        String serviceActionId = text(request, "ServiceActionId");
        if (serviceActionId == null || serviceActionId.isBlank()) {
            throw new AwsException("InvalidParametersException", "ServiceActionId is required", 400);
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("ProvisioningArtifactViews");
        return Response.ok(response).build();
    }

    private Response listRecordHistory() {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray("RecordDetails");
        service.listRecordHistory().forEach(source -> {
            ObjectNode record = objectMapper.createObjectNode();
            boolean storedRecord = source.hasNonNull("RecordId");
            record.put("ProvisionedProductId", JsonNodes.asText(source.path(storedRecord ? "ProvisionedProductId" : "Id")));
            record.put("ProvisionedProductName", JsonNodes.asText(source.path(storedRecord ? "ProvisionedProductName" : "Name")));
            String productType = JsonNodes.asText(source.path(storedRecord ? "ProvisionedProductType" : "Type"), null);
            if (productType != null) {
                record.put("ProvisionedProductType", productType);
            }
            record.put("ProductId", JsonNodes.asText(source.path("ProductId")));
            record.put("ProvisioningArtifactId", JsonNodes.asText(source.path("ProvisioningArtifactId")));
            record.put("CreatedTime", JsonNodes.asDouble(source.path("CreatedTime"), 0.0));
            record.put("Status", storedRecord ? JsonNodes.asText(source.path("Status")) : "SUCCEEDED");
            if (storedRecord) {
                record.put("RecordId", JsonNodes.asText(source.path("RecordId")));
                record.put("RecordType", JsonNodes.asText(source.path("RecordType")));
                if (source.hasNonNull("UpdatedTime")) {
                    record.put("UpdatedTime", JsonNodes.asDouble(source.path("UpdatedTime"), 0.0));
                }
            }
            details.add(record);
        });
        return Response.ok(response).build();
    }

    private Response listResourcesForTagOption(JsonNode request) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = response.putArray("ResourceDetails");
        service.listResourcesForTagOption(text(request, "TagOptionId"), text(request, "ResourceType")).forEach(details::add);
        return Response.ok(response).build();
    }

    private Response listServiceActions() {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("ServiceActionSummaries");
        service.listServiceActions().forEach(action -> {
            ObjectNode summary = objectMapper.createObjectNode();
            summary.put("Id", JsonNodes.asText(action.path("Id")));
            if (action.has("Name")) {
                summary.put("Name", JsonNodes.asText(action.get("Name")));
            }
            if (action.has("Description")) {
                summary.put("Description", JsonNodes.asText(action.get("Description")));
            }
            summary.put("DefinitionType", "SSM_AUTOMATION");
            summaries.add(summary);
        });
        return Response.ok(response).build();
    }

    private Response listServiceActionsForProvisioningArtifact(JsonNode request) {
        String productId = text(request, "ProductId");
        if (productId == null || productId.isBlank()) {
            throw new AwsException("InvalidParametersException", "ProductId is required", 400);
        }
        String artifactId = text(request, "ProvisioningArtifactId");
        if (artifactId == null || artifactId.isBlank()) {
            throw new AwsException("InvalidParametersException", "ProvisioningArtifactId is required", 400);
        }
        ObjectNode product = service.describeProduct(productId);
        JsonNode ids = product.path("ProvisioningArtifactIds");
        boolean found = false;
        for (JsonNode id : ids) {
            if (artifactId.equals(JsonNodes.asText(id))) {
                found = true;
                break;
            }
        }
        if (!found) {
            throw new AwsException("ResourceNotFoundException",
                    "Unknown provisioning artifact: " + artifactId, 400);
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("ServiceActionSummaries");
        return Response.ok(response).build();
    }

    private Response listStackInstancesForProvisionedProduct(JsonNode request) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode instances = response.putArray("StackInstances");
        service.listStackInstancesForProvisionedProduct(text(request, "ProvisionedProductId")).forEach(instances::add);
        return Response.ok(response).build();
    }

    private Response scanProvisionedProducts(JsonNode request) {
        List<ObjectNode> all = service.scanProvisionedProducts();
        int pageSize = JsonNodes.asInt(request.path("PageSize"), 0);
        String pageToken = text(request, "PageToken");
        int offset = parsePageToken(pageToken);
        int start = Math.min(offset, all.size());
        int end = pageSize > 0 ? Math.min(start + pageSize, all.size()) : all.size();
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode products = response.putArray("ProvisionedProducts");
        for (int i = start; i < end; i++) {
            products.add(all.get(i));
        }
        if (end < all.size()) {
            response.put("NextPageToken", String.valueOf(end));
        }
        return Response.ok(response).build();
    }

    private Response updateConstraint(JsonNode request, String region, String accountId) {
        String id = text(request, "Id");
        ObjectNode constraint = service.updateConstraint(id, request);
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("ConstraintId", id);
        if (constraint.has("Description")) {
            detail.put("Description", JsonNodes.asText(constraint.get("Description")));
        }
        detail.put("Owner", accountId);
        detail.put("PortfolioId", text(constraint, "PortfolioId"));
        detail.put("ProductId", text(constraint, "ProductId"));
        detail.put("Type", text(constraint, "Type"));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ConstraintDetail", detail);
        if (constraint.has("Parameters")) {
            response.set("ConstraintParameters", constraint.get("Parameters"));
        }
        response.put("Status", "AVAILABLE");
        return Response.ok(response).build();
    }

    private Response updateProvisionedProduct(JsonNode request, String region, String accountId) {
        ObjectNode product = service.updateProvisionedProduct(request, region, accountId);
        return recordResponse(product);
    }

    private Response updateProvisionedProductProperties(JsonNode request) {
        ObjectNode result = service.updateProvisionedProductProperties(text(request, "ProvisionedProductId"), request);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ProvisionedProductId", JsonNodes.asText(result.path("Id")));
        response.set("ProvisionedProductProperties", result.path("ProvisionedProductProperties"));
        response.put("RecordId", JsonNodes.asText(result.path("RecordId")));
        response.put("Status", "SUCCEEDED");
        return Response.ok(response).build();
    }

    private Response updateServiceAction(JsonNode request) {
        return serviceActionResponse(service.updateServiceAction(text(request, "Id"), request));
    }

    private Response serviceActionResponse(ObjectNode action) {
        ObjectNode summary = objectMapper.createObjectNode();
        summary.put("Id", JsonNodes.asText(action.path("Id")));
        if (action.has("Name")) {
            summary.put("Name", JsonNodes.asText(action.get("Name")));
        }
        if (action.has("Description")) {
            summary.put("Description", JsonNodes.asText(action.get("Description")));
        }
        summary.put("DefinitionType", "SSM_AUTOMATION");
        ObjectNode detail = objectMapper.createObjectNode();
        detail.set("ServiceActionSummary", summary);
        if (action.has("Definition")) {
            detail.set("Definition", action.get("Definition"));
        }
        return Response.ok(objectMapper.createObjectNode().set("ServiceActionDetail", detail)).build();
    }

    private Response createProvisioningArtifact(JsonNode request, String region, String accountId) {
        ObjectNode detail = service.createProvisioningArtifact(request, region, accountId);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ProvisioningArtifactDetail", detail);
        response.put("Status", "AVAILABLE");
        return Response.ok(response).build();
    }

    private Response describeCopyProductStatus(JsonNode request) {
        String token = text(request, "CopyProductToken");
        ObjectNode record = service.describeCopyProductStatus(token);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("CopyProductStatus", JsonNodes.asText(record.path("Status"), "SUCCEEDED"));
        String targetProductId = JsonNodes.asText(record.path("TargetProductId"), "");
        if (!targetProductId.isEmpty()) {
            response.put("TargetProductId", targetProductId);
        }
        return Response.ok(response).build();
    }

    private Response terminateProvisionedProduct(JsonNode request, String region, String accountId) {
        ObjectNode product = service.terminateProvisionedProduct(request, region, accountId);
        return recordResponse(product);
    }

    private Response updateProvisioningArtifact(JsonNode request) {
        String productId = text(request, "ProductId");
        String artifactId = text(request, "ProvisioningArtifactId");
        ObjectNode detail = service.updateProvisioningArtifact(productId, artifactId, request);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ProvisioningArtifactDetail", detail);
        response.put("Status", "AVAILABLE");
        return Response.ok(response).build();
    }
}
