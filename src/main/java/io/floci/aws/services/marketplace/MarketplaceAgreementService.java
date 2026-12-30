package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.marketplace.model.AgreementProposalContext;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@ApplicationScoped
public class MarketplaceAgreementService implements Resettable {
    // The regions AWS publishes an Agreement endpoint in, across partitions (botocore endpoints.json).
    private static final Set<String> REGIONS = Set.of(
            "us-east-1", "us-iso-east-1", "us-isob-east-1", // partition-literal: AWS's endpoint regions
            "us-isof-south-1", "eusc-de-east-1"); // partition-literal: AWS's endpoint regions
    private static final String CATALOG = "AWSMarketplace";
    private static final Pattern PROPOSAL_ID = Pattern.compile("(at-|ap-)[A-Za-z0-9]+");
    private static final Pattern CLIENT_TOKEN = Pattern.compile("[a-zA-Z0-9-]{1,64}");
    private static final Set<String> REQUEST_STATUSES = Set.of(
            "DRAFT", "PENDING_APPROVAL", "APPROVED", "ACCEPTED", "REJECTED", "CANCELLED");
    private static final Set<String> SEARCH_SORTS = Set.of("EndTime", "StartTime", "LastUpdateTime");

    private final ObjectMapper mapper;
    private final AccountAwareStorageBackend<JsonNode> agreements;
    private final AccountAwareStorageBackend<JsonNode> agreementRequests;
    private final AccountAwareStorageBackend<JsonNode> cancellationRequests;
    private final AccountAwareStorageBackend<JsonNode> paymentRequests;
    private final AccountAwareStorageBackend<JsonNode> billingAdjustments;
    private final AccountAwareStorageBackend<JsonNode> catalogEntities;
    private final RequestContext requestContext;

    @Inject
    public MarketplaceAgreementService(StorageFactory factory, ObjectMapper mapper, RequestContext requestContext) {
        this(mapper,
                factory.create("marketplace", "marketplace-agreements.json", type()),
                factory.create("marketplace", "marketplace-agreement-requests.json", type()),
                factory.create("marketplace", "marketplace-cancellation-requests.json", type()),
                factory.create("marketplace", "marketplace-payment-requests.json", type()),
                factory.create("marketplace", "marketplace-billing-adjustments.json", type()),
                factory.create("marketplace", "marketplace-entities.json", type()),
                requestContext);
    }

    MarketplaceAgreementService(ObjectMapper mapper,
                                AccountAwareStorageBackend<JsonNode> agreements,
                                AccountAwareStorageBackend<JsonNode> agreementRequests,
                                AccountAwareStorageBackend<JsonNode> cancellationRequests,
                                AccountAwareStorageBackend<JsonNode> paymentRequests,
                                AccountAwareStorageBackend<JsonNode> billingAdjustments,
                                AccountAwareStorageBackend<JsonNode> catalogEntities,
                                RequestContext requestContext) {
        this.mapper = mapper;
        this.agreements = agreements;
        this.agreementRequests = agreementRequests;
        this.cancellationRequests = cancellationRequests;
        this.paymentRequests = paymentRequests;
        this.billingAdjustments = billingAdjustments;
        this.catalogEntities = catalogEntities;
        this.requestContext = requestContext;
    }

    private static TypeReference<Map<String, JsonNode>> type() {
        return new TypeReference<>() {};
    }

    public JsonNode handle(String action, JsonNode request, String region) {
        validateRegion(region);
        return switch (action) {
            case "AcceptAgreementCancellationRequest" -> acceptCancellation(request);
            case "AcceptAgreementPaymentRequest" -> transitionPayment(request, "APPROVED", null);
            case "AcceptAgreementRequest" -> acceptAgreementRequest(request);
            case "BatchCreateBillingAdjustmentRequest" -> batchCreateBillingAdjustments(request);
            case "CancelAgreement" -> cancelAgreement(request);
            case "CancelAgreementCancellationRequest" -> transitionCancellation(
                    request, "CANCELLED", text(request, "cancellationReason", true));
            case "CancelAgreementPaymentRequest" -> transitionPayment(request, "CANCELLED", null);
            case "CancelAgreementRequest" -> cancelAgreementRequest(request);
            case "CreateAgreementRequest" -> createAgreementRequest(request);
            case "DescribeAgreement" -> describeAgreement(request);
            case "GetAgreementCancellationRequest" -> getCancellation(request);
            case "GetAgreementContacts" -> getAgreementContacts(request);
            case "GetAgreementEntitlements" -> getAgreementEntitlements(request);
            case "GetAgreementPaymentRequest" -> getPayment(request);
            case "GetAgreementRequest" -> getAgreementRequest(request);
            case "GetAgreementRequestTerms" -> getAgreementRequestTerms(request);
            case "GetAgreementTerms" -> getAgreementTerms(request);
            case "GetBillingAdjustmentRequest" -> getBillingAdjustment(request);
            case "ListAgreementCancellationRequests" -> listCancellations(request);
            case "ListAgreementCharges" -> listAgreementCharges(request);
            case "ListAgreementInvoiceLineItems" -> listInvoiceLineItems(request);
            case "ListAgreementPaymentRequests" -> listPayments(request);
            case "ListAgreementRequests" -> listAgreementRequests(request);
            case "ListBillingAdjustmentRequests" -> listBillingAdjustments(request);
            case "RejectAgreementCancellationRequest" -> transitionCancellation(
                    request, "REJECTED", text(request, "rejectionReason", true));
            case "RejectAgreementPaymentRequest" -> transitionPayment(request, "REJECTED", null);
            case "SearchAgreements" -> searchAgreements(request);
            case "SendAgreementCancellationRequest" -> sendCancellation(request);
            case "SendAgreementPaymentRequest" -> sendPayment(request);
            case "UpdatePurchaseOrders" -> updatePurchaseOrders(request);
            default -> null;
        };
    }

