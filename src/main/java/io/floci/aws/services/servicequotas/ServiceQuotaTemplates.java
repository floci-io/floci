package io.floci.aws.services.servicequotas;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.organizations.AccountPlacementListener;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.servicequotas.model.QuotaTemplate;
import io.floci.aws.services.servicequotas.model.QuotaTemplateRequest;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The quota request template of an organization: up to ten quota increases, requested for each account created in
 * the organization while the template is associated with it. A template belongs to the management account and is
 * managed from one Region.
 */
@ApplicationScoped
public class ServiceQuotaTemplates implements AccountPlacementListener, Resettable {

    private static final Logger LOG = Logger.getLogger(ServiceQuotaTemplates.class);

    private static final String TEMPLATE = "template";
    private static final String TEMPLATE_REGION = "us-east-1"; // partition-literal: commercial-only feature
    private static final String SERVICE_PRINCIPAL = ServicePrincipals.of("servicequotas");
    private static final int MAX_REQUESTS = 10;
    private static final QuotaTemplate EMPTY = new QuotaTemplate(null, List.of());

    private final AccountAwareStorageBackend<QuotaTemplate> templates;
    private final OrganizationsService organizations;
    private final ServiceQuotasService quotas;
    private final ObjectMapper objectMapper;

    @Inject
    public ServiceQuotaTemplates(StorageFactory storageFactory, OrganizationsService organizations,
                                 ServiceQuotasService quotas, ObjectMapper objectMapper) {
        this.templates = storageFactory.create("servicequotas", "servicequotas-templates.json",
                new TypeReference<Map<String, QuotaTemplate>>() {});
        this.organizations = organizations;
        this.quotas = quotas;
        this.objectMapper = objectMapper;
    }

    public synchronized ObjectNode associate(String region, String accountId) {
        Organization organization = requireOrganization(region, accountId);
        if (!"ALL".equals(organization.getFeatureSet())) {
            throw new AwsException("OrganizationNotInAllFeaturesModeException",
                    "The organization that your AWS account belongs to is not in All Features mode.", 400);
        }
        templates.putForAccount(accountId, TEMPLATE,
                new QuotaTemplate(organization.getId(), template(accountId).requests()));
        return objectMapper.createObjectNode();
    }

    /** Stops the template from being applied to new accounts and keeps its requests. */
    public synchronized ObjectNode disassociate(String region, String accountId) {
        Organization organization = requireOrganization(region, accountId);
        QuotaTemplate template = template(accountId);
        if (!template.isAssociatedWith(organization.getId())) {
            throw new AwsException("ServiceQuotaTemplateNotInUseException",
                    "The quota request template is not associated with your organization.", 400);
        }
        templates.putForAccount(accountId, TEMPLATE, new QuotaTemplate(null, template.requests()));
        return objectMapper.createObjectNode();
    }

    public ObjectNode association(String region, String accountId) {
        Organization organization = requireOrganization(region, accountId);
        return objectMapper.createObjectNode().put("ServiceQuotaTemplateAssociationStatus",
                template(accountId).isAssociatedWith(organization.getId()) ? "ASSOCIATED" : "DISASSOCIATED");
    }

    /** Adds a request, or replaces the value of the one for the same quota and Region. */
    public synchronized ObjectNode put(String region, String accountId, JsonNode request) {
        ServiceQuotasRequestShapes.check("PutServiceQuotaIncreaseRequestIntoTemplate", request);
        requireOrganization(region, accountId);
        String awsRegion = JsonNodes.asText(request.path("AwsRegion"));
        if (!AwsRegions.KNOWN_IDS.contains(awsRegion)) {
            throw new AwsException("IllegalArgumentException", "Invalid input: unknown AwsRegion " + awsRegion + ".", 400);
        }
        QuotaTemplateRequest added = new QuotaTemplateRequest(awsRegion, JsonNodes.asText(request.path("ServiceCode")),
                JsonNodes.asText(request.path("QuotaCode")), JsonNodes.asDouble(request.path("DesiredValue"), 0));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ServiceQuotaIncreaseRequestInTemplate", requestNode(added));
        QuotaTemplate template = template(accountId);
        List<QuotaTemplateRequest> requests = new ArrayList<>(template.requests());
        requests.removeIf(sameQuota(request));
        if (requests.size() >= MAX_REQUESTS) {
            throw new AwsException("QuotaExceededException",
                    "A quota request template can have at most " + MAX_REQUESTS + " requests.", 400);
        }
        requests.add(added);
        templates.putForAccount(accountId, TEMPLATE, new QuotaTemplate(template.organizationId(), requests));
        return response;
    }