    private ObjectNode createAgreementRequest(JsonNode request) {
        String intent = text(request, "intent", true);
        if (!Set.of("NEW", "AMEND", "REPLACE").contains(intent)) {
            throw validation("intent must be NEW, AMEND, or REPLACE.");
        }
        ArrayNode terms = array(request, "requestedTerms", true);
        if (terms.isEmpty() || terms.size() > 30) {
            throw validation("requestedTerms must contain between 1 and 30 terms.");
        }
        String source = text(request, "sourceAgreementIdentifier", false);
        String proposal = text(request, "agreementProposalIdentifier", false);
        if ("NEW".equals(intent) && source != null) {
            throw validation("sourceAgreementIdentifier must not be provided for NEW intent.");
        }
        if (!"NEW".equals(intent) && source == null) {
            throw validation("sourceAgreementIdentifier is required for AMEND and REPLACE intents.");
        }
        if (!"AMEND".equals(intent) && proposal == null) {
            throw validation("agreementProposalIdentifier is required for NEW and REPLACE intents.");
        }
        if (proposal != null && !PROPOSAL_ID.matcher(proposal).matches()) {
            throw validation("agreementProposalIdentifier is invalid.");
        }
        if (source != null) {
            requireAgreement(source);
        }
        String token = text(request, "clientToken", false);
        if (token != null && !CLIENT_TOKEN.matcher(token).matches()) {
            throw validation("clientToken is invalid.");
        }
        if (token != null) {
            for (JsonNode existing : agreementRequests.scan(key -> true)) {
                if (!token.equals(JsonNodes.asText(existing.path("clientToken"), null))) {
                    continue;
                }
                if (!existing.path("_idempotencyRequest").equals(request)) {
                    throw validation("clientToken was already used with different parameters.");
                }
                return createAgreementRequestResponse(existing);
            }
        }
        String id = "ar-" + compactId();
        ObjectNode record = mapper.createObjectNode();
        record.put("agreementRequestId", id);
        record.put("intent", intent);
        record.set("requestedTerms", terms.deepCopy());
        if (source != null) {
            record.put("sourceAgreementIdentifier", source);
        }
        if (proposal != null) {
            record.put("agreementProposalIdentifier", proposal);
        }
        if (token != null) {
            record.put("clientToken", token);
            record.set("_idempotencyRequest", request.deepCopy());
        }
        record.put("createdAt", epoch());
        record.put("status", "DRAFT");
        if (request.hasNonNull("acceptorContact")) {
            if ("AMEND".equals(intent)) {
                throw validation("acceptorContact must not be provided for AMEND intent.");
            }
            JsonNode contact = request.get("acceptorContact");
            if (!contact.isObject() || !text(contact, "firstName", true).matches(".{1,80}")
                    || !text(contact, "lastName", true).matches(".{1,80}")
                    || !text(contact, "companyName", true).matches(".{1,256}")
                    || !text(contact, "countryCode", true).matches("[A-Z]{2}")
                    || !text(contact, "emailAddress", true).matches("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+[.][A-Za-z]{2,}")
                    || contact.get("emailAddress").asString().length() > 255) {
                throw validation("acceptorContact is invalid.");
            }
            copy(request, record, "acceptorContact");
        }
        agreementRequests.put(id, record);
        return createAgreementRequestResponse(record);
    }

    private ObjectNode createAgreementRequestResponse(JsonNode record) {
        ObjectNode out = requestIdentity(record);
        copy(record, out, "createdAt");
        out.put("approvalRequirement", "NOT_REQUIRED");
        ObjectNode charges = out.putObject("chargeSummary");
        charges.put("currencyCode", "USD");
        charges.put("newAgreementValue", "0");
        charges.putArray("expectedCharges");
        charges.putArray("itemizedCharges");
        return out;
    }

    private ObjectNode requireAgreementRequest(JsonNode request) {
        return object(agreementRequests, text(request, "agreementRequestId", true), "Agreement request");
    }

    private ObjectNode requestIdentity(JsonNode record) {
        String status = JsonNodes.asText(record.path("status"));
        ObjectNode summary = mapper.createObjectNode()
                .put("agreementType", "PurchaseAgreement")
                .put("status", "PENDING".equals(status) ? "DRAFT" : status);
        copy(record, summary, "agreementRequestId");
        return summary;
    }

    private JsonNode requestSummary(JsonNode record) {
        ObjectNode summary = requestIdentity(record);
        copy(record, summary, "agreementId");
        summary.set("proposalSummary", proposalSummary(record));
        return summary;
    }

    private ObjectNode getAgreementRequest(JsonNode request) {
        ObjectNode record = requireAgreementRequest(request);
        ObjectNode out = createAgreementRequestResponse(record);
        copy(record, out, "intent");
        copy(record, out, "agreementId");
        out.set("proposalSummary", proposalSummary(record));
        out.putObject("proposer").put("accountId", accountId());
        return out;
    }

    private ObjectNode getAgreementRequestTerms(JsonNode request) {
        ObjectNode record = requireAgreementRequest(request);
        List<JsonNode> terms = record.path("requestedTerms").valueStream().map(this::requestTerm).toList();
        return pageWithLimit("terms", terms, request, requestPageSize(request, 10, 50));
    }

    private JsonNode requestTerm(JsonNode term) {
        JsonNode configuration = term.path("configuration");
        for (String type : List.of("renewalTerm", "configurableUpfrontPricingTerm", "variablePaymentTerm")) {
            JsonNode value = configuration.get(type + "Configuration");
            if (value != null) {
                ObjectNode result = mapper.createObjectNode();
                ObjectNode detail = result.putObject(type);
                copy(term, detail, "id");
                detail.set("configuration", value);
                return result;
            }
        }
        return term;
    }

    private static int requestPageSize(JsonNode request, int minimum, int defaultSize) {
        JsonNode size = request.get("maxResults");
        if (size == null || size.isNull()) {
            return defaultSize;
        }
        if (!size.isInt() || size.intValue() < minimum || size.intValue() > 50) {
            throw validation("maxResults must be between " + minimum + " and 50.");
        }
        return size.intValue();
    }

    private ObjectNode listAgreementRequests(JsonNode request) {
        int max = requestPageSize(request, 1, 20);
        String resourceId = text(request, "resourceId", request.hasNonNull("resourceId"));
        String catalog = text(request, "catalog", request.hasNonNull("catalog"));
        if (resourceId != null && !resourceId.matches("[A-Za-z0-9_/-]{1,64}")) {
            throw validation("resourceId is invalid.");
        }
        if (catalog != null && !catalog.matches("[a-zA-Z0-9.-]{1,64}")) {
            throw validation("catalog is invalid.");
        }
        if (request.hasNonNull("status") && !REQUEST_STATUSES.contains(text(request, "status", true))) {
            throw validation("status is invalid.");
        }
        if (catalog != null && !CATALOG.equals(catalog)) {
            return pageWithLimit("items", List.of(), request, max);
        }
        List<JsonNode> items = agreementRequests.scan(key -> true).stream()
                .sorted(Comparator.comparingDouble((JsonNode r) -> JsonNodes.asDouble(r.path("createdAt"), 0.0)).reversed())
                .map(this::requestSummary)
                .filter(item -> optionalEquals(item, request, "status"))
                .filter(item -> resourceId == null || resourceMatches(item, resourceId, null))
                .toList();
        return pageWithLimit("items", items, request, max);
    }

    private ObjectNode cancelAgreementRequest(JsonNode request) {
        ObjectNode record = requireAgreementRequest(request);
        String status = JsonNodes.asText(record.path("status"));
        boolean unusedApproval = "APPROVED".equals(status) && !record.hasNonNull("agreementId");
        if (!"PENDING_APPROVAL".equals(status) && !unusedApproval) {
            throw new AwsException("ConflictException", "Agreement request cannot be cancelled.", 409);
        }
        record.put("status", "CANCELLED");
        agreementRequests.put(JsonNodes.asText(record.path("agreementRequestId")), record);
        return mapper.createObjectNode();
    }

    private ObjectNode getAgreementContacts(JsonNode request) {
        ObjectNode agreement = requireAgreement(text(request, "agreementId", true));
        ObjectNode out = mapper.createObjectNode();
        if ("ACTIVE".equals(JsonNodes.asText(agreement.path("status"))) && agreement.hasNonNull("acceptorContact")) {
            copy(agreement, out, "acceptorContact");
        }
        return out;
    }

    private ObjectNode acceptAgreementRequest(JsonNode request) {
        String requestId = text(request, "agreementRequestId", true);
        ObjectNode agreementRequest = object(agreementRequests, requestId, "Agreement request");
        if ("CANCELLED".equals(JsonNodes.asText(agreementRequest.path("status")))) {
            throw new AwsException("ConflictException", "Cancelled agreement request cannot be accepted.", 409);
        }
        if ("ACCEPTED".equals(JsonNodes.asText(agreementRequest.path("status")))) {
            return mapper.createObjectNode().put("agreementId", JsonNodes.asText(agreementRequest.path("agreementId")));
        }
        String source = JsonNodes.asText(agreementRequest.path("sourceAgreementIdentifier"), null);
        String intent = JsonNodes.asText(agreementRequest.path("intent"));
        String id = "AMEND".equals(intent) && source != null ? source : "agr-" + compactId();
        ObjectNode agreement = source == null
                ? mapper.createObjectNode()
                : agreements.get(source).filter(JsonNode::isObject)
                        .map(node -> (ObjectNode) node.deepCopy()).orElseGet(mapper::createObjectNode);
        double now = epoch();
        agreement.put("agreementId", id);
        agreement.put("initialAgreementId", JsonNodes.asText(agreement.path("initialAgreementId"), id));
        agreement.put("agreementType", "PurchaseAgreement");
        agreement.put("status", "ACTIVE");
        agreement.put("acceptanceTime", now);
        agreement.put("startTime", now);
        agreement.put("lastUpdateTime", now);
        agreement.put("endTime", now + 31536000d);
        String accountId = accountId();
        agreement.putObject("acceptor").put("accountId", accountId);
        agreement.putObject("proposer").put("accountId", accountId);
        agreement.set("proposalSummary", proposalSummary(agreementRequest));
        if (!"AMEND".equals(intent)) {
            agreement.remove("acceptorContact");
            copy(agreementRequest, agreement, "acceptorContact");
        }
        agreement.set("acceptedTerms", agreementRequest.path("requestedTerms").deepCopy());
        agreement.set("purchaseOrders", request.path("purchaseOrders").deepCopy());
        agreements.put(id, agreement);
        if ("REPLACE".equals(intent) && source != null) {
            ObjectNode old = requireAgreement(source);
            old.put("status", "REPLACED");
            old.put("lastUpdateTime", now);
            agreements.put(source, old);
        }
        agreementRequest.put("status", "ACCEPTED");
        agreementRequest.put("agreementId", id);
        agreementRequests.put(requestId, agreementRequest);
        return mapper.createObjectNode().put("agreementId", id);
    }