    public ObjectNode get(String region, String accountId, JsonNode request) {
        ServiceQuotasRequestShapes.check("GetServiceQuotaIncreaseRequestFromTemplate", request);
        requireOrganization(region, accountId);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ServiceQuotaIncreaseRequestInTemplate", requestNode(template(accountId).requests().stream()
                .filter(sameQuota(request)).findFirst().orElseThrow(ServiceQuotaTemplates::noSuchRequest)));
        return response;
    }

    public synchronized ObjectNode delete(String region, String accountId, JsonNode request) {
        ServiceQuotasRequestShapes.check("DeleteServiceQuotaIncreaseRequestFromTemplate", request);
        requireOrganization(region, accountId);
        QuotaTemplate template = template(accountId);
        List<QuotaTemplateRequest> requests = new ArrayList<>(template.requests());
        if (!requests.removeIf(sameQuota(request))) {
            throw noSuchRequest();
        }
        templates.putForAccount(accountId, TEMPLATE, new QuotaTemplate(template.organizationId(), requests));
        return objectMapper.createObjectNode();
    }

    public ObjectNode list(String region, String accountId, JsonNode request) {
        ServiceQuotasRequestShapes.check("ListServiceQuotaIncreaseRequestsInTemplate", request);
        requireOrganization(region, accountId);
        String serviceCode = JsonNodes.asText(request.path("ServiceCode"), null);
        String awsRegion = JsonNodes.asText(request.path("AwsRegion"), null);
        List<QuotaTemplateRequest> matching = template(accountId).requests().stream()
                .filter(entry -> serviceCode == null || serviceCode.equals(entry.serviceCode()))
                .filter(entry -> awsRegion == null || awsRegion.equals(entry.awsRegion()))
                .toList();
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("ServiceQuotaIncreaseRequestInTemplateList");
        String listing = String.join("/", "ListServiceQuotaIncreaseRequestsInTemplate", accountId, serviceCode, awsRegion);
        ServiceQuotasService.addPage(response, matching,
                entry -> String.join("/", entry.serviceCode(), entry.quotaCode(), entry.awsRegion()), listing,
                request, entry -> array.add(requestNode(entry)));
        return response;
    }

    @Override
    public void accountPlacementChanged(String managementAccountId, String accountId) {
        // Only an account's creation applies the template.
    }

    @Override
    public void accountCreated(String managementAccountId, String accountId) {
        QuotaTemplate template = template(managementAccountId);
        String organizationId = organizations.findOrganization(managementAccountId).map(Organization::getId)
                .orElse(null);
        if (!template.isAssociatedWith(organizationId)) {
            return;
        }
        for (QuotaTemplateRequest request : template.requests()) {
            try {
                quotas.requestServiceQuotaIncrease(request.serviceCode(), request.quotaCode(), request.desiredValue(),
                        null, request.awsRegion(), accountId);
            } catch (AwsException e) {
                // One the account has already requested itself, for example: the others are still requested.
                LOG.warnv("The quota request template of {0} did not request {1}/{2} in {3} for account {4}: {5}",
                        managementAccountId, request.serviceCode(), request.quotaCode(), request.awsRegion(),
                        accountId, e.getMessage());
            }
        }
    }

    private QuotaTemplate template(String managementAccountId) {
        return templates.getForAccount(managementAccountId, TEMPLATE).orElse(EMPTY);
    }

    private Organization requireOrganization(String region, String accountId) {
        if (!TEMPLATE_REGION.equals(region)) {
            throw new AwsException("TemplatesNotAvailableInRegionException",
                    "The Service Quotas template is not available in this AWS Region.", 400);
        }
        Organization organization = organizations.findOrganization(accountId)
                .orElseThrow(() -> new AwsException("NoAvailableOrganizationException",
                        "The AWS account making this call is not a member of an organization.", 400));
        if (!accountId.equals(organization.getMasterAccountId())) {
            throw new AwsException("AccessDeniedException",
                    "You do not have sufficient permission to perform this action.", 400);
        }
        if (organization.getEnabledServicePrincipals().keySet().stream()
                .noneMatch(principal -> SERVICE_PRINCIPAL.equals(ServicePrincipals.canonical(principal)))) {
            throw new AwsException("AWSServiceAccessNotEnabledException",
                    "The action you attempted is not allowed unless Service Access with Service Quotas is enabled "
                            + "in your organization.", 400);
        }
        return organization;
    }

    private ObjectNode requestNode(QuotaTemplateRequest request) {
        ObjectNode quota = quotas.requireQuotaNode(request.serviceCode(), request.quotaCode());
        quota.put("AwsRegion", request.awsRegion());
        quota.put("DesiredValue", request.desiredValue());
        return quota;
    }

    private static Predicate<QuotaTemplateRequest> sameQuota(JsonNode request) {
        String region = JsonNodes.asText(request.path("AwsRegion"));
        String service = JsonNodes.asText(request.path("ServiceCode"));
        String quota = JsonNodes.asText(request.path("QuotaCode"));
        return entry -> entry.isFor(region, service, quota);
    }

    private static AwsException noSuchRequest() {
        return new AwsException("NoSuchResourceException",
                "The quota request template has no request for this quota and Region.", 400);
    }

    @Override
    public void clear() {
        templates.clear();
    }
}