    private ObjectNode proposalSummary(JsonNode agreementRequest) {
        if (!agreementRequest.hasNonNull("agreementProposalIdentifier")
                && "AMEND".equals(JsonNodes.asText(agreementRequest.path("intent")))) {
            ObjectNode source = requireAgreement(text(agreementRequest, "sourceAgreementIdentifier", true));
            if (source.get("proposalSummary") instanceof ObjectNode summary) {
                return summary;
            }
        }
        AgreementProposalContext context = resolveProposalContext(
                JsonNodes.asText(agreementRequest.path("agreementProposalIdentifier"), null));
        ObjectNode proposal = mapper.createObjectNode();
        if (context.offerId() != null) {
            proposal.put("offerId", context.offerId());
        }
        if (context.offerSetId() != null) {
            proposal.put("offerSetId", context.offerSetId());
        }
        ArrayNode resources = proposal.putArray("resources");
        context.resources().forEach(resource -> resources.addObject()
                .put("id", resource.id()).put("type", resource.type()));
        return proposal;
    }

    private AgreementProposalContext resolveProposalContext(String proposalIdentifier) {
        if (proposalIdentifier == null) {
            return new AgreementProposalContext(null, null, List.of());
        }
        for (JsonNode entity : catalogEntities.scan(key -> true)) {
            String entityType = JsonNodes.asText(entity.path("EntityType"));
            if (!entityType.startsWith("Offer")) {
                continue;
            }
            JsonNode details = entity.path("DetailsDocument");
            if (!proposalIdentifier.equals(JsonNodes.asText(details.path("AgreementProposalId"), null))
                    && !proposalIdentifier.equals(JsonNodes.asText(details.path("AgreementProposalIdentifier"), null))) {
                continue;
            }
            String offerId = JsonNodes.asText(entity.path("EntityId"), null);
            String offerSetId = JsonNodes.asText(details.path("OfferSetId"), null);
            String productId = JsonNodes.asText(details.path("ProductId"), null);
            String productType = JsonNodes.asText(details.path("ProductType"), "SaaSProduct");
            List<AgreementProposalContext.ResourceReference> resources = productId == null
                    ? List.of()
                    : List.of(new AgreementProposalContext.ResourceReference(productId, productType));
            return new AgreementProposalContext(offerId, offerSetId, resources);
        }
        return new AgreementProposalContext(null, null, List.of());
    }

    private ObjectNode describeAgreement(JsonNode request) {
        ObjectNode agreement = requireAgreement(text(request, "agreementId", true));
        ObjectNode out = agreement.deepCopy();
        out.remove(List.of("acceptedTerms", "purchaseOrders", "agreementEntitlements", "acceptorContact"));
        return out;
    }

    private ObjectNode cancelAgreement(JsonNode request) {
        String id = text(request, "agreementId", true);
        ObjectNode agreement = requireAgreement(id);
        agreement.put("status", "CANCELLED");
        agreement.put("endTime", epoch());
        agreement.put("lastUpdateTime", epoch());
        agreements.put(id, agreement);
        return mapper.createObjectNode();
    }

    private ObjectNode getAgreementTerms(JsonNode request) {
        ObjectNode agreement = requireAgreement(text(request, "agreementId", true));
        return page("acceptedTerms", nodes(agreement.path("acceptedTerms")), request, 50);
    }

    private ObjectNode getAgreementEntitlements(JsonNode request) {
        ObjectNode agreement = requireAgreement(text(request, "agreementId", true));
        return page("agreementEntitlements", nodes(agreement.path("agreementEntitlements")), request, 50);
    }

    private ObjectNode searchAgreements(JsonNode request) {
        JsonNode filters = request.path("filters");
        if (!hasFilter(filters, "AgreementType")) {
            throw validation("AgreementType is required for SearchAgreements.");
        }
        List<JsonNode> found = new ArrayList<>();
        for (JsonNode agreement : agreements.scan(key -> true)) {
            if (matchesAgreementFilters(agreement, filters)) {
                found.add(agreementSummary(agreement));
            }
        }
        JsonNode sort = request.path("sort");
        String sortBy = JsonNodes.asText(sort.path("sortBy"), "EndTime");
        String sortOrder = JsonNodes.asText(sort.path("sortOrder"), "DESCENDING");
        if (!SEARCH_SORTS.contains(sortBy)) {
            throw validation("Unsupported SearchAgreements sortBy value.");
        }
        String partyType = filterValue(filters, "PartyType");
        if (("StartTime".equals(sortBy) || "LastUpdateTime".equals(sortBy))
                && !"Proposer".equals(partyType)) {
            throw validation(sortBy + " sorting requires PartyType=Proposer.");
        }
        if (!Set.of("ASCENDING", "DESCENDING").contains(sortOrder)) {
            throw validation("sortOrder must be ASCENDING or DESCENDING.");
        }
        String field = switch (sortBy) {
            case "StartTime" -> "startTime";
            case "LastUpdateTime" -> "lastUpdateTime";
            default -> "endTime";
        };
        Comparator<JsonNode> comparator = Comparator.comparingDouble(node -> JsonNodes.asDouble(node.path(field), 0));
        found.sort("ASCENDING".equals(sortOrder) ? comparator : comparator.reversed());
        return page("agreementViewSummaries", found, request, 50);
    }

    private boolean matchesAgreementFilters(JsonNode agreement, JsonNode filters) {
        if (!filters.isArray()) {
            return true;
        }
        if (filters.size() > 10) {
            throw validation("filters can contain at most 10 entries.");
        }
        for (JsonNode filter : filters) {
            String name = text(filter, "name", true);
            JsonNode values = filter.get("values");
            if (values == null || !values.isArray() || values.isEmpty()) {
                throw validation("Filter values must be a non-empty array.");
            }
            boolean any = false;
            for (JsonNode value : values) {
                if (matchesAgreementFilter(agreement, name, JsonNodes.asText(value))) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesAgreementFilter(JsonNode agreement, String name, String wanted) {
        return switch (name) {
            case "AgreementType" -> wanted.equals(JsonNodes.asText(agreement.path("agreementType")));
            case "Status" -> wanted.equals(JsonNodes.asText(agreement.path("status")));
            case "AcceptorAccountId" -> wanted.equals(JsonNodes.asText(agreement.path("acceptor").path("accountId")));
            case "OfferId" -> wanted.equals(JsonNodes.asText(agreement.path("proposalSummary").path("offerId")));
            case "OfferSetId" -> wanted.equals(JsonNodes.asText(agreement.path("proposalSummary").path("offerSetId")));
            case "ResourceIdentifier" -> resourceMatches(agreement, wanted, null);
            case "ResourceType" -> resourceMatches(agreement, null, wanted);
            case "PartyType" -> Set.of("Acceptor", "Proposer").contains(wanted);
            case "BeforeEndTime" -> JsonNodes.asDouble(agreement.path("endTime"), 0.0) < timestampFilter(wanted);
            case "AfterEndTime" -> JsonNodes.asDouble(agreement.path("endTime"), 0.0) > timestampFilter(wanted);
            case "BeforeStartTime" -> JsonNodes.asDouble(agreement.path("startTime"), 0.0) < timestampFilter(wanted);
            case "AfterStartTime" -> JsonNodes.asDouble(agreement.path("startTime"), 0.0) > timestampFilter(wanted);
            case "BeforeLastUpdateTime" -> JsonNodes.asDouble(agreement.path("lastUpdateTime"), 0.0) < timestampFilter(wanted);
            case "AfterLastUpdateTime" -> JsonNodes.asDouble(agreement.path("lastUpdateTime"), 0.0) > timestampFilter(wanted);
            case "EndTimeBehaviorType" -> wanted.equals(JsonNodes.asText(agreement.path("endTimeBehaviorType")));
            case "EndTimeBehaviorReasonCode" -> wanted.equals(JsonNodes.asText(agreement.path("endTimeBehaviorReasonCode")));
            case "InitialAgreementId" -> wanted.equals(JsonNodes.asText(agreement.path("initialAgreementId")));
            case "LicenseArn" -> licenseMatches(agreement, wanted);
            default -> false;
        };
    }


    private static boolean hasFilter(JsonNode filters, String name) {
        return filterValue(filters, name) != null;
    }

    private static String filterValue(JsonNode filters, String name) {
        if (filters == null || !filters.isArray()) {
            return null;
        }
        for (JsonNode filter : filters) {
            if (name.equals(JsonNodes.asText(filter.path("name")))) {
                JsonNode values = filter.path("values");
                return values.isArray() && !values.isEmpty() ? JsonNodes.asText(values.get(0), null) : null;
            }
        }
        return null;
    }

    private static boolean licenseMatches(JsonNode agreement, String wanted) {
        for (String field : List.of("entitlements", "agreementEntitlements")) {
            JsonNode values = agreement.path(field);
            if (values.isArray()) {
                for (JsonNode value : values) {
                    if (wanted.equals(JsonNodes.asText(value.path("licenseArn")))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean resourceMatches(JsonNode agreement, String resourceId, String resourceType) {
        JsonNode resources = agreement.path("proposalSummary").path("resources");
        if (!resources.isArray()) {
            return false;
        }
        for (JsonNode resource : resources) {
            boolean idMatches = resourceId == null || resourceId.equals(JsonNodes.asText(resource.path("id")));
            boolean typeMatches = resourceType == null || resourceType.equals(JsonNodes.asText(resource.path("type")));
            if (idMatches && typeMatches) {
                return true;
            }
        }
        return false;
    }

    private ObjectNode agreementSummary(JsonNode agreement) {
        ObjectNode out = mapper.createObjectNode();
        for (String field : List.of("agreementId", "agreementType", "acceptanceTime", "startTime", "endTime",
                "lastUpdateTime", "initialAgreementId", "status")) {
            if (agreement.has(field)) {
                out.set(field, agreement.get(field));
            }
        }
        copy(agreement, out, "acceptor");
        copy(agreement, out, "proposer");
        copy(agreement, out, "proposalSummary");
        copy(agreement, out, "entitlements");
        return out;
    }

    private ObjectNode sendCancellation(JsonNode request) {
        String agreementId = text(request, "agreementId", true);
        ObjectNode agreement = requireAgreement(agreementId);
        String id = "acr-" + compactId();
        double now = epoch();
        ObjectNode record = mapper.createObjectNode()
                .put("agreementCancellationRequestId", id)
                .put("agreementId", agreementId)
                .put("agreementType", JsonNodes.asText(agreement.path("agreementType"), "PurchaseAgreement"))
                .put("catalog", CATALOG)
                .put("reasonCode", text(request, "reasonCode", true))
                .put("status", "PENDING_APPROVAL")
                .put("createdAt", now)
                .put("updatedAt", now);
        if (request.hasNonNull("description")) {
            record.put("description", JsonNodes.asText(request.path("description")));
        }
        cancellationRequests.put(id, record);
        return record.deepCopy();
    }

    private ObjectNode getCancellation(JsonNode request) {
        String agreementId = text(request, "agreementId", true);
        String id = text(request, "agreementCancellationRequestId", true);
        ObjectNode record = object(cancellationRequests, id, "Agreement cancellation request");
        if (!agreementId.equals(JsonNodes.asText(record.path("agreementId")))) {
            throw notFound("Agreement cancellation request", id);
        }
        return record;
    }

    private ObjectNode acceptCancellation(JsonNode request) {
        ObjectNode record = transitionCancellation(request, "APPROVED", null);
        ObjectNode agreement = requireAgreement(JsonNodes.asText(record.path("agreementId")));
        agreement.put("status", "CANCELLED");
        agreement.put("endTime", epoch());
        agreement.put("lastUpdateTime", epoch());
        agreements.put(JsonNodes.asText(agreement.path("agreementId")), agreement);
        return record;
    }

    private ObjectNode transitionCancellation(JsonNode request, String status, String statusMessage) {
        ObjectNode record = getCancellation(request);
        record.put("status", status);
        record.put("updatedAt", epoch());
        if (statusMessage != null) {
            record.put("statusMessage", statusMessage);
        }
        cancellationRequests.put(JsonNodes.asText(record.path("agreementCancellationRequestId")), record);
        return record.deepCopy();
    }

    private ObjectNode listCancellations(JsonNode request) {
        text(request, "partyType", true);
        List<JsonNode> list = new ArrayList<>(cancellationRequests.scan(key -> true));
        list.removeIf(record -> !matchesListRequest(record, request, true));
        list.sort(Comparator.comparingDouble((JsonNode record) -> JsonNodes.asDouble(record.path("createdAt"), 0.0)).reversed());
        return page("items", list, request, 50);
    }

    private ObjectNode sendPayment(JsonNode request) {
        String agreementId = text(request, "agreementId", true);
        ObjectNode agreement = requireAgreement(agreementId);
        text(request, "termId", true);
        String id = "pr-" + compactId();
        double now = epoch();
        ObjectNode record = mapper.createObjectNode()
                .put("paymentRequestId", id)
                .put("agreementId", agreementId)
                .put("agreementType", JsonNodes.asText(agreement.path("agreementType"), "PurchaseAgreement"))
                .put("catalog", CATALOG)
                .put("status", "PENDING_APPROVAL")
                .put("name", text(request, "name", true))
                .put("chargeAmount", text(request, "chargeAmount", true))
                .put("currencyCode", JsonNodes.asText(request.path("currencyCode"), "USD"))
                .put("createdAt", now)
                .put("updatedAt", now);
        if (request.hasNonNull("description")) {
            record.put("description", JsonNodes.asText(request.path("description")));
        }
        paymentRequests.put(id, record);
        return record.deepCopy();
    }

    private ObjectNode getPayment(JsonNode request) {
        String agreementId = text(request, "agreementId", true);
        String id = text(request, "paymentRequestId", true);
        ObjectNode record = object(paymentRequests, id, "Agreement payment request");
        if (!agreementId.equals(JsonNodes.asText(record.path("agreementId")))) {
            throw notFound("Agreement payment request", id);
        }
        return record;
    }

    private ObjectNode transitionPayment(JsonNode request, String status, String message) {
        ObjectNode record = getPayment(request);
        record.put("status", status);
        record.put("updatedAt", epoch());
        if ("APPROVED".equals(status) && !record.hasNonNull("chargeId")) {
            record.put("chargeId", "ch-" + compactId());
        }
        if (message != null) {
            record.put("statusMessage", message);
        }
        paymentRequests.put(JsonNodes.asText(record.path("paymentRequestId")), record);
        return record.deepCopy();
    }

    private ObjectNode listPayments(JsonNode request) {
        text(request, "partyType", true);
        List<JsonNode> list = new ArrayList<>(paymentRequests.scan(key -> true));
        list.removeIf(record -> !matchesListRequest(record, request, true));
        list.sort(Comparator.comparingDouble((JsonNode record) -> JsonNodes.asDouble(record.path("createdAt"), 0.0)).reversed());
        return page("items", list, request, 50);
    }

    private ObjectNode batchCreateBillingAdjustments(JsonNode request) {
        ArrayNode entries = array(request, "billingAdjustmentRequestEntries", true);
        if (entries.isEmpty() || entries.size() > 25) {
            throw validation("billingAdjustmentRequestEntries must contain between 1 and 25 entries.");
        }
        ObjectNode out = mapper.createObjectNode();
        ArrayNode items = out.putArray("items");
        out.putArray("errors");
        for (JsonNode entry : entries) {
            String agreementId = text(entry, "agreementId", true);
            ObjectNode agreement = requireAgreement(agreementId);
            String id = "ba-" + compactId();
            double now = epoch();
            ObjectNode record = mapper.createObjectNode()
                    .put("billingAdjustmentRequestId", id)
                    .put("agreementId", agreementId)
                    .put("agreementType", JsonNodes.asText(agreement.path("agreementType"), "PurchaseAgreement"))
                    .put("catalog", CATALOG)
                    .put("status", "PENDING")
                    .put("adjustmentReasonCode", JsonNodes.asText(entry.path("adjustmentReasonCode"), "OTHER"))
                    .put("adjustmentAmount", JsonNodes.asText(entry.path("adjustmentAmount"), "0"))
                    .put("currencyCode", JsonNodes.asText(entry.path("currencyCode"), "USD"))
                    .put("createdAt", now)
                    .put("updatedAt", now);
            if (entry.has("description")) {
                record.set("description", entry.get("description"));
            }
            if (entry.hasNonNull("originalInvoiceId")) {
                record.set("originalInvoiceId", entry.get("originalInvoiceId"));
            }
            billingAdjustments.put(id, record);
            items.add(record.deepCopy());
        }
        return out;
    }

    private ObjectNode getBillingAdjustment(JsonNode request) {
        String agreementId = text(request, "agreementId", true);
        String id = text(request, "billingAdjustmentRequestId", true);
        ObjectNode record = object(billingAdjustments, id, "Billing adjustment request");
        if (!agreementId.equals(JsonNodes.asText(record.path("agreementId")))) {
            throw notFound("Billing adjustment request", id);
        }
        return record;
    }

    private ObjectNode listBillingAdjustments(JsonNode request) {
        List<JsonNode> list = new ArrayList<>(billingAdjustments.scan(key -> true));
        list.removeIf(record -> !matchesListRequest(record, request, false));
        list.removeIf(record -> !matchesCreatedWindow(record, request));
        list.sort(Comparator.comparingDouble((JsonNode record) -> JsonNodes.asDouble(record.path("createdAt"), 0.0)).reversed());
        return page("items", list, request, 50);
    }

    private ObjectNode listAgreementCharges(JsonNode request) {
        List<JsonNode> list = new ArrayList<>();
        for (JsonNode payment : paymentRequests.scan(key -> true)) {
            if (!"APPROVED".equals(JsonNodes.asText(payment.path("status")))) {
                continue;
            }
            if (!matchesListRequest(payment, request, false)) {
                continue;
            }
            ObjectNode charge = mapper.createObjectNode()
                    .put("id", JsonNodes.asText(payment.path("chargeId"), "ch-" + compactId()))
                    .put("revision", 1)
                    .put("agreementId", JsonNodes.asText(payment.path("agreementId")))
                    .put("agreementType", JsonNodes.asText(payment.path("agreementType"), "PurchaseAgreement"))
                    .put("amount", JsonNodes.asText(payment.path("chargeAmount")))
                    .put("currencyCode", JsonNodes.asText(payment.path("currencyCode"), "USD"))
                    .put("time", JsonNodes.asDouble(payment.path("updatedAt"), JsonNodes.asDouble(payment.path("createdAt"), 0.0)));
            list.add(charge);
        }
        return page("items", list, request, 50);
    }

    private boolean matchesListRequest(JsonNode record, JsonNode request, boolean hasPartyType) {
        if (hasPartyType) {
            String partyType = text(request, "partyType", true);
            if (!Set.of("Acceptor", "Proposer").contains(partyType)) {
                throw validation("partyType must be Acceptor or Proposer.");
            }
        }
        return optionalEquals(record, request, "agreementId")
                && optionalEquals(record, request, "agreementType")
                && optionalEquals(record, request, "catalog")
                && optionalEquals(record, request, "status");
    }

    private static boolean matchesCreatedWindow(JsonNode record, JsonNode request) {
        double createdAt = JsonNodes.asDouble(record.path("createdAt"), 0.0);
        if (request.hasNonNull("createdAfter") && createdAt <= JsonNodes.asDouble(request.path("createdAfter"), 0.0)) {
            return false;
        }
        return !request.hasNonNull("createdBefore") || createdAt < JsonNodes.asDouble(request.path("createdBefore"), 0.0);
    }

    private static boolean optionalEquals(JsonNode record, JsonNode request, String field) {
        return !request.hasNonNull(field) || JsonNodes.asText(request.path(field)).equals(JsonNodes.asText(record.path(field)));
    }

    private ObjectNode listInvoiceLineItems(JsonNode request) {
        String agreementId = text(request, "agreementId", true);
        requireAgreement(agreementId);
        text(request, "groupBy", true);
        return page("agreementInvoiceLineItemGroupSummaries", List.of(), request, 50);
    }

    private ObjectNode updatePurchaseOrders(JsonNode request) {
        ArrayNode purchaseOrders = array(request, "purchaseOrders", true);
        for (JsonNode purchaseOrder : purchaseOrders) {
            String agreementId = text(purchaseOrder, "agreementId", true);
            ObjectNode agreement = requireAgreement(agreementId);
            agreement.withArray("purchaseOrders").add(purchaseOrder.deepCopy());
            agreement.put("lastUpdateTime", epoch());
            agreements.put(agreementId, agreement);
        }
        return mapper.createObjectNode();
    }

    private ObjectNode page(String field, List<JsonNode> values, JsonNode request, int defaultSize) {
        Integer requested = request.path("maxResults").isInt()
                ? JsonNodes.asInt(request.path("maxResults"), 0) : null;
        int max = Pagination.validatePageSize(requested, defaultSize, 50, "ValidationException",
                "maxResults must be between 1 and 50.");
        return pageWithLimit(field, values, request, max);
    }

    private ObjectNode pageWithLimit(String field, List<JsonNode> values, JsonNode request, int max) {
        int offset = token(JsonNodes.asText(request.path("nextToken"), null));
        if (offset > values.size()) {
            throw validation("nextToken is invalid.");
        }
        int end = Math.min(values.size(), offset + max);
        ObjectNode out = mapper.createObjectNode();
        ArrayNode array = out.putArray(field);
        values.subList(offset, end).forEach(value -> array.add(value.deepCopy()));
        if (end < values.size()) {
            out.put("nextToken", Integer.toString(end));
        }
        return out;
    }

    private static int token(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            int token = Integer.parseInt(value);
            if (token < 0) {
                throw new NumberFormatException();
            }
            return token;
        } catch (NumberFormatException e) {
            throw validation("nextToken is invalid.");
        }
    }

    private ObjectNode requireAgreement(String id) {
        return object(agreements, id, "Agreement");
    }

    private static ObjectNode object(AccountAwareStorageBackend<JsonNode> store, String id, String kind) {
        if (id == null || id.isBlank()) {
            throw validation(kind + " identifier is required.");
        }
        JsonNode node = store.get(id).orElseThrow(() -> notFound(kind, id));
        if (!node.isObject()) {
            throw new AwsException("InternalServerException", "Stored " + kind + " is invalid.", 500);
        }
        return (ObjectNode) node.deepCopy();
    }

    private static ArrayNode array(JsonNode request, String field, boolean required) {
        JsonNode node = request == null ? null : request.get(field);
        if (node == null || node.isNull()) {
            if (required) {
                throw validation(field + " is required.");
            }
            return JacksonConfig.jsonMapper().createArrayNode();
        }
        if (!node.isArray()) {
            throw validation(field + " must be an array.");
        }
        return (ArrayNode) node;
    }

    private static String text(JsonNode request, String field, boolean required) {
        JsonNode node = request == null ? null : request.get(field);
        if (node == null || node.isNull() || !node.isString() || JsonNodes.asText(node).isBlank()) {
            if (required) {
                throw validation(field + " is required.");
            }
            return null;
        }
        return JsonNodes.asText(node);
    }

    private static List<JsonNode> nodes(JsonNode node) {
        List<JsonNode> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(out::add);
        }
        return out;
    }

    private static void copy(JsonNode from, ObjectNode to, String field) {
        if (from.has(field)) {
            to.set(field, from.get(field).deepCopy());
        }
    }

    private static double timestampFilter(String value) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            try {
                return EpochSeconds.fromInstant(Instant.parse(value));
            } catch (Exception ignored) {
                throw validation("Time filters must be valid timestamps.");
            }
        }
    }

    private String accountId() {
        return requestContext == null || requestContext.getAccountId() == null
                ? "000000000000" : requestContext.getAccountId();
    }

    private static void validateRegion(String region) {
        if (region == null || !REGIONS.contains(region)) {
            throw validation("AWS Marketplace Agreement API is available only in "
                    + "us-east-1, us-iso-east-1, us-isob-east-1, " // partition-literal: the served regions
                    + "us-isof-south-1, and eusc-de-east-1."); // partition-literal: the served regions
        }
    }

    private static double epoch() {
        return EpochSeconds.fromInstant(Instant.now());
    }

    private static String compactId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException notFound(String kind, String id) {
        return new AwsException("ResourceNotFoundException", kind + " " + id + " does not exist.", 400);
    }

    @Override
    public void clear() {
        agreements.clear();
        agreementRequests.clear();
        cancellationRequests.clear();
        paymentRequests.clear();
        billingAdjustments.clear();
    }
}
